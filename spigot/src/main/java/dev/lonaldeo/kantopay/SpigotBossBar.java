package dev.lonaldeo.kantopay;

import org.bukkit.entity.Player;

/**
 * Version-safe wrapper around {@link SpigotBossBarImpl}. Deliberately references ZERO
 * {@code org.bukkit.boss.*} types so Bukkit 1.8.8 servers load cleanly without
 * {@code NoClassDefFoundError}.
 */
final class SpigotBossBar {

    private final SpigotBossBarImpl impl;

    SpigotBossBar(KantoPayPlugin plugin) {
        SpigotBossBarImpl created = null;
        try {
            Class.forName("org.bukkit.boss.BossBar");
            created = new SpigotBossBarImpl(plugin);
        } catch (Throwable ignored) {
            // Pre-1.9 Bukkit lacks BossBar API
        }
        this.impl = created;
    }

    boolean supported() {
        return impl != null;
    }

    void load() {
        if (impl != null) impl.load();
    }

    void reloadFromConfig() {
        if (impl != null) impl.reloadFromConfig();
    }

    boolean isGoalBarEnabled() {
        return impl != null && impl.isGoalBarEnabled();
    }

    boolean toggleGoalBar() {
        return impl != null && impl.toggleGoalBar();
    }

    boolean setGoalBarEnabled(boolean enabled) {
        return impl != null && impl.setGoalBarEnabled(enabled);
    }

    void refreshGoalBar() {
        if (impl != null) impl.refreshGoalBar();
    }

    void startGgWave(String buyer, int seconds, String targetPlayerOnly) {
        if (impl != null) impl.startGgWave(buyer, seconds, targetPlayerOnly);
    }

    void updateGgCheer(int count) {
        if (impl != null) impl.updateGgCheer(count);
    }

    void endGgWave() {
        if (impl != null) impl.endGgWave();
    }

    void onPlayerJoin(Player p) {
        if (impl != null) impl.onPlayerJoin(p);
    }

    void onPlayerQuit(Player p) {
        if (impl != null) impl.onPlayerQuit(p);
    }

    void clearAll() {
        if (impl != null) impl.clearAll();
    }
}
