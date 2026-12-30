package dev.lonaldeo.kantopay;

import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;

/**
 * Tags delivered items via PersistentDataContainer (1.14+) using reflection so older
 * servers still load. Pre-1.14 servers fall back to field matching during scan.
 */
final class ItemTag {

    private static final String KEY_ID = "item_id";
    private static final String KEY_TX = "transaction";

    /** Whether this server supports the durable mark at all. */
    static final boolean SUPPORTED = detect();

    private ItemTag() {}

    private static boolean detect() {
        try {
            Class.forName("org.bukkit.persistence.PersistentDataContainer");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Stamps a copy of the item. Returns the item either way: an unmarked item still delivers. */
    static ItemStack stamp(Plugin plugin, ItemStack item, String itemId, String transaction) {
        if (!SUPPORTED || item == null) return item;
        try {
            ItemMeta meta = item.getItemMeta();
            if (meta == null) return item;
            Object container = call(meta, "getPersistentDataContainer");
            Object stringType = field("org.bukkit.persistence.PersistentDataType", "STRING");
            Class<?> keyClass = Class.forName("org.bukkit.NamespacedKey");
            Class<?> typeClass = Class.forName("org.bukkit.persistence.PersistentDataType");
            Method set = container.getClass().getMethod("set", keyClass, typeClass, Object.class);
            set.setAccessible(true);
            set.invoke(container, key(plugin, KEY_ID), stringType, itemId);
            if (transaction != null && !transaction.isEmpty()) {
                set.invoke(container, key(plugin, KEY_TX), stringType, transaction);
            }
            item.setItemMeta(meta);
        } catch (Throwable ignored) {
            // An unmarked item is a worse audit trail, never a failed delivery.
        }
        return item;
    }

    /** The catalog id this item was delivered as, or null if it carries no mark. */
    static String idOf(Plugin plugin, ItemStack item) {
        return read(plugin, item, KEY_ID);
    }

    /** The transaction this item was delivered for, or null. */
    static String transactionOf(Plugin plugin, ItemStack item) {
        return read(plugin, item, KEY_TX);
    }

    private static String read(Plugin plugin, ItemStack item, String which) {
        if (!SUPPORTED || item == null || !item.hasItemMeta()) return null;
        try {
            ItemMeta meta = item.getItemMeta();
            if (meta == null) return null;
            Object container = call(meta, "getPersistentDataContainer");
            Object stringType = field("org.bukkit.persistence.PersistentDataType", "STRING");
            Class<?> keyClass = Class.forName("org.bukkit.NamespacedKey");
            Class<?> typeClass = Class.forName("org.bukkit.persistence.PersistentDataType");
            Method get = container.getClass().getMethod("get", keyClass, typeClass);
            get.setAccessible(true);
            Object v = get.invoke(container, key(plugin, which), stringType);
            return v == null ? null : String.valueOf(v);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object key(Plugin plugin, String name) throws Exception {
        Class<?> keyClass = Class.forName("org.bukkit.NamespacedKey");
        return keyClass.getConstructor(Plugin.class, String.class).newInstance(plugin, name);
    }

    private static Object call(Object target, String method) throws Exception {
        Method m = target.getClass().getMethod(method);
        m.setAccessible(true);
        return m.invoke(target);
    }

    private static Object field(String className, String fieldName) throws Exception {
        return Class.forName(className).getField(fieldName).get(null);
    }

    /** Pre-1.14 fallback matching material and display name. */
    static boolean looksLike(ItemStack item, ItemDefinition d) {
        if (item == null || d == null || d.isKit()) return false;
        if (!item.getType().name().equalsIgnoreCase(d.material)) return false;
        ItemMeta meta = item.hasItemMeta() ? item.getItemMeta() : null;
        String want = d.name == null ? null : Text.legacy(d.name);
        String have = meta != null && meta.hasDisplayName() ? meta.getDisplayName() : null;
        if (want == null || want.isEmpty()) return have == null;
        return want.equals(have);
    }
}
