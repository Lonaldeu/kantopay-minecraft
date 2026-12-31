package dev.lonaldeo.kantopay;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Runs optional purchase celebrations (announcements, titles, effects, GG wave, goal alerts)
 * from celebrations.yml after deliveries are dispatched. Platforms skip unsupported effects.
 */
final class Celebrations {

    /**
     * One player's share of a celebration. Text is already rendered: legacy "§" codes with
     * "§x" hex ({@link RichText}). A platform skips whatever it cannot show. Never mutated once
     * handed to a platform, so it may be used later from another thread.
     */
    static final class Effects {
        String title;                 // null = no title
        String subtitle = "";
        int fadeIn = 10;
        int stay = 60;
        int fadeOut = 20;
        int fireworks;                // how many to launch; 0 = none
        int[] colors = {0xFF5555, 0xFFAA00, 0xFFFF55};
        String shape = "large_ball";  // ball | large_ball | star | burst | creeper
        boolean trail = true;
        boolean flicker = true;
        String particle;              // vanilla id ("totem_of_undying"); null = none
        int particleCount = 30;
        String sound;                 // Bukkit Sound name or a namespaced id; null = none

        boolean isEmpty() {
            return title == null && fireworks <= 0 && particle == null && sound == null;
        }
    }

    /** One buyer's share of a delivery batch, as DeliveryPoller saw it. */
    static final class Purchase {
        final String player;
        final Set<String> products;
        final int count;
        final boolean test;

        Purchase(String player, Set<String> products, int count, boolean test) {
            this.player = player;
            this.products = products;
            this.count = count;
            this.test = test;
        }
    }

    private enum Mode { REAL, TEST, PREVIEW }

    private final KantoPayCore core;

    // A GG wave: who it cheers for, until when, and who has cheered. Two can be open at once:
    // the public one a real sale opens, and a preview's, which only its one player can join and
    // whose count only the asker hears - so previewing never touches a real sale's wave.
    // "until" is read without the lock on every chat line (the common case is "no wave", and
    // chat is hot); everything else changes under waveLock.
    private static final class Wave {
        volatile long until;
        String buyer;
        String only;                 // the one player whose lines count, or null = anyone
        Consumer<String> sink;       // null = broadcast the summary
        final Set<String> cheered = new HashSet<>();
        Platform.Task timer;
        int epoch;
    }

    private final Object waveLock = new Object();
    private final Wave publicWave = new Wave();
    private final Wave previewWave = new Wave();
    private volatile List<String> cachedWordsSource;
    private volatile Set<String> cachedPhrases = Collections.emptySet();

    // The goal, edge-triggered: the last state this server saw, null until it has looked. Reset
    // on every enable and reload, so the first look after either only records - a restart with
    // the goal still met, or a goal met while celebrations were off, is never celebrated late.
    private Boolean goalReached;

    Celebrations(KantoPayCore core) {
        this.core = core;
    }

    private Platform.Config cfg() {
        return core.platform.celebrations();
    }

    boolean enabled() {
        return cfg().getBoolean("enabled", false);
    }

    boolean goalEnabled() {
        return enabled() && cfg().getBoolean("goal.enabled", false);
    }

    /**
     * While this file is on, it replaces config.yml's broadcast outright - with its own
     * announcement, or with none when announcement.enabled is false - so a sale is told once,
     * and "announce nothing" means nothing.
     */
    boolean replacesBroadcast() {
        return enabled();
    }

    /** Enable and every /kantopay reload: forget the goal's state and take a fresh first look. */
    void onEnable() {
        synchronized (this) {
            goalReached = null;
        }
        stop();
        // Even with placeholders off (then nothing else reads the goal), so the sale that
        // crosses it has a baseline to cross from.
        if (enabled() && cfg().getBoolean("goal.enabled", false)) core.stats.refreshGoalSoon();
    }

    void stop() {
        cachedWordsSource = null;
        cachedPhrases = Collections.emptySet();
        synchronized (waveLock) {
            for (Wave w : new Wave[]{publicWave, previewWave}) {
                w.buyer = null;
                w.only = null;
                w.sink = null;
                w.until = 0;
                w.cheered.clear();
                Platform.Task t = w.timer;
                w.timer = null;
                if (t != null) t.cancel();
                w.epoch++;
            }
        }
        core.platform.onGgWaveEnd();
    }

