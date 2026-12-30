package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.util.io.BukkitObjectInputStream;
import org.bukkit.util.io.BukkitObjectOutputStream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InvalidClassException;
import java.io.ObjectStreamClass;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * ItemStack to {@link ItemDefinition} and back - the only place that knows both.
 *
 * Capture writes the item twice (see ItemDefinition for why): the plain fields, which
 * work on every version and are editable by a human, and a base64 blob of the exact
 * ItemStack for the NBT the plain fields cannot express. Build prefers the blob and
 * falls back to the fields the moment it does not load, which is what happens when an
 * item captured on 1.21 is delivered on a 1.8 server.
 */
final class ItemCodec {

    private ItemCodec() {}

    /** "1.20.6" from "1.20.6-R0.1-SNAPSHOT". */
    static String serverVersion() {
        String v = Bukkit.getBukkitVersion();
        int dash = v.indexOf('-');
        return dash > 0 ? v.substring(0, dash) : v;
    }

    // ItemStack -> definition

    @SuppressWarnings("deprecation") // getName/getByName are the cross-version enchant path
    static ItemDefinition capture(ItemStack item, String id) {
        ItemDefinition d = new ItemDefinition();
        d.id = id;
        d.material = item.getType().name();
        d.amount = Math.max(1, item.getAmount());

        ItemMeta meta = item.hasItemMeta() ? item.getItemMeta() : null;
        if (meta != null) {
            if (meta.hasDisplayName()) d.name = meta.getDisplayName().replace('§', '&');
            if (meta.hasLore() && meta.getLore() != null) {
                for (String line : meta.getLore()) d.lore.add(line.replace('§', '&'));
            }
            for (Map.Entry<Enchantment, Integer> e : meta.getEnchants().entrySet()) {
                String key = enchantKey(e.getKey());
                if (key != null && !key.isEmpty()) {
                    d.enchants.put(key, e.getValue());
                }
            }
            try {
                d.unbreakable = meta.isUnbreakable(); // 1.11+
            } catch (Throwable ignored) {
                // 1.8-1.10: the flag lives on spigot() and is not worth reflecting for
            }
            try {
                if (meta.hasCustomModelData()) d.customModelData = meta.getCustomModelData(); // 1.14+
            } catch (Throwable ignored) {
                // older server - the field does not exist
            }
        }

        // The exact item, for a server close enough to read it back.
        // Prefer Paper's DataFixer-backed gzip NBT (serializeAsBytes, magic 0x1F 0x8B)
        // when present, falling back to BukkitObjectOutputStream (0xAC 0xED) on Spigot/Bukkit.
        // Both emit pure Base64 (the API validates Base64 without type prefixes).
        try {
            Method paperSerialize = ItemStack.class.getMethod("serializeAsBytes");
            byte[] paperBytes = (byte[]) paperSerialize.invoke(item);
            if (paperBytes != null && paperBytes.length > 0) {
                d.data = Base64.getEncoder().encodeToString(paperBytes);
                d.dataVersion = serverVersion();
                return d;
            }
        } catch (Throwable ignored) {
            // Spigot / older Bukkit: fall through to BukkitObjectOutputStream.
        }
        try (ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            BukkitObjectOutputStream out = new BukkitObjectOutputStream(bos);
            out.writeObject(item);
            out.close();
            d.data = Base64.getEncoder().encodeToString(bos.toByteArray());
            d.dataVersion = serverVersion();
        } catch (Throwable t) {
            // Not fatal: the plain fields above still describe the item.
            d.data = null;
            d.dataVersion = null;
        }
        return d;
    }

    // Definition -> ItemStack

    /**
     * @param exact filled with true when the blob loaded (the item is byte-identical to
     *              the imported one) and false when it was rebuilt from the plain fields
     */
    @SuppressWarnings("deprecation")
    static ItemStack build(ItemDefinition d, boolean[] exact) {
        if (exact != null && exact.length > 0) exact[0] = false;
        if (d.data != null && !d.data.isEmpty()) {
            try {
                byte[] raw = Base64.getDecoder().decode(d.data);
                ItemStack it = decodeBlob(raw);
                if (it != null) {
                    it.setAmount(Math.max(1, d.amount));
                    if (exact != null && exact.length > 0) exact[0] = true;
                    return it;
                }
            } catch (Throwable ignored) {
                // Version drift, or a mod's NBT this server does not know: rebuild below.
            }
        }

        ItemStack item = MenuGui.baseItem(d.material, Material.STONE);
        item.setAmount(Math.max(1, d.amount));
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return item;
        if (d.name != null && !d.name.isEmpty()) meta.setDisplayName(Text.legacy(d.name));
        if (!d.lore.isEmpty()) {
            List<String> lines = new ArrayList<>();
            for (String line : d.lore) lines.add(Text.legacy(line));
            meta.setLore(lines);
        }
        for (Map.Entry<String, Integer> e : d.enchants.entrySet()) {
            try {
                Enchantment ench = resolveEnchantment(e.getKey());
                if (ench != null) meta.addEnchant(ench, e.getValue(), true);
            } catch (Throwable ignored) {
                // an enchantment this version does not have: skip it, keep the item
            }
        }
        if (d.unbreakable) {
            try {
                meta.setUnbreakable(true); // 1.11+
            } catch (Throwable ignored) {
                // older server
            }
        }
        if (d.customModelData != null) {
            try {
                meta.setCustomModelData(d.customModelData); // 1.14+
            } catch (Throwable ignored) {
                // older server
            }
        }
        if (d.glint) MenuGui.applyGlint(meta);
        item.setItemMeta(meta);
        return item;
    }

