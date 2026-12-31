package dev.lonaldeo.kantopay;

import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * Tags delivered items via PersistentDataContainer (1.14+) using cached reflection so older
 * servers still load and runtime inventory scans avoid repeated lookups.
 */
final class ItemTag {

    private static final String KEY_ID = "item_id";
    private static final String KEY_TX = "transaction";

    static final boolean SUPPORTED;
    private static final Class<?> KEY_CLASS;
    private static final Constructor<?> KEY_CTOR;
    private static final Object STRING_TYPE;
    private static final Method GET_PDC;
    private static final Method PDC_SET;
    private static final Method PDC_GET;

    static {
        boolean ok = false;
        Class<?> keyCls = null;
        Constructor<?> keyCtor = null;
        Object strType = null;
        Method getPdc = null;
        Method pdcSet = null;
        Method pdcGet = null;
        try {
            Class<?> pdcCls = Class.forName("org.bukkit.persistence.PersistentDataContainer");
            Class<?> typeCls = Class.forName("org.bukkit.persistence.PersistentDataType");
            keyCls = Class.forName("org.bukkit.NamespacedKey");
            keyCtor = keyCls.getConstructor(Plugin.class, String.class);
            strType = typeCls.getField("STRING").get(null);
            getPdc = ItemMeta.class.getMethod("getPersistentDataContainer");
            pdcSet = pdcCls.getMethod("set", keyCls, typeCls, Object.class);
            pdcGet = pdcCls.getMethod("get", keyCls, typeCls);
            getPdc.setAccessible(true);
            pdcSet.setAccessible(true);
            pdcGet.setAccessible(true);
            ok = true;
        } catch (Throwable ignored) {
        }
        SUPPORTED = ok;
        KEY_CLASS = keyCls;
        KEY_CTOR = keyCtor;
        STRING_TYPE = strType;
        GET_PDC = getPdc;
        PDC_SET = pdcSet;
        PDC_GET = pdcGet;
    }

    private ItemTag() {}

    static ItemStack stamp(Plugin plugin, ItemStack item, String itemId, String transaction) {
        if (!SUPPORTED || item == null) return item;
        try {
            ItemMeta meta = item.getItemMeta();
            if (meta == null) return item;
            Object container = GET_PDC.invoke(meta);
            PDC_SET.invoke(container, KEY_CTOR.newInstance(plugin, KEY_ID), STRING_TYPE, itemId);
            if (transaction != null && !transaction.isEmpty()) {
                PDC_SET.invoke(container, KEY_CTOR.newInstance(plugin, KEY_TX), STRING_TYPE, transaction);
            }
            item.setItemMeta(meta);
        } catch (Throwable ignored) {
        }
        return item;
    }

    static String idOf(Plugin plugin, ItemStack item) {
        return read(plugin, item, KEY_ID);
    }

    static String transactionOf(Plugin plugin, ItemStack item) {
        return read(plugin, item, KEY_TX);
    }

    private static String read(Plugin plugin, ItemStack item, String which) {
        if (!SUPPORTED || item == null || !item.hasItemMeta()) return null;
        try {
            ItemMeta meta = item.getItemMeta();
            if (meta == null) return null;
            Object container = GET_PDC.invoke(meta);
            Object v = PDC_GET.invoke(container, KEY_CTOR.newInstance(plugin, which), STRING_TYPE);
            return v == null ? null : String.valueOf(v);
        } catch (Throwable t) {
            return null;
        }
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
