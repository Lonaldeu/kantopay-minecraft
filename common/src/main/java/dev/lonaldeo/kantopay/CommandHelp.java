package dev.lonaldeo.kantopay;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Shared help cards, permission-aware tab-completion lists, and root command visibility rules
 * across KantoPay platforms. Keeps player-facing store commands under {@code /buy} and
 * admin/staff commands strictly under {@code /kantopay} ({@code /kp}).
 */
public final class CommandHelp {

    private CommandHelp() {
    }

    public static List<String> playerBuyHelp(String buyCmd, boolean canGift, boolean canPurchases, boolean canRedeliver) {
        return playerBuyHelp(buyCmd, true, true, canGift, true, true, true, canPurchases, canRedeliver);
    }

    public static List<String> playerBuyHelp(String buyCmd, boolean canCart, boolean canRenew,
                                             boolean canGift, boolean canLink, boolean canGoals,
                                             boolean canTop, boolean canPurchases, boolean canRedeliver) {
        String cmd = (buyCmd == null || buyCmd.trim().isEmpty()) ? "/buy" : buyCmd.trim();
        if (!cmd.startsWith("/")) cmd = "/" + cmd;
        List<String> lines = new ArrayList<>();
        lines.add("&6=== Store Commands ===");
        lines.add("&f" + cmd + " &7- Open the store menu");
        lines.add("&f" + cmd + " products &7- Browse all products in chat");
        lines.add("&f" + cmd + " <product> &7- Buy a product directly");
        if (canCart) {
            lines.add("&f" + cmd + " cart &7- Open or manage your cart");
        }
        if (canGift) {
            lines.add("&f" + cmd + " gift [player] [product] &7- Gift a product (or open picker)");
        }
        if (canTop) {
            lines.add("&f" + cmd + " top &7- Top supporters and store goal");
        }
        if (canRenew) {
            lines.add("&f" + cmd + " renew [product] &7- Renew an expiring package");
        }
        if (canLink) {
            lines.add("&f" + cmd + " link &7- Link Discord or open web store");
        }
        if (canGoals) {
            lines.add("&f" + cmd + " goals &7- View community store goals");
        }
        lines.add("&f" + cmd + " code <code> &7/ &f" + cmd + " giftcard <code> &7- Apply a code");
        if (canPurchases) {
            lines.add("&f" + cmd + " purchases &7- View your purchases");
        }
        if (canRedeliver) {
            lines.add("&f" + cmd + " claim &7- Check and claim pending rewards");
        }
        return lines;
    }

    public static List<String> adminServerHelp(String version, String buyCmd, boolean canManageItems) {
        return adminServerHelp(version, buyCmd, canManageItems, true);
    }

    public static final class ClickAction {
        public final String command;
        public final boolean runDirectly;

        ClickAction(String command, boolean runDirectly) {
            this.command = command;
            this.runDirectly = runDirectly;
        }
    }

    public static ClickAction parseClickAction(String legacyLine) {
        if (legacyLine == null || legacyLine.isEmpty()) return null;
        String plain = legacyLine.replaceAll("[&§][0-9a-fA-Fk-oK-OrR]", "").trim();
        if (plain.isEmpty()) return null;
        if (plain.startsWith("/")) {
            int sep = plain.indexOf(" - ");
            String cmdPart = sep > 0 ? plain.substring(0, sep).trim() : plain;
            int multi = cmdPart.indexOf(" / ");
            if (multi > 0) cmdPart = cmdPart.substring(0, multi).trim();
            int argStart = -1;
            int lt = cmdPart.indexOf('<');
            int lb = cmdPart.indexOf('[');
            if (lt >= 0 && lb >= 0) argStart = Math.min(lt, lb);
            else if (lt >= 0) argStart = lt;
            else if (lb >= 0) argStart = lb;
            if (argStart > 0) {
                return new ClickAction(cmdPart.substring(0, argStart).trim() + " ", false);
            }
            return new ClickAction(cmdPart, true);
        }
        if (plain.contains("/kp item help all")) return new ClickAction("/kp item help all", true);
        if (plain.contains("/kp help all")) return new ClickAction("/kp help all", true);
        if (plain.contains("Everyday item commands: /kp item")) return new ClickAction("/kp item", true);
        if (plain.contains("Everyday commands: /kp help")) return new ClickAction("/kp help", true);
        return null;
    }

