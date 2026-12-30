package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Handles {@code /kantopay item ...} subcommands for managing and delivering catalog items.
 */
final class ItemCommands {

    private final KantoPayPlugin plugin;

    ItemCommands(KantoPayPlugin plugin) {
        this.plugin = plugin;
    }

    static final List<String> SUB = java.util.Arrays.asList(
            "help", "gui", "import", "edit", "delete", "kit", "list", "info", "give", "scan", "pull", "sync");

    /** args are the FULL /kantopay args, so args[0] is "item". */
    boolean handle(CommandSender sender, String[] args) {
        if (!sender.hasPermission("kantopay.item")) {
            plugin.send(sender, "no-permission", "&cYou don't have permission.");
            return true;
        }
        String sub = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "";
        String id = args.length > 2 ? args[2] : null;

        if (args.length <= 1 || "help".equals(sub) || "?".equals(sub)) {
            if (args.length >= 3 && ("all".equalsIgnoreCase(args[2]) || "advanced".equalsIgnoreCase(args[2]))) {
                plugin.commands.sendClickableHelp(sender, CommandHelp.itemAdvancedHelp(plugin.version()));
            } else {
                plugin.commands.sendClickableHelp(sender, CommandHelp.itemMainHelp(plugin.version()));
                plugin.send(sender, "item-usage-hint",
                        "&7Deliver an item from the dashboard with: &fkantopay item give <id> {player}");
            }
            return true;
        }
        if ("gui".equals(sub) || "browse".equals(sub)) {
            if (!(sender instanceof Player)) {
                plugin.send(sender, "players-only", "&cOnly players can use this.");
                return true;
            }
            Player p = (Player) sender;
            plugin.syncFor(p, () -> {
                if (p.isOnline()) p.openInventory(ItemBrowserGui.build(plugin, p, 0).getInventory());
            });
            return true;
        }
        if ("list".equals(sub)) return list(sender);
        if ("info".equals(sub)) return info(sender, id);
        if ("import".equals(sub)) return capture(sender, id, rest(args, 3), false);
        if ("edit".equals(sub)) return capture(sender, id, rest(args, 3), true);
        if ("delete".equals(sub)) return delete(sender, id);
        if ("kit".equals(sub)) return kit(sender, id, args);
        if ("give".equals(sub)) return give(sender, id, args.length > 3 ? args[3] : null);
        if ("scan".equals(sub)) return scan(sender, args.length > 2 ? args[2] : null);
        if ("pull".equals(sub)) return pull(sender);
        if ("sync".equals(sub)) return sync(sender);

        plugin.send(sender, "item-usage", "&cUnknown item command. Run &f/kp item &cfor help.");
        return true;
    }

    // Catalog reads

    private boolean list(CommandSender sender) {
        ItemCatalog cat = plugin.core.items;
        if (cat.size() == 0) {
            plugin.send(sender, "item-empty",
                    "&7The item catalog is empty. Hold an item and run &f/kantopay item import <id>&7.");
            return true;
        }
        plugin.send(sender, "item-list-header", "&6=== Items ({count}) ===",
                "{count}", String.valueOf(cat.size()));
        for (ItemDefinition d : cat.all()) {
            if (d.isKit()) {
                plugin.send(sender, "item-list-kit", "&e- {id} &7[kit] &f{name} &7-> {children}",
                        "{id}", d.id, "{name}", d.label(), "{children}", String.join(", ", d.kit));
            } else {
                plugin.send(sender, "item-list-item", "&e- {id} &7{material} x{amount} &f{name}",
                        "{id}", d.id, "{material}", d.material,
                        "{amount}", String.valueOf(d.amount), "{name}", d.label());
            }
        }
        return true;
    }

