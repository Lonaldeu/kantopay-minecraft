package dev.lonaldeo.kantopay;

import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageDecoratorEvent;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.chat.ChatDecorator;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.CompletableFuture;

/** Fabric entry point: wires Fabric API's server events into {@link ServerPlatform}. */
public final class KantoPayFabric implements DedicatedServerModInitializer {

    @Override
    public void onInitializeServer() {
        FabricLoader loader = FabricLoader.getInstance();
        String version = loader.getModContainer("kantopay")
                .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("?");
        ServerPlatform platform = new ServerPlatform(
                loader.getConfigDir().resolve("kantopay"), LoggerFactory.getLogger("KantoPay"), version);

        ServerLifecycleEvents.SERVER_STARTED.register(platform::onServerStarted);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> platform.onServerStopping());
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
                platform.onJoin(handler.player.getScoreboardName(), handler.player.getUUID().toString()));
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) ->
                platform.onQuit(handler.player.getScoreboardName()));
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                ModCommands.register(dispatcher, platform));
        // Intercept chat replies while a checkout input/code prompt is active for the player.
        ServerMessageEvents.ALLOW_CHAT_MESSAGE.register((message, sender, params) -> {
            if (sender != null && platform.core.inputFlow.hasActive(sender.getScoreboardName())) {
                String text = message.signedContent();
                platform.sync(() -> platform.shop.handleInputReply(sender, text));
                return false;
            }
            return true;
        });
        // The GG wave: the content phase, so a styling mod decorating after us still sees the line.
        ServerMessageDecoratorEvent.EVENT.register(ServerMessageDecoratorEvent.CONTENT_PHASE,
                (sender, message) -> decorate(platform, sender, message));
    }

    // Minecraft 1.20.1's ChatDecorator answers a CompletableFuture<Component>; from 1.20.2 it
    // answers the Component itself. The generic return lets the one lambda above compile against
    // either, and this flag (read off the interface, never by name: Fabric runs obfuscated
    // versions under intermediary names) picks what to hand back at runtime.
    private static final boolean FUTURE_DECORATOR = futureDecorator();

    private static boolean futureDecorator() {
        for (Method m : ChatDecorator.class.getMethods()) {
            if (Modifier.isAbstract(m.getModifiers())) return m.getReturnType() == CompletableFuture.class;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static <T> T decorate(ServerPlatform platform, ServerPlayer sender, Component message) {
        Component out = message;
        if (sender != null) {
            Component gg = platform.onChat(sender.getScoreboardName(), message.getString());
            if (gg != null) out = gg;
        }
        return (T) (FUTURE_DECORATOR ? CompletableFuture.completedFuture(out) : out);
    }
}