    public static List<String> adminServerHelp(String version, String buyCmd,
                                                 boolean canManageItems, boolean shopConnected) {
        String ver = (version == null || version.trim().isEmpty()) ? "?" : version.trim();
        String cmd = (buyCmd == null || buyCmd.trim().isEmpty()) ? "/buy" : buyCmd.trim();
        if (!cmd.startsWith("/")) cmd = "/" + cmd;
        List<String> lines = new ArrayList<>();
        lines.add("&6=== KantoPay Admin &7(v" + ver + ") &6===");
        lines.add("&f/kp gui &7- Open the visual admin panel");
        lines.add("&f/kp setup <code> &7- Connect this server (one-time code)");
        lines.add("&f/kp status &7- Quick connection and queue status");
        lines.add("&f/kp reload [config|all] &7- Reload configs (or reconnect)");
        lines.add("&f/kp lookup <player> &7- Check a player's purchases");
        lines.add("&f/kp sendlink <player> <product> &7- Send a checkout link");
        lines.add("&f/kp menus &7- List synced store menus");
        lines.add("&f/kp products &7- List synced store products");
        lines.add("&f/kp goals &7- View community store goals");
        lines.add("&f/kp goalbar [on|off] &7- Toggle the goal boss bar");
        if (canManageItems) {
            lines.add("&f/kp item &7- Save and deliver custom items");
        }
        lines.add("&f/kp doctor &7- Full diagnostics");
        lines.add("&8More tools: &7/kp help all &8· "
                + (shopConnected ? "Shop: &7" + cmd : "Store offline (run /kp setup)"));
        return lines;
    }

    public static List<String> adminServerAdvancedHelp(String version) {
        String ver = (version == null || version.trim().isEmpty()) ? "?" : version.trim();
        List<String> lines = new ArrayList<>();
        lines.add("&6=== KantoPay Advanced Tools &7(v" + ver + ") &6===");
        lines.add("&f/kp test-delivery <player> <cmd> &7- Test a delivery command safely");
        lines.add("&f/kp celebrate <player> [product] &7- Preview celebration effects");
        lines.add("&f/kp lock-commands [preview|off] &7- Lock allowed delivery commands");
        lines.add("&f/kp replay <player|all> [dry-run] &7- Re-grant saved ranks after a wipe");
        lines.add("&f/kp redeliver <player> &7- Force-check pending rewards for a player");
        lines.add("&8Everyday commands: &7/kp help");
        return lines;
    }

    public static List<String> itemMainHelp(String version) {
        List<String> lines = new ArrayList<>();
        lines.add("&6=== KantoPay Custom Items &7(exact NBT and enchants) &6===");
        lines.add("&f/kp item gui &7- Visual browser for saved items");
        lines.add("&f/kp item import <id> [name] &7- Save the item in your hand");
        lines.add("&f/kp item list &7- View saved items and kits");
        lines.add("&f/kp item kit <id> <ids...> &7- Bundle saved items into a kit");
        lines.add("&f/kp item give <id> [player] &7- Give a saved item (used by products)");
        lines.add("&f/kp item sync &7- Sync saved items with dashboard");
        lines.add("&8More tools: &7/kp item help all");
        return lines;
    }

    public static List<String> itemAdvancedHelp(String version) {
        List<String> lines = new ArrayList<>();
        lines.add("&6=== KantoPay Item Tools &7(advanced) &6===");
        lines.add("&f/kp item edit <id> [name] &7- Replace a saved item with held item");
        lines.add("&f/kp item info <id> &7- Inspect a saved item or kit");
        lines.add("&f/kp item delete <id> &7- Remove a saved item");
        lines.add("&f/kp item scan [player|*] &7- Find delivered copies in inventories");
        lines.add("&f/kp item pull &7- Download items from dashboard only");
        lines.add("&8Everyday item commands: &7/kp item");
        return lines;
    }

    public static List<String> itemStaffHelp(String version) {
        return itemMainHelp(version);
    }

    public static List<String> adminProxyHelp(String version) {
        String ver = (version == null || version.trim().isEmpty()) ? "?" : version.trim();
        List<String> lines = new ArrayList<>();
        lines.add("&6=== KantoPay Proxy Admin &7(v" + ver + ") &6===");
        lines.add("&f/kp setup <code> &7- Connect this proxy (one-time code)");
        lines.add("&f/kp status &7- Quick connection and queue status");
        lines.add("&f/kp reload [config|all] &7- Reload configs (or reconnect)");
        lines.add("&f/kp lookup <player> &7- Check a player's purchases");
        lines.add("&f/kp redeliver <player> &7- Re-check pending deliveries");
        lines.add("&f/kp goals &7- View community store goals");
        lines.add("&f/kp doctor &7- Full diagnostics");
        lines.add("&8More tools: &7/kp help all &8· Shop runs on backend server");
        return lines;
    }

