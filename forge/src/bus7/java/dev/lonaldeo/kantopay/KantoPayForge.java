package dev.lonaldeo.kantopay;

import net.minecraft.network.chat.Component;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.ServerChatEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLPaths;
import org.slf4j.LoggerFactory;

/**
 * Forge entry point for Forge 1.21.8+ (event bus 7: every event carries its own BUS).
 * Wires the game events into {@link ServerPlatform}.
 */
@Mod("kantopay")
public final class KantoPayForge {

    public KantoPayForge(FMLJavaModLoadingContext context) {
        // From the context, not ModList: ModList.get() does not exist in Forge 65 (MC 26.x),
        // and the mod container is what the MDK hands the constructor anyway.
        String version = context.getContainer().getModInfo().getVersion().toString();
        ServerPlatform platform = new ServerPlatform(
                FMLPaths.CONFIGDIR.get().resolve("kantopay"), LoggerFactory.getLogger("KantoPay"), version);

        ServerStartedEvent.BUS.addListener(e -> platform.onServerStarted(e.getServer()));
        ServerStoppingEvent.BUS.addListener(e -> platform.onServerStopping());
        PlayerEvent.PlayerLoggedInEvent.BUS.addListener(e -> platform.onJoin(e.getEntity().getScoreboardName(), e.getEntity().getUUID().toString()));
        PlayerEvent.PlayerLoggedOutEvent.BUS.addListener(e -> platform.onQuit(e.getEntity().getScoreboardName()));
        RegisterCommandsEvent.BUS.addListener(e -> ModCommands.register(e.getDispatcher(), platform));
        // The GG wave: every chat line is offered to the core, and a cheer's content is repainted.
        ServerChatEvent.BUS.addListener(e -> {
            if (platform.core.inputFlow.hasActive(e.getPlayer().getScoreboardName())) {
                String text = e.getRawText();
                platform.sync(() -> platform.shop.handleInputReply(e.getPlayer(), text));
                return true;
            }
            Component gg = platform.onChat(e.getPlayer().getScoreboardName(), e.getRawText());
            if (gg != null) e.setMessage(gg);
            return false;
        });
    }
}