    /** True while goal celebrations are on and the goal has not been seen since enable/reload. */
    boolean needsGoalBaseline() {
        synchronized (this) {
            if (goalReached != null) return false;
        }
        return enabled() && cfg().getBoolean("goal.enabled", false);
    }

    // Purchases

    /** After a delivery batch, on the dispatch thread. */
    void onDeliveries(List<Purchase> purchases) {
        if (purchases.isEmpty() || !enabled()) return;
        List<String> announced = new ArrayList<>();
        boolean anyReal = false;
        for (Purchase p : purchases) {
            if (run(p.player, productLabel(p.products), p.count, p.test ? Mode.TEST : Mode.REAL, null)) {
                announced.add(p.player);
            }
            anyReal |= !p.test;
        }
        // One wave for the whole batch, and only when the server was told of the sale: a wave
        // (and its summary, which names the buyers) after a sale nobody announced would give
        // away a purchase the seller chose not to announce.
        if (!announced.isEmpty() && cfg().getBoolean("gg-wave.enabled", false)) {
            openWave(publicWave, String.join(", ", announced), null, null);
        }
        // A real sale may just have crossed the goal: look now rather than at the next refresh.
        if (anyReal && cfg().getBoolean("goal.enabled", false)) core.stats.refreshGoalSoon();
    }

    /**
     * /kantopay celebrate: the whole celebration on one online player, with the announcement
     * (and the GG wave's summary) sent to {@code sender} instead of the server. Every line the
     * command answers with goes through {@code sender} too.
     */
    void preview(String player, String product, Consumer<String> sender) {
        if (!enabled()) {
            sender.accept(Chat.color(core.text("celebrate-disabled",
                    "&cCelebrations are off. Set enabled: true in celebrations.yml, then /kantopay reload.")));
            return;
        }
        if (player == null || !core.platform.isOnline(player)) {
            sender.accept(Chat.color(Chat.fmt(core.text("celebrate-offline", "&c{player} is not online."),
                    "{player}", player == null ? "?" : player)));
            return;
        }
        sender.accept(Chat.color(Chat.fmt(core.text("celebrate-preview",
                "&7Preview for &f{player}&7 - only you see the announcement:"), "{player}", player)));
        run(player, product == null || product.trim().isEmpty() ? "something" : product.trim(), 1, Mode.PREVIEW, sender);
    }