    private boolean info(CommandSender sender, String id) {
        ItemDefinition d = find(sender, id);
        if (d == null) return true;
        plugin.send(sender, "item-info-header", "&6=== {id} ===", "{id}", d.id);
        plugin.send(sender, "item-info-name", "&eName: &f{name}", "{name}", d.label());
        if (d.isKit()) {
            Set<String> missing = new LinkedHashSet<>();
            List<String> parts = plugin.core.items.resolve(d.id, missing);
            plugin.send(sender, "item-info-kit", "&eKit of: &f{children}",
                    "{children}", parts.isEmpty() ? "(nothing)" : String.join(", ", parts));
            if (!missing.isEmpty()) {
                plugin.send(sender, "item-info-missing", "&cMissing ids: &f{ids}",
                        "{ids}", String.join(", ", missing));
            }
        } else {
            plugin.send(sender, "item-info-material", "&eMaterial: &f{material} &7x{amount}",
                    "{material}", d.material, "{amount}", String.valueOf(d.amount));
            plugin.send(sender, "item-info-exact", "&eExact copy stored: &f{exact}",
                    "{exact}", d.data == null ? "no (fields only)"
                            : "yes (captured on " + d.dataVersion + ")");
            plugin.send(sender, "item-info-tracked", "&eTracked: &f{tracked}",
                    "{tracked}", d.tracked ? (ItemTag.SUPPORTED ? "yes" : "yes (no tag before 1.14)") : "no");
        }
        plugin.send(sender, "item-info-audit", "&7Added by {by} on {at}",
                "{by}", d.createdBy == null ? "?" : d.createdBy,
                "{at}", d.createdAt == null ? "?" : d.createdAt);
        return true;
    }

    // Catalog writes

    private boolean capture(CommandSender sender, String id, String name, boolean mustExist) {
        if (id == null) {
            plugin.send(sender, "item-need-id", "&cUsage: /kantopay item {sub} <id> [display name...]",
                    "{sub}", mustExist ? "edit" : "import");
            return true;
        }
        if (!(sender instanceof Player)) {
            plugin.send(sender, "players-only", "&cOnly players can use this.");
            return true;
        }
        ItemCatalog cat = plugin.core.items;
        ItemDefinition existing = cat.get(id);
        if (mustExist && existing == null) {
            plugin.send(sender, "item-unknown", "&cNo item with id &f{id}&c.", "{id}", id);
            return true;
        }
        if (!mustExist && existing != null) {
            plugin.send(sender, "item-exists",
                    "&cAn item with id &f{id}&c already exists. Use &f/kantopay item edit {id}&c.", "{id}", id);
            return true;
        }
        ItemStack inHand = heldItem((Player) sender);
        if (inHand == null || inHand.getType().name().equals("AIR")) {
            plugin.send(sender, "item-need-hand", "&cHold the item you want to store, then run this again.");
            return true;
        }

        ItemDefinition d = ItemCodec.capture(inHand, id);
        if (name != null && !name.isEmpty()) d.name = name;
        else if (existing != null && d.name == null) d.name = existing.name;
        if (existing != null) d.tracked = existing.tracked;
        cat.put(d, sender.getName());

        plugin.core.audit.recordItemOp(sender.getName(), mustExist ? "ITEM-EDIT" : "ITEM-IMPORT", d.id,
                d.material + " x" + d.amount + (d.data == null ? " (fields only)" : " (exact)"), null);
        plugin.send(sender, mustExist ? "item-edited" : "item-imported",
                mustExist ? "&aUpdated &f{id}&a: {material} x{amount}."
                        : "&aImported &f{id}&a: {material} x{amount}.",
                "{id}", d.id, "{material}", d.material, "{amount}", String.valueOf(d.amount));
        plugin.send(sender, "item-deliver-hint",
                "&7Deliver it from the dashboard with: &fkantopay item give {id} {player}", "{id}", d.id);
        return true;
    }

    private boolean delete(CommandSender sender, String id) {
        if (id == null) {
            plugin.send(sender, "item-need-id", "&cUsage: /kantopay item delete <id>");
            return true;
        }
        return deleteItem(sender, id);
    }

    boolean deleteItem(CommandSender sender, String id) {
        List<String> kits = plugin.core.items.kitsContaining(id);
        ItemDefinition gone = plugin.core.items.remove(id);
        if (gone == null) {
            plugin.send(sender, "item-unknown", "&cNo item with id &f{id}&c.", "{id}", id);
            return true;
        }
        plugin.core.audit.recordItemOp(sender.getName(), "ITEM-DELETE", gone.id, gone.material, null);
        plugin.send(sender, "item-deleted", "&aDeleted &f{id}&a.", "{id}", gone.id);
        if (!kits.isEmpty()) {
            // Not auto-repaired: which kit should lose which item is the operator's call.
            plugin.send(sender, "item-delete-kits",
                    "&eWarning: still named by kit(s) &f{kits}&e; they will deliver less until fixed.",
                    "{kits}", String.join(", ", kits));
        }
        plugin.core.items.deleteRemoteAsync(gone.id, msg -> {
            if (msg != null && !msg.isEmpty()) sender.sendMessage(Chat.color(msg));
        });
        return true;
    }

