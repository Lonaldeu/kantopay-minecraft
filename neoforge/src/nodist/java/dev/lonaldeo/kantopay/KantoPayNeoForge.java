package dev.lonaldeo.kantopay;

import net.minecraft.network.chat.Component;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.ServerChatEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import org.slf4j.LoggerFactory;

/**
 * NeoForge entry point for NeoForge 20.4 (Minecraft 1.20.4): wires the game bus into
 * {@link ServerPlatform}.
 *
 * Identical to the withdist variant except for the annotation: @Mod gained its `dist`
 * parameter after this NeoForge line, so the mod cannot declare itself dedicated-server
 * only here. It registers server events exclusively, so on a client it simply never fires.
 */
@Mod("kantopay")
public final class KantoPayNeoForge {

    public KantoPayNeoForge(IEventBus modBus) {
        String version = ModList.get().getModContainerById("kantopay")
                .map(c -> c.getModInfo().getVersion().toString()).orElse("?");
        ServerPlatform platform = new ServerPlatform(
                FMLPaths.CONFIGDIR.get().resolve("kantopay"), LoggerFactory.getLogger("KantoPay"), version);

        IEventBus bus = NeoForge.EVENT_BUS;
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
