package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.boss.BossBar;
import org.bukkit.entity.Player;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;

/**
 * Isolated 1.9+ BossBar implementation for GG Wave countdown hype and the toggleable live
 * Store Goal bar. Persists the goal bar toggle in {@code config.yml} ({@code goal-bar}) and
 * migrates any legacy {@code goalbar.txt} file once on startup.
 */
final class SpigotBossBarImpl {

    private final KantoPayPlugin plugin;
    private final File legacyStateFile;

    private volatile boolean goalEnabled;
    private volatile BossBar goalBar;

    private volatile BossBar ggBar;
    private volatile Platform.Task ggTickTask;
    private volatile String ggBuyer = "";
    private volatile String ggTargetOnly;
    private volatile int ggTotalSec = 20;
    private volatile long ggExpiresAtMs = 0L;
    private volatile int ggCheers = 0;

    SpigotBossBarImpl(KantoPayPlugin plugin) {
        this.plugin = plugin;
        this.legacyStateFile = new File(plugin.getDataFolder(), "goalbar.txt");
    }

    void load() {
        goalEnabled = plugin.config().getBoolean("goal-bar", false);
        if (legacyStateFile.isFile()) {
            try {
                String raw = new String(Files.readAllBytes(legacyStateFile.toPath()), StandardCharsets.UTF_8)
                        .trim().toLowerCase(Locale.ROOT);
                boolean legacyEnabled = "on".equals(raw) || "true".equals(raw) || "1".equals(raw);
                boolean migrated = true;
                if (legacyEnabled != goalEnabled) {
                    goalEnabled = legacyEnabled;
                    migrated = save();
                }
                if (migrated) {
                    Files.deleteIfExists(legacyStateFile.toPath());
                }
            } catch (Throwable ignored) {
                // Keep current config.yml value and leave legacy file for inspection/retry.
            }
        }
        if (goalEnabled) {
            plugin.core.stats.fetchServerWideAsync(this::refreshGoalBar);
        }
    }

    void reloadFromConfig() {
        boolean next = plugin.config().getBoolean("goal-bar", false);
        goalEnabled = next;
        if (goalEnabled) {
            plugin.core.stats.fetchServerWideAsync(this::refreshGoalBar);
            refreshGoalBar();
        } else {
            plugin.sync(() -> {
                if (goalBar != null) {
                    goalBar.removeAll();
                    goalBar = null;
                }
            });
        }
    }

    private boolean save() {
        return plugin.writeGoalBar(goalEnabled);
    }

    boolean isGoalBarEnabled() {
        return goalEnabled;
    }

    boolean toggleGoalBar() {
        return setGoalBarEnabled(!goalEnabled);
    }

    boolean setGoalBarEnabled(boolean enabled) {
        goalEnabled = enabled;
        save();
        if (goalEnabled) {
            plugin.core.stats.fetchServerWideAsync(this::refreshGoalBar);
            refreshGoalBar();
        } else {
            plugin.sync(() -> {
                if (goalBar != null) {
                    goalBar.removeAll();
                    goalBar = null;
                }
            });
        }
        return goalEnabled;
    }

    void refreshGoalBar() {
        plugin.sync(() -> {
            if (!goalEnabled) {
                if (goalBar != null) {
                    goalBar.removeAll();
                    goalBar = null;
                }
                return;
            }
            StatsCache.Goal g = plugin.core.stats.goal();
            if (g == null) return;
            String cur = currencyPrefix(g);
            String period = g.period == null || g.period.isEmpty() ? "month" : g.period;
            String buyCmd = plugin.core.shop.displayBuyCommand();
            String title;
            double progress;
            if (g.target != null && g.target > 0) {
                double pct = g.progress != null ? g.progress : Math.min(100.0, (g.revenue * 100.0) / g.target);
                title = Chat.color("&6&lStore Goal &7(" + period + "): &a"
                        + String.format(Locale.ROOT, "%.0f%%", pct)
                        + " &7(" + cur + String.format(Locale.ROOT, "%,.0f", g.revenue)
                        + " / " + cur + String.format(Locale.ROOT, "%,.0f", g.target)
                        + ") &8· &e" + buyCmd);
                progress = Math.max(0.0, Math.min(1.0, pct / 100.0));
            } else {
                title = Chat.color("&6&lStore Goal &7(" + period + "): &a"
                        + cur + String.format(Locale.ROOT, "%,.0f", g.revenue)
                        + " &7(" + g.orders + " orders) &8· &e" + buyCmd);
                progress = 1.0;
            }
            if (goalBar == null) {
                goalBar = Bukkit.createBossBar(Text.fit(title), BarColor.GREEN, BarStyle.SOLID);
            } else {
                goalBar.setTitle(Text.fit(title));
            }
            goalBar.setProgress(progress);
            goalBar.setVisible(true);
            for (Player p : Bukkit.getOnlinePlayers()) {
                goalBar.addPlayer(p);
            }
        });
    }