    private boolean pull(CommandSender sender) {
        plugin.core.items.pullFromServer(msg -> {
            if (msg != null && !msg.isEmpty()) sender.sendMessage(Chat.color(msg));
        });
        return true;
    }

    private boolean sync(CommandSender sender) {
        plugin.core.items.syncWithServer(msg -> {
            if (msg != null && !msg.isEmpty()) sender.sendMessage(Chat.color(msg));
        });
        return true;
    }

    private boolean kit(CommandSender sender, String id, String[] args) {
        if (id == null || args.length < 4) {
            plugin.send(sender, "item-kit-usage",
                    "&cUsage: /kantopay item kit <id> <item-id> [item-id...]  &7(a bundle of existing items)");
            return true;
        }
        ItemCatalog cat = plugin.core.items;
        ItemDefinition d = new ItemDefinition();
        d.id = id;
        d.material = "CHEST";     // only ever shown in a menu; a kit delivers its children
        List<String> unknown = new ArrayList<>();
        for (int i = 3; i < args.length; i++) {
            String child = args[i];
            if (child.equalsIgnoreCase(id)) {
                plugin.send(sender, "item-kit-self", "&cA kit cannot contain itself.");
                return true;
            }
            if (cat.get(child) == null) unknown.add(child);
            d.kit.add(child);
        }
        if (!unknown.isEmpty()) {
            plugin.send(sender, "item-kit-unknown", "&cUnknown item id(s): &f{ids}",
                    "{ids}", String.join(", ", unknown));
            return true;
        }
        ItemDefinition prev = cat.get(id);
        if (prev != null) d.name = prev.name;
        cat.put(d, sender.getName());
        plugin.core.audit.recordItemOp(sender.getName(), prev == null ? "KIT-CREATE" : "KIT-EDIT", d.id,
                String.join(", ", d.kit), null);
        plugin.send(sender, "item-kit-saved", "&aKit &f{id}&a delivers: &f{children}",
                "{id}", d.id, "{children}", String.join(", ", d.kit));
        return true;
    }

    // Delivery

    /**
     * The delivery command. Console-friendly on purpose: the poller runs
     * {@code kantopay item give <id> <player>} for a purchased item, so it must work with
     * no sender inventory and an explicit target.
     */
    private boolean give(CommandSender sender, String id, String targetName) {
        if (id == null) {
            plugin.send(sender, "item-give-usage", "&cUsage: /kantopay item give <id> [player]");
            return true;
        }
        String who = targetName != null ? targetName
                : sender instanceof Player ? sender.getName() : null;
        if (who == null) {
            plugin.send(sender, "item-give-usage", "&cUsage: /kantopay item give <id> <player>");
            return true;
        }
        Player target = Bukkit.getPlayerExact(who);
        if (target == null) {
            // The poller's requires_online hold exists precisely so this is rare; when a
            // product is misconfigured, say so loudly rather than dropping the item.
            plugin.send(sender, "item-give-offline",
                    "&c{player} is not online; nothing was given. Set &frequires_online&c on the product.",
                    "{player}", who);
            return true;
        }
        Set<String> missing = new LinkedHashSet<>();
        if (plugin.core.items.get(id) == null) {
            plugin.core.items.resolve(id, missing);
            plugin.send(sender, "item-give-missing", "&cUnknown item id(s): &f{ids}",
                    "{ids}", missing.isEmpty() ? id : String.join(", ", missing));
            return true;
        }
        int given = giveTo(target, id, sender.getName());
        // giveTo already told the player about anything that had to be dropped.
        plugin.send(sender, "item-given", "&aGave &f{count}&a item(s) of &f{id}&a to &f{player}&a.",
                "{count}", String.valueOf(given), "{id}", id, "{player}", target.getName());
        return true;
    }

    /**
     * Hands a catalog item (or every item of a kit) to a player and records it. Shared by
     * the give command and the public API, so both stamp the tracking mark, both drop
     * what does not fit instead of eating it, and both land in the audit trail.
     *
     * @return how many items were actually given
     */
    int giveTo(Player target, String id, String actor) {
        // Set only while the delivery loop is running this very command, so an item a buyer
        // paid for carries its transaction; a staff or API give has none.
        String transaction = plugin.core.poller.dispatchingTransaction();
        List<String> ids = plugin.core.items.resolve(id, null);
        if (ids.isEmpty()) return 0;
        if (!FoliaScheduler.PRESENT || isOwnedByCurrentRegion(target)) {
            return giveOnThread(target, id, actor, ids, transaction);
        }
        plugin.syncFor(target, () -> giveOnThread(target, id, actor, ids, transaction));
        return ids.size();
    }