    public static List<String> adminProxyAdvancedHelp(String version) {
        String ver = (version == null || version.trim().isEmpty()) ? "?" : version.trim();
        List<String> lines = new ArrayList<>();
        lines.add("&6=== KantoPay Proxy Advanced Tools &7(v" + ver + ") &6===");
        lines.add("&f/kp test-delivery <player> <cmd> &7- Test a delivery command safely");
        lines.add("&f/kp celebrate <player> [product] &7- Preview celebration effects");
        lines.add("&f/kp lock-commands [preview|off] &7- Lock allowed delivery commands");
        lines.add("&f/kp replay <player|all> [dry-run] &7- Re-grant saved ranks after a wipe");
        lines.add("&8Everyday commands: &7/kp help");
        return lines;
    }

    public static List<String> adminFirstArgs(boolean isAdmin, boolean isItemStaff) {
        if (!isAdmin && !isItemStaff) return Collections.emptyList();
        if (!isAdmin) return Arrays.asList("help", "gui", "item");
        List<String> out = new ArrayList<>(Arrays.asList(
                "help", "gui", "status", "setup", "reload", "doctor",
                "lookup", "sendlink", "replay", "redeliver", "menus",
                "products", "goals", "goalbar",
                "test-delivery", "celebrate", "lock-commands"
        ));
        if (isItemStaff) out.add("item");
        return out;
    }

    public static List<String> proxyAdminFirstArgs(boolean isAdmin) {
        if (!isAdmin) return Collections.emptyList();
        return Arrays.asList(
                "help", "status", "setup", "reload", "doctor",
                "lookup", "redeliver", "replay", "goals",
                "test-delivery", "celebrate", "lock-commands"
        );
    }

    public static List<String> buyFirstArgs(boolean canBuy, boolean canGift, boolean canPurchases, boolean canRedeliver) {
        return buyFirstArgs(canBuy, canBuy, canBuy, canGift, canBuy, canBuy, canBuy, canPurchases, canRedeliver);
    }

    public static List<String> buyFirstArgs(boolean canBuy, boolean canCart, boolean canRenew,
                                            boolean canGift, boolean canLink, boolean canGoals,
                                            boolean canTop, boolean canPurchases, boolean canRedeliver) {
        if (!canBuy) return Collections.emptyList();
        List<String> out = new ArrayList<>(Arrays.asList("products", "code", "giftcard", "help"));
        if (canCart) out.add("cart");
        if (canTop) out.add("top");
        if (canRenew) out.add("renew");
        if (canLink) out.add("link");
        if (canGoals) out.add("goals");
        if (canGift) out.add("gift");
        if (canPurchases) out.add("purchases");
        if (canRedeliver) out.add("claim");
        return out;
    }

    public static boolean shouldHideRootCommand(String rawCommand, String pluginNamespace,
                                                boolean isAdmin, boolean isItemStaff,
                                                boolean primaryBuyActive) {
        return shouldHideRootCommand(rawCommand, pluginNamespace, isAdmin, isItemStaff, primaryBuyActive, true);
    }

    public static boolean shouldHideRootCommand(String rawCommand, String pluginNamespace,
                                                boolean isAdmin, boolean isItemStaff,
                                                boolean primaryBuyActive, boolean shopConnected) {
        if (rawCommand == null || rawCommand.isEmpty()) return false;
        String lower = rawCommand.toLowerCase(Locale.ROOT);
        String ns = (pluginNamespace == null || pluginNamespace.isEmpty())
                ? "kantopay"
                : pluginNamespace.toLowerCase(Locale.ROOT);
        if (lower.startsWith(ns + ":")) return true;
        if ((lower.equals("kantopay") || lower.equals("kp")) && !isAdmin && !isItemStaff) return true;
        if (!shopConnected) {
            return lower.equals("buy") || lower.equals("kpbuy") || lower.equals("cart")
                    || lower.equals("renew") || lower.equals("gift")
                    || lower.equals("purchases") || lower.equals("redeliver");
        }
        return primaryBuyActive && (lower.equals("kpbuy") || lower.equals("cart") || lower.equals("renew"));
    }
}