    void startGgWave(String buyer, int seconds, String targetPlayerOnly) {
        int clamped = Math.max(3, Math.min(300, seconds));
        ggBuyer = buyer == null ? "Someone" : Chat.sanitize(buyer);
        ggTargetOnly = targetPlayerOnly;
        ggTotalSec = clamped;
        ggCheers = 0;
        ggExpiresAtMs = System.currentTimeMillis() + clamped * 1000L;
        if (ggTickTask != null) {
            ggTickTask.cancel();
            ggTickTask = null;
        }
        plugin.sync(() -> {
            if (ggBar != null) {
                ggBar.removeAll();
            }
            ggBar = Bukkit.createBossBar(Text.fit(formatGgTitle(clamped)), BarColor.PINK, BarStyle.SEGMENTED_10);
            ggBar.setProgress(1.0);
            ggBar.setVisible(true);
            attachGgViewers();
        });
        scheduleGgTick();
    }

    void updateGgCheer(int count) {
        ggCheers = Math.max(0, count);
        plugin.sync(() -> {
            if (ggBar == null) return;
            long rem = remainingGgSeconds();
            ggBar.setTitle(Text.fit(formatGgTitle(rem)));
        });
    }

    void endGgWave() {
        ggExpiresAtMs = 0L;
        ggTargetOnly = null;
        Platform.Task tt = ggTickTask;
        ggTickTask = null;
        if (tt != null) {
            tt.cancel();
        }
        if (ggBar == null) return;
        plugin.sync(() -> {
            BossBar b = ggBar;
            if (b != null) {
                b.removeAll();
                ggBar = null;
            }
        });
    }

    private void scheduleGgTick() {
        if (!plugin.isEnabled() || ggExpiresAtMs <= System.currentTimeMillis()) return;
        ggTickTask = plugin.asyncLater(() -> {
            long rem = remainingGgSeconds();
            if (!plugin.isEnabled() || rem <= 0L) {
                endGgWave();
                return;
            }
            plugin.sync(() -> {
                if (ggBar == null) return;
                ggBar.setTitle(Text.fit(formatGgTitle(rem)));
                ggBar.setProgress(Math.max(0.0, Math.min(1.0, rem / (double) Math.max(1, ggTotalSec))));
            });
            scheduleGgTick();
        }, 20L);
    }

    private long remainingGgSeconds() {
        long ms = ggExpiresAtMs - System.currentTimeMillis();
        return ms <= 0L ? 0L : (ms + 999L) / 1000L;
    }

    private String formatGgTitle(long remSec) {
        String cheerPart = ggCheers > 0 ? " &8· &d" + ggCheers + " GG" : "";
        return Chat.color("&6★ &e" + ggBuyer + " &fbought from the store! &7Type &dgg &7(&f"
                + remSec + "s&7)" + cheerPart + " &6★");
    }

    private void attachGgViewers() {
        if (ggBar == null) return;
        if (ggTargetOnly != null && !ggTargetOnly.isEmpty()) {
            Player target = Bukkit.getPlayerExact(ggTargetOnly);
            if (target != null && target.isOnline()) ggBar.addPlayer(target);
        } else {
            for (Player p : Bukkit.getOnlinePlayers()) {
                ggBar.addPlayer(p);
            }
        }
    }

    void onPlayerJoin(Player p) {
        if (p == null) return;
        if (!goalEnabled && ggBar == null) return;
        if (FoliaScheduler.PRESENT) {
            final java.util.UUID id = p.getUniqueId();
            plugin.sync(() -> {
                Player online = Bukkit.getPlayer(id);
                if (online == null || !online.isOnline()) return;
                attachJoinViewer(online);
            });
            return;
        }
        attachJoinViewer(p);
    }

    private void attachJoinViewer(Player p) {
        BossBar gb = goalBar;
        if (goalEnabled && gb != null) {
            gb.addPlayer(p);
        }
        BossBar wave = ggBar;
        if (wave != null && ggExpiresAtMs > System.currentTimeMillis()) {
            String only = ggTargetOnly;
            if (only == null || only.isEmpty() || only.equalsIgnoreCase(p.getName())) {
                wave.addPlayer(p);
            }
        }
    }

    void onPlayerQuit(Player p) {
        if (p == null) return;
        if (goalBar == null && ggBar == null) return;
        if (FoliaScheduler.PRESENT) {
            final java.util.UUID id = p.getUniqueId();
            plugin.sync(() -> {
                Player online = Bukkit.getPlayer(id);
                Player target = online != null ? online : p;
                BossBar gb = goalBar;
                if (gb != null) gb.removePlayer(target);
                BossBar wave = ggBar;
                if (wave != null) wave.removePlayer(target);
            });
            return;
        }
        BossBar gb = goalBar;
        if (gb != null) gb.removePlayer(p);
        BossBar wave = ggBar;
        if (wave != null) wave.removePlayer(p);
    }

    void clearAll() {
        if (ggTickTask != null) {
            ggTickTask.cancel();
            ggTickTask = null;
        }
        ggExpiresAtMs = 0L;
        if (ggBar != null) {
            ggBar.removeAll();
            ggBar = null;
        }
        if (goalBar != null) {
            goalBar.removeAll();
            goalBar = null;
        }
    }

    private String currencyPrefix(StatsCache.Goal g) {
        String cp = plugin.config().getString("placeholders.currency-prefix", "");
        if (cp != null && !cp.isEmpty()) return cp;
        String cur = g.currency == null ? "" : g.currency.trim();
        if ("PHP".equalsIgnoreCase(cur)) return "₱";
        return cur.isEmpty() ? "" : cur + " ";
    }
}