    void giveToAsync(Player target, String id, String actor,
                     java.util.function.BiConsumer<Boolean, String> onComplete) {
        String transaction = plugin.core.poller.dispatchingTransaction();
        List<String> ids = plugin.core.items.resolve(id, null);
        if (ids.isEmpty()) {
            onComplete.accept(false, "Unknown item '" + id + "'");
            return;
        }
        if (!FoliaScheduler.PRESENT || isOwnedByCurrentRegion(target)) {
            int given = giveOnThread(target, id, actor, ids, transaction);
            onComplete.accept(given > 0, given > 0 ? null : "Player went offline before item delivery");
            return;
        }
        plugin.syncFor(target, () -> {
            int given = giveOnThread(target, id, actor, ids, transaction);
            onComplete.accept(given > 0, given > 0 ? null : "Player went offline before item delivery");
        }, () -> onComplete.accept(false, "Player went offline before item delivery"));
    }

    private int giveOnThread(Player target, String id, String actor, List<String> ids, String transaction) {
        if (!target.isOnline()) return 0;
        int given = 0;
        int dropped = 0;
        for (String each : ids) {
            ItemDefinition d = plugin.core.items.get(each);
            if (d == null) continue;
            ItemStack stack = ItemCodec.build(d, null);
            if (d.tracked) ItemTag.stamp(plugin, stack, d.id, transaction);
            // A full inventory must not eat a paid item: what does not fit lands at the
            // player's feet, and the count is reported.
            for (ItemStack rest : target.getInventory().addItem(stack).values()) {
                target.getWorld().dropItemNaturally(target.getLocation(), rest);
                dropped++;
            }
            given++;
        }
        plugin.core.audit.recordItemOp(actor, "ITEM-GIVE", id,
                "to " + target.getName() + ": " + given + " item(s)"
                        + (dropped > 0 ? ", " + dropped + " dropped" : ""), transaction);
        if (dropped > 0) {
            plugin.send(target, "item-given-dropped",
                    "&eYour inventory was full - {count} item(s) were dropped at your feet.",
                    "{count}", String.valueOf(dropped));
        }
        return given;
    }

    private static boolean isOwnedByCurrentRegion(Player target) {
        try {
            java.lang.reflect.Method m = Bukkit.class.getMethod("isOwnedByCurrentRegion",
                    org.bukkit.entity.Entity.class);
            return Boolean.TRUE.equals(m.invoke(null, target));
        } catch (Throwable ignored) {
            return false;
        }
    }

    // Inventory detection

    /**
     * Finds delivered copies. A "tagged" hit carries the mark written at delivery and is
     * proof; a "match" only looks like the catalog entry (same material and name) and can
     * be crafted by a player - the distinction is printed, never blurred.
     *
     * Online players only: their inventory and ender chest. Offline players and world
     * containers would mean loading every chunk and every player file, which is not
     * something a command should do to a live server.
     */
    private boolean scan(CommandSender sender, String whoArg) {
        List<Player> targets = new ArrayList<>();
        if (whoArg == null || whoArg.equals("*") || whoArg.equalsIgnoreCase("all")) {
            targets.addAll(online());
        } else {
            Player p = Bukkit.getPlayerExact(whoArg);
            if (p == null) {
                plugin.send(sender, "item-scan-offline", "&c{player} is not online.", "{player}", whoArg);
                return true;
            }
            targets.add(p);
        }
        if (targets.isEmpty()) {
            plugin.send(sender, "item-scan-nobody", "&7Nobody is online to scan.");
            return true;
        }
        plugin.send(sender, "item-scan-header", "&6=== Item scan ({count} player(s)) ===",
                "{count}", String.valueOf(targets.size()));
        if (!ItemTag.SUPPORTED) {
            plugin.send(sender, "item-scan-notag",
                    "&7This server is older than 1.14, so delivered items carry no tag: "
                            + "results below are look-alike matches, not proof.");
        }
        if (!FoliaScheduler.PRESENT) {
            int totalTagged = 0;
            int totalMatch = 0;
            for (Player p : targets) {
                int[] counts = scanOne(sender, p);
                totalTagged += counts[0];
                totalMatch += counts[1];
            }
            sendScanTotal(sender, totalTagged, totalMatch);
            return true;
        }
        final AtomicInteger remaining = new AtomicInteger(targets.size());
        final AtomicInteger totalTagged = new AtomicInteger();
        final AtomicInteger totalMatch = new AtomicInteger();
        for (Player p : targets) {
            Runnable finish = () -> {
                if (remaining.decrementAndGet() == 0) {
                    sendScanTotal(sender, totalTagged.get(), totalMatch.get());
                }
            };
            plugin.syncFor(p, () -> {
                try {
                    if (p.isOnline()) {
                        int[] counts = scanOne(sender, p);
                        totalTagged.addAndGet(counts[0]);
                        totalMatch.addAndGet(counts[1]);
                    }
                } finally {
                    finish.run();
                }
            }, finish);
        }
        return true;
    }