    @SuppressWarnings("deprecation")
    private static String enchantKey(Enchantment ench) {
        if (ench == null) return null;
        try {
            Object key = Enchantment.class.getMethod("getKey").invoke(ench);
            if (key != null) return key.toString();
        } catch (Throwable ignored) {
            // 1.8-1.12 has no NamespacedKey on Enchantment; fall back to legacy name.
        }
        return ench.getName();
    }

    @SuppressWarnings("deprecation")
    private static Enchantment resolveEnchantment(String raw) {
        if (raw == null) return null;
        String clean = raw.trim();
        if (clean.isEmpty()) return null;
        try {
            Class<?> nkClass = Class.forName("org.bukkit.NamespacedKey");
            Object key = parseNamespacedKey(nkClass, clean.toLowerCase(Locale.ROOT));
            if (key != null) {
                try {
                    Class<?> regClass = Class.forName("org.bukkit.Registry");
                    Object enchReg = regClass.getField("ENCHANTMENT").get(null);
                    if (enchReg != null) {
                        Object found = enchReg.getClass().getMethod("get", nkClass).invoke(enchReg, key);
                        if (found instanceof Enchantment) return (Enchantment) found;
                    }
                } catch (Throwable ignored) {
                }
                try {
                    Object found = Enchantment.class.getMethod("getByKey", nkClass).invoke(null, key);
                    if (found instanceof Enchantment) return (Enchantment) found;
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
            // 1.8-1.12 has no NamespacedKey/Registry; fall through to getByName.
        }
        Enchantment legacy = Enchantment.getByName(clean);
        if (legacy != null) return legacy;
        return Enchantment.getByName(clean.toUpperCase(Locale.ROOT));
    }

    @SuppressWarnings("deprecation")
    private static Object parseNamespacedKey(Class<?> nkClass, String lower) {
        try {
            if (lower.indexOf(':') >= 0) {
                try {
                    Object parsed = nkClass.getMethod("fromString", String.class).invoke(null, lower);
                    if (parsed != null) return parsed;
                } catch (NoSuchMethodException ignored) {
                    int idx = lower.indexOf(':');
                    String ns = lower.substring(0, idx);
                    String path = lower.substring(idx + 1);
                    if (!ns.isEmpty() && !path.isEmpty()) {
                        return nkClass.getConstructor(String.class, String.class).newInstance(ns, path);
                    }
                }
                return null;
            }
            return nkClass.getMethod("minecraft", String.class).invoke(null, lower);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static ItemStack decodeBlob(byte[] raw) throws Exception {
        if (raw == null || raw.length < 2) return null;
        int b0 = raw[0] & 0xFF;
        int b1 = raw[1] & 0xFF;
        if (b0 == 0x1F && b1 == 0x8B) {
            Method paperDeserialize = ItemStack.class.getMethod("deserializeBytes", byte[].class);
            Object res = paperDeserialize.invoke(null, raw);
            return res instanceof ItemStack ? (ItemStack) res : null;
        }
        if (b0 == 0xAC && b1 == 0xED) {
            try (BukkitObjectInputStream in = new SafeBukkitObjectInputStream(new ByteArrayInputStream(raw))) {
                Object o = in.readObject();
                return o instanceof ItemStack ? (ItemStack) o : null;
            }
        }
        return null;
    }

    private static final class SafeBukkitObjectInputStream extends BukkitObjectInputStream {
        SafeBukkitObjectInputStream(InputStream in) throws IOException {
            super(in);
            applyDeserializationLimits(this);
        }

        private static void applyDeserializationLimits(java.io.ObjectInputStream ois) {
            try {
                Class<?> filterClass = Class.forName("java.io.ObjectInputFilter");
                Class<?> configClass = Class.forName("java.io.ObjectInputFilter$Config");
                Object filter = configClass.getMethod("createFilter", String.class)
                        .invoke(null, "maxdepth=12;maxrefs=2000;maxbytes=131072;maxarray=2048");
                java.io.ObjectInputStream.class.getMethod("setObjectInputFilter", filterClass)
                        .invoke(ois, filter);
            } catch (Throwable ignored) {
                // Java 8 runtime lacks JEP 290 ObjectInputFilter; resolveClass allowlist still applies.
            }
        }

        @Override
        protected Class<?> resolveClass(ObjectStreamClass desc) throws IOException, ClassNotFoundException {
            String name = desc.getName();
            if (!isAllowedClass(name)) {
                throw new InvalidClassException("Blocked item deserialization class", name);
            }
            return super.resolveClass(desc);
        }

        private static boolean isAllowedClass(String raw) {
            if (raw == null || raw.isEmpty()) return false;
            String name = raw;
            while (name.startsWith("[")) name = name.substring(1);
            if (name.length() == 1) return true;
            if (name.startsWith("L") && name.endsWith(";") && name.length() > 2) {
                name = name.substring(1, name.length() - 1);
            }
            return name.startsWith("org.bukkit.")
                    || name.startsWith("java.lang.")
                    || name.startsWith("java.util.")
                    || name.startsWith("com.google.common.collect.")
                    || name.startsWith("com.mojang.authlib.")
                    || name.startsWith("io.papermc.paper.")
                    || name.startsWith("com.destroystokyo.paper.")
                    || name.startsWith("net.kyori.adventure.")
                    || name.startsWith("net.md_5.bungee.api.chat.");
        }
    }
}
