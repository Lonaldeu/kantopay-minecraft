package dev.lonaldeo.kantopay;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JSON model for a catalog item or kit bundle. Stores plain fallback fields plus optional
 * base64 {@code data} (exact ItemStack NBT) tagged with {@code dataVersion}.
 */
public final class ItemDefinition {

    public String id;
    public String name;             // display name, legacy color codes allowed ("&6VIP Sword")
    public String material = "STONE";
    public int amount = 1;
    public List<String> lore = new ArrayList<>();
    public Map<String, Integer> enchants = new LinkedHashMap<>();  // enchantment name -> level
    public boolean unbreakable = false;
    public Integer customModelData;  // null = unset (the field does not exist before 1.14)
    public boolean glint = false;

    /** Exact ItemStack, base64. May be null; may fail to load on a distant version. */
    public String data;
    /** The Minecraft version whose server produced {@code data}, e.g. "1.20.6". */
    public String dataVersion;

    /** Non-empty = this is a kit: deliver these ids instead of an item of our own. */
    public List<String> kit = new ArrayList<>();

    /** Stamp delivered copies so /kantopay item scan can find them later. */
    public boolean tracked = true;

    public String createdBy;
    public String createdAt;
    public String updatedBy;
    public String updatedAt;

    public boolean isKit() {
        return kit != null && !kit.isEmpty();
    }

    /** The name to show when one was never set: the id is always there. */
    public String label() {
        return name == null || name.isEmpty() ? id : name;
    }

    // JSON

    public static ItemDefinition parse(JsonObject o) {
        String id = KantoPayApi.optString(o, "id", null);
        if (id == null || id.isEmpty()) return null;
        ItemDefinition d = new ItemDefinition();
        d.id = id;
        d.name = KantoPayApi.optString(o, "name", null);
        d.material = KantoPayApi.optString(o, "material", "STONE");
        d.amount = Math.max(1, KantoPayApi.optInt(o, "amount", 1));
        d.unbreakable = KantoPayApi.optBool(o, "unbreakable", false);
        d.glint = KantoPayApi.optBool(o, "glint", false);
        d.tracked = KantoPayApi.optBool(o, "tracked", true);
        d.data = KantoPayApi.optString(o, "data", null);
        d.dataVersion = KantoPayApi.optString(o, "data_version", null);
        d.createdBy = KantoPayApi.optString(o, "created_by", null);
        d.createdAt = KantoPayApi.optString(o, "created_at", null);
        d.updatedBy = KantoPayApi.optString(o, "updated_by", null);
        d.updatedAt = KantoPayApi.optString(o, "updated_at", null);
        if (o.has("custom_model_data") && !o.get("custom_model_data").isJsonNull()) {
            d.customModelData = KantoPayApi.optInt(o, "custom_model_data", 0);
        }
        d.lore = strings(o, "lore");
        d.kit = strings(o, "kit");
        if (o.has("enchants") && o.get("enchants").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("enchants").entrySet()) {
                try {
                    d.enchants.put(e.getKey(), e.getValue().getAsInt());
                } catch (RuntimeException ignored) {
                    // a malformed level is not worth losing the whole item over
                }
            }
        }
        return d;
    }

    public JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("name", name);
        o.addProperty("material", material);
        o.addProperty("amount", amount);
        o.addProperty("unbreakable", unbreakable);
        o.addProperty("glint", glint);
        o.addProperty("tracked", tracked);
        if (customModelData != null) o.addProperty("custom_model_data", customModelData);
        if (data != null) o.addProperty("data", data);
        if (dataVersion != null) o.addProperty("data_version", dataVersion);
        o.addProperty("created_by", createdBy);
        o.addProperty("created_at", createdAt);
        o.addProperty("updated_by", updatedBy);
        o.addProperty("updated_at", updatedAt);
        JsonArray l = new JsonArray();
        for (String s : lore) l.add(s);
        o.add("lore", l);
        JsonArray k = new JsonArray();
        for (String s : kit) k.add(s);
        o.add("kit", k);
        JsonObject en = new JsonObject();
        for (Map.Entry<String, Integer> e : enchants.entrySet()) en.addProperty(e.getKey(), e.getValue());
        o.add("enchants", en);
        return o;
    }

    private static List<String> strings(JsonObject o, String key) {
        List<String> out = new ArrayList<>();
        if (o.has(key) && o.get(key).isJsonArray()) {
            for (JsonElement e : o.getAsJsonArray(key)) {
                if (e != null && !e.isJsonNull()) out.add(e.getAsString());
            }
        }
        return out;
    }
}