    // Plays one buyer's celebration. Returns whether a real sale was announced to the server.
    private boolean run(String buyer, String product, int count, Mode mode, Consumer<String> sink) {
        Platform.Config c = cfg();
        String[] vars = vars(buyer, product, count);
        boolean pub = mode == Mode.REAL;
        boolean announced = false;   // a real sale told to the server
        boolean shown = false;       // any announcement line went out, to the server or the asker

        Effects mine = new Effects();
        Effects theirs = new Effects();
        // The announcement's sound, when only the buyer should hear it (a preview). Its own
        // call, so the per-player sound below does not replace it: a preview sounds like a sale.
        String previewSound = null;

        // The announcement: public for a real sale, to the asker for a preview, never for a test.
        if (mode != Mode.TEST && c.getBoolean("announcement.enabled", true)) {
            for (String line : c.getStringList("announcement.lines")) {
                String out = RichText.toLegacy(fill(line, vars));
                if (out.isEmpty()) continue;
                if (sink != null) sink.accept(out);
                else core.platform.broadcast(out);
                shown = true;
                announced |= pub;
            }
            String sound = c.getString("announcement.sound", "").trim();
            if (!sound.isEmpty()) {
                if (pub) {
                    if (announced) core.platform.playSoundAll(sound);
                } else {
                    if (shown) previewSound = sound;   // as a real sale would: no line, no ding
                }
            }
        }

        if (c.getBoolean("title.enabled", false)) {
            String title = RichText.toLegacy(fill(c.getString("title.title", ""), vars));
            String sub = RichText.toLegacy(fill(c.getString("title.subtitle", ""), vars));
            if (!title.isEmpty() || !sub.isEmpty()) {
                int in = clamp(c.getInt("title.fade-in", 10), 0, 200);
                int stay = clamp(c.getInt("title.stay", 60), 1, 400);
                int out = clamp(c.getInt("title.fade-out", 20), 0, 200);
                for (Effects fx : targets("title", c, pub, mine, theirs)) {
                    fx.title = title;
                    fx.subtitle = sub;
                    fx.fadeIn = in;
                    fx.stay = stay;
                    fx.fadeOut = out;
                }
            }
        }
        if (c.getBoolean("fireworks.enabled", false)) {
            int n = clamp(c.getInt("fireworks.count", 3), 0, 10);
            int[] colors = colors(c.getStringList("fireworks.colors"));
            String shape = c.getString("fireworks.shape", "large_ball").trim().toLowerCase(Locale.ROOT);
            boolean trail = c.getBoolean("fireworks.trail", true);
            boolean flicker = c.getBoolean("fireworks.flicker", true);
            for (Effects fx : targets("fireworks", c, pub, mine, theirs)) {
                fx.fireworks = n;
                if (colors.length > 0) fx.colors = colors;
                fx.shape = shape;
                fx.trail = trail;
                fx.flicker = flicker;
            }
        }
        if (c.getBoolean("particles.enabled", false)) {
            String type = c.getString("particles.type", "").trim().toLowerCase(Locale.ROOT);
            if (type.startsWith("minecraft:")) type = type.substring("minecraft:".length());
            if (!type.isEmpty()) {
                int n = clamp(c.getInt("particles.count", 30), 1, 500);
                for (Effects fx : targets("particles", c, pub, mine, theirs)) {
                    fx.particle = type;
                    fx.particleCount = n;
                }
            }
        }
        if (c.getBoolean("sound.enabled", false)) {
            String name = c.getString("sound.name", "").trim();
            if (!name.isEmpty()) {
                for (Effects fx : targets("sound", c, pub, mine, theirs)) fx.sound = name;
            }
        }

        if (core.platform.isOnline(buyer)) {
            if (!mine.isEmpty()) core.platform.celebrate(buyer, mine);
            if (previewSound != null) {
                Effects s = new Effects();
                s.sound = previewSound;
                core.platform.celebrate(buyer, s);
            }
        }
        if (pub && !theirs.isEmpty()) {
            for (String p : core.platform.onlinePlayerNames()) {
                if (!p.equalsIgnoreCase(buyer)) core.platform.celebrate(p, theirs);
            }
        }

        // A real sale's public wave opens once per batch (onDeliveries); a preview gets its own.
        if (mode == Mode.PREVIEW && shown && c.getBoolean("gg-wave.enabled", false)) openWave(previewWave, buyer, buyer, sink);
        return announced;
    }

    // Which effect sets a section writes into. "everyone" reaches the other players only for a
    // real sale; a test or a preview shows everything to its one player and nobody else.
    private static List<Effects> targets(String section, Platform.Config c, boolean pub, Effects mine, Effects theirs) {
        List<Effects> out = new ArrayList<>(2);
        out.add(mine);
        if (pub && "everyone".equalsIgnoreCase(c.getString(section + ".to", "buyer").trim())) out.add(theirs);
        return out;
    }

    // The GG wave

    /**
     * Every chat line, from whatever thread the platform delivers chat on. Returns the line
     * repainted (legacy "§" with "§x" hex) when it is a cheer during an open wave, else null -
     * and null is the answer for almost every line, without taking a lock.
     */
    String onChat(String player, String message) {
        if (player == null || message == null) return null;
        long now = System.currentTimeMillis();
        if (!live(publicWave, now) && !live(previewWave, now)) return null;
        Platform.Config c = cfg();
        if (!isCheerWithPhrases(message, cheerPhrases(c.getStringList("gg-wave.words")))) return null;
        // Both, not either: a preview's player cheering during a real sale counts in each.
        boolean counted = cheer(publicWave, player, now) | cheer(previewWave, player, now);
        if (!counted) return null;
        int cheerCount;
        synchronized (waveLock) {
            Wave active = live(publicWave, now) ? publicWave : previewWave;
            cheerCount = active.cheered.size();
        }
        core.platform.onGgWaveCheer(cheerCount);
        return RichText.paint(message, c.getString("gg-wave.style", "rainbow"), colors(c.getStringList("gg-wave.colors")));
    }

