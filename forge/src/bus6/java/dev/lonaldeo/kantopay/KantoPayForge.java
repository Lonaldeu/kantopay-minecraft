package dev.lonaldeo.kantopay;

import net.minecraft.network.chat.Component;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.ServerChatEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLPaths;
import org.slf4j.LoggerFactory;

/**
 * Forge entry point for Forge 1.20.6 - 1.21.5 (event bus 6: one shared game bus,
 * MinecraftForge.EVENT_BUS). Wires the game events into {@link ServerPlatform}.
 */
@Mod("kantopay")
public final class KantoPayForge {

    public KantoPayForge(FMLJavaModLoadingContext context) {
        // From the context, not ModList: ModList.get() does not exist in Forge 65 (MC 26.x),
        // and the mod container is what the MDK hands the constructor anyway.
        String version = context.getContainer().getModInfo().getVersion().toString();
        ServerPlatform platform = new ServerPlatform(
                FMLPaths.CONFIGDIR.get().resolve("kantopay"), LoggerFactory.getLogger("KantoPay"), version);

        IEventBus bus = MinecraftForge.EVENT_BUS;
        bus.addListener((ServerStartedEvent e) -> platform.onServerStarted(e.getServer()));
        bus.addListener((ServerStoppingEvent e) -> platform.onServerStopping());
        bus.addListener((PlayerEvent.PlayerLoggedInEvent e) -> platform.onJoin(e.getEntity().getScoreboardName(), e.getEntity().getUUID().toString()));
        bus.addListener((PlayerEvent.PlayerLoggedOutEvent e) -> platform.onQuit(e.getEntity().getScoreboardName()));
        bus.addListener((RegisterCommandsEvent e) -> ModCommands.register(e.getDispatcher(), platform));
        // The GG wave: every chat line is offered to the core, and a cheer's content is repainted.
        bus.addListener((ServerChatEvent e) -> {
            if (platform.core.inputFlow.hasActive(e.getPlayer().getScoreboardName())) {
                e.setCanceled(true);
                String text = e.getRawText();
                platform.sync(() -> platform.shop.handleInputReply(e.getPlayer(), text));
                return;
            }
            Component gg = platform.onChat(e.getPlayer().getScoreboardName(), e.getRawText());
            if (gg != null) e.setMessage(gg);
        });
    }
}
