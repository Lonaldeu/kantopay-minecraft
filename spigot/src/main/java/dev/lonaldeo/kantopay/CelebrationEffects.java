package dev.lonaldeo.kantopay;

import com.cryptomorin.xseries.XSound;
import com.cryptomorin.xseries.messages.Titles;
import com.cryptomorin.xseries.particles.XParticle;
import org.bukkit.Color;
import org.bukkit.FireworkEffect;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.entity.Firework;
import org.bukkit.entity.Player;
import org.bukkit.inventory.meta.FireworkMeta;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * One player's share of a celebration, played on Bukkit 1.8 through the latest. Always called on
 * the thread that owns the player (the main thread, or on Folia their region), by
 * {@link KantoPayPlugin#celebrate}.
 *
 * Each effect is tried on its own and a failure is swallowed: a sound this version does not
 * have must not cost the player their fireworks, and nothing here may ever reach a delivery.
 * XSeries does the cross-version work (titles before 1.11 are packets, particle and sound names
 * were renamed over the years); particles before 1.9, where XSeries has nothing, go through
 * Spigot's old Effect API for the particles that existed then.
 */
final class CelebrationEffects {

    /**
     * Set on every rocket we launch, so the damage listener can let our fireworks through
     * harmlessly. Since 1.12 an exploding rocket hurts whoever stands near it, and a buyer under
     * a roof would see theirs burst at head height.
     */
    static final String FIREWORK_TAG = "kantopay-celebration";
    private static final int MAX_TRACKED_FIREWORKS = 512;
    private static final Set<UUID> TRACKED_FIREWORKS = ConcurrentHashMap.newKeySet();

    static boolean isTrackedFirework(UUID id) {
        return id != null && TRACKED_FIREWORKS.contains(id);
    }

    static boolean consumeTrackedFirework(UUID id) {
        return id != null && TRACKED_FIREWORKS.remove(id);
    }

    static void clearTrackedFireworks() {
        TRACKED_FIREWORKS.clear();
    }

    private CelebrationEffects() {
    }

    static void play(Plugin plugin, Player p, Celebrations.Effects fx) {
        if (fx.title != null) {
            try {
                // sendTitle on 1.11+, the title packets before it: both read "§" codes.
                Titles.sendTitle(p, fx.fadeIn, fx.stay, fx.fadeOut, Text.fit(fx.title), Text.fit(fx.subtitle == null ? "" : fx.subtitle));
            } catch (Throwable t) {
                skipped(plugin, "title", t);
            }
        }
        if (fx.fireworks > 0) {
            try {
                fireworks(plugin, p, fx);
            } catch (Throwable t) {
                skipped(plugin, "fireworks", t);
            }
        }
        if (fx.particle != null) {
            try {
                if (MODERN_PARTICLES) particles(p, fx);
                else legacyParticles(p, fx);
            } catch (Throwable t) {
                skipped(plugin, "particles", t);
            }
        }
        if (fx.sound != null) {
            try {
                sound(p, fx.sound);
            } catch (Throwable t) {
                skipped(plugin, "sound", t);
            }
        }
    }

    // Launched from just above the player's head, a little apart so they do not burst as one.
    // Power 1 carries them well clear of the player before they go off; the tag makes them
    // harmless anyway. world.spawn(..., Firework.class) rather than the EntityType, whose name
    // changed in 1.20.5 (FIREWORK -> FIREWORK_ROCKET).
    private static void fireworks(Plugin plugin, Player p, Celebrations.Effects fx) {
        FireworkEffect.Builder b = FireworkEffect.builder().with(shape(fx.shape)).trail(fx.trail).flicker(fx.flicker);
        if (fx.colors == null || fx.colors.length == 0) b.withColor(Color.WHITE);   // build() refuses no color
        else for (int rgb : fx.colors) b.withColor(Color.fromRGB(rgb & 0xFFFFFF));
        FireworkEffect effect = b.build();
        Location base = p.getLocation();
        ThreadLocalRandom r = ThreadLocalRandom.current();
        for (int i = 0; i < fx.fireworks; i++) {
            Location at = base.clone().add(r.nextDouble(-1.5, 1.5), 2.2, r.nextDouble(-1.5, 1.5));
            Firework fw = p.getWorld().spawn(at, Firework.class);
            final UUID fwId = fw.getUniqueId();
            if (TRACKED_FIREWORKS.size() >= MAX_TRACKED_FIREWORKS) {
                TRACKED_FIREWORKS.clear();
            }
            TRACKED_FIREWORKS.add(fwId);
            if (plugin instanceof KantoPayPlugin) {
                ((KantoPayPlugin) plugin).asyncLater(() -> TRACKED_FIREWORKS.remove(fwId), 100L);
            }
            FireworkMeta meta = fw.getFireworkMeta();
            meta.addEffect(effect);
            meta.setPower(1);
            fw.setFireworkMeta(meta);
        }
    }

    private static FireworkEffect.Type shape(String s) {
        switch (s == null ? "" : s) {
            case "ball": return FireworkEffect.Type.BALL;
            case "star": return FireworkEffect.Type.STAR;
            case "burst": return FireworkEffect.Type.BURST;
            case "creeper": return FireworkEffect.Type.CREEPER;
            default: return FireworkEffect.Type.BALL_LARGE;
        }
    }

    // org.bukkit.Particle arrived in 1.9. Checked once: before it, XParticle cannot even load.
    private static final boolean MODERN_PARTICLES = classExists("org.bukkit.Particle");

    // XParticle knows every name a particle has had (totem -> totem_of_undying in 1.20.5, ...) and
    // answers null for one this version lacks. Sent to this player only - "to: buyer" means only
    // them, and "everyone" is one call per player anyway. One that needs extra data (dust,
    // block) throws here and is skipped.
    private static void particles(Player p, Celebrations.Effects fx) {
        Optional<XParticle> xp = XParticle.of(fx.particle.toUpperCase(Locale.ROOT));
        Particle particle = xp.isPresent() ? xp.get().get() : null;
        if (particle == null) return;
        Location at = p.getLocation().add(0, 1, 0);
        p.spawnParticle(particle, at, Math.max(1, fx.particleCount), 0.6, 0.8, 0.6, 0.1);
    }

    // 1.8's particles are Effects, sent through Spigot's Player.Spigot#playEffect (also to this
    // player only). Only the older particles exist there, under their old names; anything newer
    // is not on the list and is skipped. Reflection, because 1.13+ removed both the method and
    // these Effect names from the API this compiles against.
    private static final java.util.Map<String, String> LEGACY_EFFECTS = new java.util.HashMap<>();

    static {
        LEGACY_EFFECTS.put("heart", "HEART");
        LEGACY_EFFECTS.put("happy_villager", "HAPPY_VILLAGER");
        LEGACY_EFFECTS.put("note", "NOTE");
        LEGACY_EFFECTS.put("flame", "FLAME");
        LEGACY_EFFECTS.put("firework", "FIREWORKS_SPARK");
        LEGACY_EFFECTS.put("cloud", "CLOUD");
        LEGACY_EFFECTS.put("crit", "CRIT");
        LEGACY_EFFECTS.put("portal", "PORTAL");
        LEGACY_EFFECTS.put("witch", "WITCH_MAGIC");
        LEGACY_EFFECTS.put("enchant", "FLYING_GLYPH");
    }

    private static void legacyParticles(Player p, Celebrations.Effects fx) throws Exception {
        String name = LEGACY_EFFECTS.get(fx.particle);
        if (name == null) return;
        org.bukkit.Effect effect = org.bukkit.Effect.valueOf(name);
        Object spigot = p.getClass().getMethod("spigot").invoke(p);
        java.lang.reflect.Method play = spigot.getClass().getMethod("playEffect", Location.class,
                org.bukkit.Effect.class, int.class, int.class, float.class, float.class, float.class,
                float.class, int.class, int.class);
        play.setAccessible(true);   // the implementing class is not public on every build
        play.invoke(spigot, p.getLocation().add(0, 1, 0), effect, 0, 0, 0.6f, 0.8f, 0.6f, 0.1f,
                Math.max(1, fx.particleCount), 32);
    }

    private static boolean classExists(String name) {
        try {
            Class.forName(name);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // Only this player hears it. A namespaced id ("minecraft:...", or a resource pack's) goes to the
    // client as written; a Bukkit Sound name is looked up through XSound, which knows its older
    // names, so ENTITY_PLAYER_LEVELUP still plays on 1.8 (as LEVEL_UP). Throws for a name this
    // version has no sound for; every caller catches.
    static void sound(Player p, String name) {
        if (name.indexOf(':') >= 0) {
            p.playSound(p.getLocation(), name, 1f, 1f);
            return;
        }
        Sound sound;
        try {
            Optional<XSound> xs = XSound.matchXSound(name);
            sound = xs.isPresent() ? xs.get().parseSound() : null;
        } catch (Throwable t) {
            sound = null;   // XSound cannot read this server: fall back to the plain lookup
        }
        // The plain lookup is what the broadcast sound always used, so it still plays wherever it
        // did. An unknown name throws here, and the caller skips the sound.
        if (sound == null) sound = resolveFallbackSound(name);
        if (sound == null) throw new IllegalArgumentException("Unknown sound: " + name);
        p.playSound(p.getLocation(), sound, 1f, 1f);
    }

    private static Sound resolveFallbackSound(String name) {
        String keyName = name.toLowerCase(Locale.ROOT).replace('_', '.');
        try {
            Class<?> regClass = Class.forName("org.bukkit.Registry");
            Object sounds = regClass.getField("SOUNDS").get(null);
            Class<?> nkClass = Class.forName("org.bukkit.NamespacedKey");
            Object nk = nkClass.getMethod("minecraft", String.class).invoke(null, keyName);
            Object found = sounds.getClass().getMethod("get", nkClass).invoke(sounds, nk);
            if (found instanceof Sound) return (Sound) found;
        } catch (Throwable ignored) {
        }
        try {
            Method valueOf = Sound.class.getMethod("valueOf", String.class);
            Object found = valueOf.invoke(null, name.toUpperCase(Locale.ROOT));
            if (found instanceof Sound) return (Sound) found;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void skipped(Plugin plugin, String what, Throwable t) {
        plugin.getLogger().fine("Celebration " + what + " skipped: " + t);
    }
}