    private static boolean live(Wave w, long now) {
        long until = w.until;
        return until != 0 && now <= until;
    }

    private boolean cheer(Wave w, String player, long now) {
        synchronized (waveLock) {
            if (w.buyer == null || now > w.until) return false;
            if (w.only != null && !w.only.equalsIgnoreCase(player)) return false;
            w.cheered.add(player.toLowerCase(Locale.ROOT));
            return true;
        }
    }

    private void openWave(final Wave w, String buyer, String only, Consumer<String> sink) {
        int seconds = clamp(cfg().getInt("gg-wave.seconds", 20), 3, 300);
        Runnable previous;
        final int epoch;
        synchronized (waveLock) {
            previous = closeLocked(w);   // a newer sale takes over; the old wave still gets its line
            Platform.Task prevTimer = w.timer;
            w.timer = null;
            if (prevTimer != null) prevTimer.cancel();
            w.buyer = buyer;
            w.only = only;
            w.sink = sink;
            w.cheered.clear();
            w.until = System.currentTimeMillis() + seconds * 1000L;
            epoch = ++w.epoch;
        }
        if (previous != null) previous.run();
        core.platform.onGgWaveStart(buyer, seconds, only);
        Platform.Task scheduled = core.platform.asyncLater(() -> {
            Runnable summary;
            boolean anyLive;
            synchronized (waveLock) {
                if (epoch != w.epoch) return;   // a newer wave replaced this one
                w.timer = null;
                summary = closeLocked(w);
                long now = System.currentTimeMillis();
                anyLive = live(publicWave, now) || live(previewWave, now);
            }
            if (!core.platform.isEnabled()) return;
            if (!anyLive) core.platform.onGgWaveEnd();
            if (summary != null) core.platform.sync(summary);
        }, seconds * 20L);
        synchronized (waveLock) {
            if (epoch == w.epoch) {
                w.timer = scheduled;
            } else if (scheduled != null) {
                scheduled.cancel();
            }
        }
    }

    // Ends the wave; returns what announces its summary (run it outside the lock), or null.
    private Runnable closeLocked(Wave w) {
        if (w.buyer == null) return null;
        final String buyer = w.buyer;
        final int n = w.cheered.size();
        final Consumer<String> sink = w.sink;
        w.buyer = null;
        w.only = null;
        w.sink = null;
        w.until = 0;
        w.cheered.clear();
        String tmpl = cfg().getString("gg-wave.summary", "");
        if (n == 0 || tmpl == null || tmpl.trim().isEmpty()) return null;
        final String line = RichText.toLegacy(fill(tmpl, vars(buyer, "", n)));
        return () -> {
            if (sink != null) sink.accept(line);
            else core.platform.broadcast(line);
        };
    }

    /**
     * A cheer: the whole line, lowercased, letters and spaces only, is one of the configured
     * phrases - or every word in it is a configured word or a run of g's ("gg", "GGGG", "gg gg").
     */
    private static final Set<String> DEFAULT_CHEER_PHRASES = buildCheerPhrases(
            java.util.Arrays.asList("gg", "ggs", "ggwp", "gg wp", "good game"));

    private static Set<String> buildCheerPhrases(List<String> words) {
        Set<String> phrases = new HashSet<>();
        for (String w : words) {
            String n = normalize(w);
            if (!n.isEmpty()) phrases.add(n);
        }
        return phrases;
    }

    private static boolean isGRun(String token) {
        int len = token.length();
        if (len < 2) return false;
        int end = token.charAt(len - 1) == 's' ? len - 1 : len;
        if (end < 2) return false;
        for (int i = 0; i < end; i++) {
            if (token.charAt(i) != 'g') return false;
        }
        return true;
    }

    private Set<String> cheerPhrases(List<String> words) {
        if (words == null || words.isEmpty()) return DEFAULT_CHEER_PHRASES;
        if (words.equals(cachedWordsSource)) return cachedPhrases;
        Set<String> built = buildCheerPhrases(words);
        cachedWordsSource = new java.util.ArrayList<>(words);
        cachedPhrases = built;
        return built;
    }

