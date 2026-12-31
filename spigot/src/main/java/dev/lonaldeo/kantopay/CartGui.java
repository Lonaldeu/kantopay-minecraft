package dev.lonaldeo.kantopay;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Interactive Bukkit chest GUI showing a player's multi-item shopping cart with quantity steppers,
 * estimated subtotal, promo/creator code and gift card buttons, and optional gift recipient toggle.
 */
final class CartGui implements KantoPayGui {

    private Inventory inventory;
    private final Map<Integer, Integer> slotToCartIndex = new HashMap<>();
    private final int clearSlot;
    private final int promoSlot;
    private final int giftCardSlot;
    private final int backSlot;
    private final int giftTargetSlot;
    private final int checkoutSlot;

    private CartGui(int clearSlot, int promoSlot, int giftCardSlot, int backSlot,
                    int giftTargetSlot, int checkoutSlot) {
        this.clearSlot = clearSlot;
        this.promoSlot = promoSlot;
        this.giftCardSlot = giftCardSlot;
        this.backSlot = backSlot;
        this.giftTargetSlot = giftTargetSlot;
        this.checkoutSlot = checkoutSlot;
    }

    static CartGui build(KantoPayPlugin plugin, Player player) {
        List<ShopEngine.CartItem> items = plugin.core.shop.cartItems(player.getName());
        Map<String, ShopData.CatalogProduct> catalog = plugin.core.shop.catalog();
        int shown = Math.min(items.size(), 45);
        int contentRows = MenuGui.clamp((int) Math.ceil(Math.max(1, shown) / 9.0), 1, 5);
        int size = (contentRows + 1) * 9;

        int totalCount = plugin.core.shop.cartCount(player.getName());
        String rawTitle = plugin.text("cart-title", "&8Shopping Cart &7({count})")
                .replace("{count}", String.valueOf(totalCount));
        String t = KantoPayGui.fitTitle(rawTitle);

        int clearSlot = size - 9;
        int promoSlot = size - 7;
        int giftCardSlot = size - 6;
        int backSlot = size - 5;
        int giftTargetSlot = player.hasPermission("kantopay.gift") ? size - 3 : -1;
        int checkoutSlot = size - 1;

        CartGui gui = new CartGui(clearSlot, promoSlot, giftCardSlot, backSlot, giftTargetSlot, checkoutSlot);
        Inventory inv = Bukkit.createInventory(gui, size, t);
        gui.inventory = inv;

        // Subtle toolbar separator
        ItemStack fill = KantoPayGui.filler();
        for (int s = size - 9; s < size; s++) {
            inv.setItem(s, fill);
        }

        double estTotal = 0.0;
        String samplePrice = null;

        for (int i = 0; i < shown; i++) {
            ShopEngine.CartItem ci = items.get(i);
            ShopData.CatalogProduct cp = catalog.get(ci.productId);
            String title = cp != null && cp.name != null ? RichText.literal(cp.name) : ci.productId;
            String rawUnit = cp != null
                    ? (cp.effectiveAmount != null && !cp.effectiveAmount.isEmpty() ? cp.effectiveAmount : cp.amount)
                    : null;
            if (cp != null && ci.variantId != null) {
                for (ShopData.Variant v : cp.variants) {
                    if (ci.variantId.equals(v.id)) {
                        title += " (" + RichText.literal(v.name) + ")";
                        String eff = v.effectiveAmount != null && !v.effectiveAmount.isEmpty()
                                ? v.effectiveAmount : v.amount;
                        if (eff != null && !eff.isEmpty()) rawUnit = eff;
                        break;
                    }
                }
            }
            double unitVal = rawUnit != null ? ShopData.parseMoney(rawUnit) : -1.0;
            if (unitVal >= 0.0 && rawUnit != null) {
                estTotal += unitVal * ci.quantity;
                if (samplePrice == null) samplePrice = rawUnit;
            }

            List<String> lore = new ArrayList<>();
            if (rawUnit != null && !rawUnit.isEmpty()) {
                lore.add("&aUnit: &f" + rawUnit);
            }
            if (unitVal >= 0.0 && rawUnit != null && ci.quantity > 1) {
                lore.add("&7Qty: &f" + ci.quantity + " &8(" + ShopData.formatLike(rawUnit, unitVal * ci.quantity) + ")");
            } else {
                lore.add("&7Qty: &f" + ci.quantity);
            }
            lore.add("&aLeft-click: &f+1 &8· &eRight-click: &f-1");
            lore.add("&cShift-click: &fRemove");

            ItemStack icon = MenuGui.baseItem(cp != null ? cp.icon : null, Material.PAPER);
            icon.setAmount(Math.max(1, Math.min(64, ci.quantity)));
            inv.setItem(i, KantoPayGui.styled(icon, "&f" + ci.quantity + "x " + title, lore));
            gui.slotToCartIndex.put(i, i);
        }

        ShopEngine.BuyerSession sess = plugin.core.shop.existingSession(player.getName());
        boolean hasPromo = sess != null && sess.promoCode != null && !sess.promoCode.isEmpty();
        boolean hasGiftCard = sess != null && sess.giftCardCode != null && !sess.giftCardCode.isEmpty();
        boolean hasGiftTarget = sess != null && sess.giftRecipient != null && !sess.giftRecipient.isEmpty();

        if (items.isEmpty()) {
            inv.setItem(4, KantoPayGui.styled(MenuGui.baseItem("GLASS_PANE", Material.PAPER),
                    plugin.text("cart-empty", "&7Your cart is empty.")));
        } else {
            inv.setItem(clearSlot, KantoPayGui.styled(new ItemStack(Material.BARRIER),
                    plugin.text("cart-btn-clear", "&cClear Cart")));

            List<String> checkoutLore = new ArrayList<>();
            checkoutLore.add("&7Items: &f" + totalCount);
            if (estTotal > 0.0 && samplePrice != null) {
                checkoutLore.add("&aEst. total: &f" + ShopData.formatLike(samplePrice, estTotal));
            }
            if (hasPromo) {
                checkoutLore.add("&aCode: &f" + Chat.sanitize(sess.promoCode));
            }
            if (hasGiftCard) {
                checkoutLore.add("&bGift card: &f" + Chat.sanitize(sess.giftCardCode));
            }
            if (hasGiftTarget) {
                checkoutLore.add("&dRecipient: &f" + Chat.sanitize(sess.giftRecipient));
            }
            checkoutLore.add("&e▶ Click to checkout");
            inv.setItem(checkoutSlot, KantoPayGui.styled(new ItemStack(Material.EMERALD),
                    plugin.text("cart-btn-checkout", "&a&lCheckout Cart"), checkoutLore));
        }

        // Promo / creator code button
        ItemStack promoItem = MenuGui.baseItem("NAME_TAG", Material.PAPER);
        if (hasPromo) {
            promoItem = KantoPayGui.styled(promoItem,
                    "&aPromo Code: &f" + Chat.sanitize(sess.promoCode),
                    "&7Applied to your checkout",
                    "&eLeft-click to change",
                    "&cRight-click to clear");
            ItemMeta pm = promoItem.getItemMeta();
            if (pm != null) {
                MenuGui.applyGlint(pm);
                promoItem.setItemMeta(pm);
            }
        } else {
            promoItem = KantoPayGui.styled(promoItem,
                    "&ePromo / Creator Code",
                    "&7Have a coupon or creator code?",
                    "&aClick to enter in chat");
        }
        inv.setItem(promoSlot, promoItem);

        // Gift card button
        ItemStack gcItem = new ItemStack(Material.PAPER);
        if (hasGiftCard) {
            gcItem = KantoPayGui.styled(gcItem,
                    "&bGift Card: &f" + Chat.sanitize(sess.giftCardCode),
                    "&7Applied to your checkout",
                    "&eLeft-click to change",
                    "&cRight-click to clear");
            ItemMeta gm = gcItem.getItemMeta();
            if (gm != null) {
                MenuGui.applyGlint(gm);
                gcItem.setItemMeta(gm);
            }
        } else {
            gcItem = KantoPayGui.styled(gcItem,
                    "&bGift Card",
                    "&7Redeem a store gift card code",
                    "&aClick to enter in chat");
        }
        inv.setItem(giftCardSlot, gcItem);

        // Back button
        inv.setItem(backSlot, KantoPayGui.styled(new ItemStack(Material.ARROW),
                plugin.text("variant-back", "&7← Back")));

        // Gift recipient button
        if (giftTargetSlot >= 0) {
            ItemStack head = MenuGui.baseItem("PLAYER_HEAD", Material.PAPER);
            if (hasGiftTarget) {
                head = KantoPayGui.styled(head,
                        "&dGift for: &f" + Chat.sanitize(sess.giftRecipient),
                        "&7Cart will be delivered to them",
                        "&eLeft-click to change",
                        "&cRight-click to buy for yourself");
                ItemMeta hm = head.getItemMeta();
                if (hm instanceof SkullMeta) {
                    MenuGui.applyHead((SkullMeta) hm, sess.giftRecipient);
                    head.setItemMeta(hm);
                }
            } else {
                head = KantoPayGui.styled(head,
                        "&dGift this Cart",
                        "&7Buying for yourself",
                        "&aClick to pick a player");
            }
            inv.setItem(giftTargetSlot, head);
        }

        return gui;
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }

    Integer cartIndexAt(int rawSlot) {
        return slotToCartIndex.get(rawSlot);
    }

    boolean isClear(int rawSlot) {
        return rawSlot == clearSlot;
    }

    boolean isPromo(int rawSlot) {
        return rawSlot == promoSlot;
    }

    boolean isGiftCard(int rawSlot) {
        return rawSlot == giftCardSlot;
    }

    boolean isGiftTarget(int rawSlot) {
        return giftTargetSlot >= 0 && rawSlot == giftTargetSlot;
    }

    boolean isCheckout(int rawSlot) {
        return rawSlot == checkoutSlot;
    }

    boolean isBack(int rawSlot) {
        return rawSlot == backSlot;
    }
}