    private int[] scanOne(CommandSender sender, Player p) {
        int tagged = 0;
        int match = 0;
        List<ItemStack> stacks = new ArrayList<>();
        collect(p.getInventory(), stacks);
        collect(p.getEnderChest(), stacks);
        for (ItemStack it : stacks) {
            String taggedId = ItemTag.idOf(plugin, it);
            if (taggedId != null) {
                tagged += it.getAmount();
                String tx = ItemTag.transactionOf(plugin, it);
                plugin.send(sender, "item-scan-hit", "&a{player}&7: &f{id} &7x{amount} &a[tagged] &8{transaction}",
                        "{player}", p.getName(), "{id}", taggedId, "{amount}", String.valueOf(it.getAmount()),
                        "{transaction}", tx == null ? "" : "tx " + tx);
                continue;
            }
            for (ItemDefinition d : plugin.core.items.all()) {
                if (d.isKit() || !ItemTag.looksLike(it, d)) continue;
                match += it.getAmount();
                plugin.send(sender, "item-scan-maybe", "&e{player}&7: &f{id} &7x{amount} &e[match only]",
                        "{player}", p.getName(), "{id}", d.id, "{amount}", String.valueOf(it.getAmount()));
                break;
            }
        }
        return new int[]{tagged, match};
    }

    private void sendScanTotal(CommandSender sender, int totalTagged, int totalMatch) {
        plugin.send(sender, "item-scan-total", "&7Found &a{tagged} tagged&7 and &e{match} match-only&7 item(s).",
                "{tagged}", String.valueOf(totalTagged), "{match}", String.valueOf(totalMatch));
    }

    /*
     * getOnlinePlayers() returned Player[] until 1.8 and a Collection from 1.9, and the
     * compiled call site can only expect one of them. Reflection takes whatever this
     * server actually has, so the scan works on both instead of quietly finding nobody.
     */
    private static List<Player> online() {
        List<Player> out = new ArrayList<>();
        try {
            Object r = Bukkit.class.getMethod("getOnlinePlayers").invoke(null);
            if (r instanceof java.util.Collection) {
                for (Object o : (java.util.Collection<?>) r) out.add((Player) o);
            } else if (r instanceof Object[]) {
                for (Object o : (Object[]) r) out.add((Player) o);
            }
        } catch (Throwable ignored) {
            // no known shape: an empty scan is reported as such by the caller
        }
        return out;
    }

    private static void collect(Inventory inv, List<ItemStack> out) {
        if (inv == null) return;
        for (ItemStack it : inv.getContents()) {
            if (it != null && !it.getType().name().equals("AIR")) out.add(it);
        }
    }

    // Helpers

    private ItemDefinition find(CommandSender sender, String id) {
        if (id == null) {
            plugin.send(sender, "item-need-id", "&cUsage: /kantopay item info <id>");
            return null;
        }
        ItemDefinition d = plugin.core.items.get(id);
        if (d == null) plugin.send(sender, "item-unknown", "&cNo item with id &f{id}&c.", "{id}", id);
        return d;
    }

    // getItemInHand was replaced by getInventory().getItemInMainHand() in 1.9; the old
    // one still exists (deprecated) and is the only call that works on both.
    @SuppressWarnings("deprecation")
    private static ItemStack heldItem(Player p) {
        try {
            return p.getInventory().getItemInMainHand();
        } catch (Throwable t) {
            return p.getInventory().getItemInHand();
        }
    }

    private static String rest(String[] args, int from) {
        if (args.length <= from) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < args.length; i++) {
            if (i > from) sb.append(' ');
            sb.append(args[i]);
        }
        return sb.toString();
    }
}