    static boolean isCheer(String message, List<String> words) {
        Set<String> phrases = (words == null || words.isEmpty()) ? DEFAULT_CHEER_PHRASES : buildCheerPhrases(words);
        return isCheerWithPhrases(message, phrases);
    }

    private static boolean isCheerWithPhrases(String message, Set<String> phrases) {
        String m = normalize(RichText.strip(message));
        if (m.isEmpty() || m.length() > 40) return false;
        if (phrases.contains(m)) return true;
        int start = 0;
        int len = m.length();
        while (start < len) {
            int space = m.indexOf(' ', start);
            int end = space < 0 ? len : space;
            String token = m.substring(start, end);
            if (!phrases.contains(token) && !isGRun(token)) return false;
            start = end + 1;
        }
        return true;
    }

    private static String normalize(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (char ch : s.toLowerCase(Locale.ROOT).toCharArray()) {
            if (Character.isLetter(ch)) b.append(ch);
            else if (Character.isWhitespace(ch) && b.length() > 0 && b.charAt(b.length() - 1) != ' ') b.append(' ');
        }
        return b.toString().trim();
    }

    // The goal

    /**
     * Every time the stats cache reads /server/goal (from an async task, newest reading only).
     * Celebrates the moment progress rises to 100%: the first look after an enable or a reload
     * only records what it found, and a dip below 100% (a new period, a refund) re-arms it.
     * The state is kept even while celebrations are off, so turning them on later does not
     * celebrate a goal that was met in the meantime.
     */
    void onGoal(StatsCache.Goal g) {
        if (g == null || g.progress == null || !core.platform.isEnabled()) return;
        boolean reached = g.progress >= 100.0;
        boolean rose;
        synchronized (this) {
            Boolean previous = goalReached;
            rose = previous != null && !previous && reached;
            goalReached = reached;
        }
        if (rose && enabled() && cfg().getBoolean("goal.enabled", false)) {
            final String period = g.period == null ? "" : g.period;
            core.platform.sync(() -> celebrateGoal(period));
        }
    }

    private void celebrateGoal(String period) {
        Platform.Config c = cfg();
        String[] vars = {"{player}", "", "{product}", "", "{count}", "", "{period}", RichText.literal(period)};
        for (String line : c.getStringList("goal.lines")) {
            String out = RichText.toLegacy(fill(line, vars));
            if (!out.isEmpty()) core.platform.broadcast(out);
        }
        Effects fx = new Effects();
        String title = RichText.toLegacy(fill(c.getString("goal.title", ""), vars));
        String sub = RichText.toLegacy(fill(c.getString("goal.subtitle", ""), vars));
        if (!title.isEmpty() || !sub.isEmpty()) {
            fx.title = title;
            fx.subtitle = sub;
        }
        fx.fireworks = clamp(c.getInt("goal.fireworks", 3), 0, 10);
        int[] colors = colors(c.getStringList("fireworks.colors"));
        if (colors.length > 0) fx.colors = colors;
        fx.shape = c.getString("fireworks.shape", "large_ball").trim().toLowerCase(Locale.ROOT);
        String sound = c.getString("goal.sound", "").trim();
        if (!sound.isEmpty()) fx.sound = sound;
        if (fx.isEmpty()) return;
        for (String p : core.platform.onlinePlayerNames()) core.platform.celebrate(p, fx);
    }

    // Helpers

    private static String productLabel(Set<String> products) {
        if (products == null || products.isEmpty()) return "something";
        return String.join(", ", products);
    }

    // Values go in literal: a product called "<red>VIP" shows those characters, not a color.
    private static String[] vars(String player, String product, int count) {
        return new String[]{"{player}", RichText.literal(player), "{product}", RichText.literal(product),
                "{count}", String.valueOf(count)};
    }

    private static String fill(String template, String[] vars) {
        return template == null ? "" : Chat.fmt(template, vars);
    }

    static int[] colors(List<String> list) {
        List<Integer> out = new ArrayList<>();
        for (String s : list) {
            int c = RichText.parseColor(s);
            if (c >= 0) out.add(c);
        }
        int[] a = new int[out.size()];
        for (int i = 0; i < a.length; i++) a[i] = out.get(i);
        return a;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
