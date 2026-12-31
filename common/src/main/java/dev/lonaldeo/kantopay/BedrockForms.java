package dev.lonaldeo.kantopay;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Native Bedrock Edition UI menus using Floodgate + Cumulus forms reached purely through
 * reflection.
 *
 * Keeping Cumulus and Floodgate behind reflection keeps a single jar shipping cleanly to servers
 * without Geyser/Floodgate installed. All method lookups run against public Cumulus/Floodgate
 * interfaces rather than runtime implementation classes.
 */
final class BedrockForms {

    interface MenuActions {
        void buyProduct(ShopData.CatalogProduct product, String variantId);
        void openMenu(ShopData.Menu menu);
        void runAction(String action);
        void runCommands(List<String> commands);
        void reopenMenu(ShopData.Menu menu);
    }

    private static volatile boolean classAbsent;
    private static volatile boolean methodsReady;
    private static volatile Method getFloodgateApi;
    private static volatile Method getFloodgatePlayer;
    private static volatile Method sendForm;
    private static volatile Method simpleBuilder;
    private static volatile Method simpleTitle;
    private static volatile Method simpleContent;
    private static volatile Method simpleButton;
    private static volatile Method simpleButtonImage;
    private static volatile Object formImageTypeUrl;
    private static volatile Method simpleHandler;
    private static volatile Method simpleBuild;
    private static volatile Method simpleClickedId;
    private static volatile Method customBuilder;
    private static volatile Method customTitle;
    private static volatile Method customInput;
    private static volatile Method customDropdown;
    private static volatile Method customToggle;
    private static volatile Method customHandler;
    private static volatile Method customBuild;
    private static volatile Method customAsInput;
    private static volatile Method customAsDropdown;
    private static volatile Method customAsToggle;
    private static volatile Method modalBuilder;
    private static volatile Method modalTitle;
    private static volatile Method modalContent;
    private static volatile Method modalButton1;
    private static volatile Method modalButton2;
    private static volatile Method modalHandler;
    private static volatile Method modalBuild;
    private static volatile Method modalClickedButtonId;

    private BedrockForms() {
    }

    static synchronized void reset() {
        classAbsent = false;
        methodsReady = false;
        getFloodgateApi = null;
        getFloodgatePlayer = null;
        sendForm = null;
        simpleBuilder = null;
        simpleTitle = null;
        simpleContent = null;
        simpleButton = null;
        simpleButtonImage = null;
        formImageTypeUrl = null;
        simpleHandler = null;
        simpleBuild = null;
        simpleClickedId = null;
        customBuilder = null;
        customTitle = null;
        customInput = null;
        customDropdown = null;
        customToggle = null;
        customHandler = null;
        customBuild = null;
        customAsInput = null;
        customAsDropdown = null;
        customAsToggle = null;
        modalBuilder = null;
        modalTitle = null;
        modalContent = null;
        modalButton1 = null;
        modalButton2 = null;
        modalHandler = null;
        modalBuild = null;
        modalClickedButtonId = null;
    }

    private static synchronized boolean init() {
        if (methodsReady) return true;
        if (classAbsent) return false;
        try {
            Class<?> fgApi = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
            Class<?> fgPlayer = Class.forName("org.geysermc.floodgate.api.player.FloodgatePlayer");
            Class<?> formCls = Class.forName("org.geysermc.cumulus.form.Form");
            Class<?> sCls = Class.forName("org.geysermc.cumulus.form.SimpleForm");
            Class<?> sbCls = Class.forName("org.geysermc.cumulus.form.SimpleForm$Builder");
            Class<?> srCls = Class.forName("org.geysermc.cumulus.response.SimpleFormResponse");
            Class<?> cCls = Class.forName("org.geysermc.cumulus.form.CustomForm");
            Class<?> cbCls = Class.forName("org.geysermc.cumulus.form.CustomForm$Builder");
            Class<?> crCls = Class.forName("org.geysermc.cumulus.response.CustomFormResponse");

            getFloodgateApi = fgApi.getMethod("getInstance");
            getFloodgatePlayer = fgApi.getMethod("getPlayer", UUID.class);
            sendForm = fgPlayer.getMethod("sendForm", formCls);

            simpleBuilder = sCls.getMethod("builder");
            simpleTitle = sbCls.getMethod("title", String.class);
            simpleContent = sbCls.getMethod("content", String.class);
            simpleButton = sbCls.getMethod("button", String.class);
            try {
                Class<?> imgType = Class.forName("org.geysermc.cumulus.util.FormImage$Type");
                formImageTypeUrl = Enum.valueOf(imgType.asSubclass(Enum.class), "URL");
                simpleButtonImage = sbCls.getMethod("button", String.class, imgType, String.class);
            } catch (Throwable ignored) {
                simpleButtonImage = null;
                formImageTypeUrl = null;
            }
            simpleHandler = sbCls.getMethod("validResultHandler", Consumer.class);
            simpleBuild = sbCls.getMethod("build");
            simpleClickedId = srCls.getMethod("clickedButtonId");

            customBuilder = cCls.getMethod("builder");
            customTitle = cbCls.getMethod("title", String.class);
            customInput = cbCls.getMethod("input", String.class, String.class, String.class);
            try {
                customDropdown = cbCls.getMethod("dropdown", String.class, List.class, int.class);
                customToggle = cbCls.getMethod("toggle", String.class, boolean.class);
                customAsDropdown = crCls.getMethod("asDropdown", int.class);
                customAsToggle = crCls.getMethod("asToggle", int.class);
            } catch (Throwable ignored) {
            }
            customHandler = cbCls.getMethod("validResultHandler", Consumer.class);
            customBuild = cbCls.getMethod("build");
            customAsInput = crCls.getMethod("asInput", int.class);

            try {
                Class<?> mCls = Class.forName("org.geysermc.cumulus.form.ModalForm");
                Class<?> mbCls = Class.forName("org.geysermc.cumulus.form.ModalForm$Builder");
                Class<?> mrCls = Class.forName("org.geysermc.cumulus.response.ModalFormResponse");
                modalBuilder = mCls.getMethod("builder");
                modalTitle = mbCls.getMethod("title", String.class);
                modalContent = mbCls.getMethod("content", String.class);
                modalButton1 = mbCls.getMethod("button1", String.class);
                modalButton2 = mbCls.getMethod("button2", String.class);
                modalHandler = mbCls.getMethod("validResultHandler", Consumer.class);
                modalBuild = mbCls.getMethod("build");
                modalClickedButtonId = mrCls.getMethod("clickedButtonId");
            } catch (Throwable ignored) {
                modalBuilder = null;
            }

            methodsReady = true;
            return true;
        } catch (ClassNotFoundException e) {
            classAbsent = true;
            return false;
        } catch (Throwable t) {
            classAbsent = true;
            return false;
        }
    }

    static boolean isBedrockFormPlayer(KantoPayCore core, String uuid) {
        if (core == null || uuid == null || uuid.isEmpty()) return false;
        if (!core.config().getBoolean("bedrock-forms", true)) return false;
        return Floodgate.isBedrock(uuid) && init() && resolvePlayer(uuid) != null;
    }

    private static Object resolvePlayer(String uuid) {
        try {
            Object api = getFloodgateApi.invoke(null);
            if (api == null) return null;
            return getFloodgatePlayer.invoke(api, UUID.fromString(uuid));
        } catch (Throwable t) {
            return null;
        }
    }

    static boolean openMenu(KantoPayCore core, String playerName, String uuid, ShopData.Menu menu,
                            Map<String, ShopData.CatalogProduct> catalog, MenuActions actions) {
        return openMenu(core, playerName, uuid, menu, catalog, actions, true, true, true);
    }

    static boolean openMenu(KantoPayCore core, String playerName, String uuid, ShopData.Menu menu,
                            Map<String, ShopData.CatalogProduct> catalog, MenuActions actions,
                            boolean canBuy, boolean canCart, boolean canGift) {
        if (!isBedrockFormPlayer(core, uuid) || menu == null) return false;
        Object fgPlayer = resolvePlayer(uuid);
        if (fgPlayer == null) return false;

        try {
            List<ShopData.Slot> entries = new ArrayList<>();
            List<String> labels = new ArrayList<>();
            List<String> icons = new ArrayList<>();
            for (ShopData.Slot s : menu.layout) {
                if ("product".equals(s.type) && s.productId != null) {
                    if (!canBuy) continue;
                    ShopData.CatalogProduct cp = catalog.get(s.productId);
                    if (cp == null) continue;
                    String title = s.name != null && !ShopData.isBlankItemName(s.name)
                            ? RichText.toLegacy(ShopData.expandPlaceholders(core, playerName, s.name, null))
                            : Chat.sanitize(cp.name == null ? "Item" : cp.name);
                    String price = RichText.toLegacy(ShopEngine.displayPrice(core, playerName, cp));
                    labels.add(title + "\n§a" + price);
                    icons.add(validUrl(cp.imageUrl));
                    entries.add(s);
                } else if ("menu".equals(s.type) && s.menuId != null) {
                    ShopData.Menu sub = core.shop.findById(s.menuId);
                    String title = s.name != null && !ShopData.isBlankItemName(s.name)
                            ? RichText.toLegacy(ShopData.expandPlaceholders(core, playerName, s.name, null))
                            : (sub != null && sub.name != null ? RichText.toLegacy(sub.name) : "Menu");
                    labels.add(title);
                    icons.add(null);
                    entries.add(s);
                } else if ("item".equals(s.type) && ((s.action != null && !s.action.trim().isEmpty())
                        || (s.commands != null && !s.commands.isEmpty()))) {
                    String title = s.name != null && !ShopData.isBlankItemName(s.name)
                            ? RichText.toLegacy(ShopData.expandPlaceholders(core, playerName, s.name, null))
                            : "Action";
                    labels.add(title);
                    icons.add(null);
                    entries.add(s);
                }
            }

            ShopEngine.BuyerSession session = core.shop.existingSession(playerName);
            StringBuilder info = new StringBuilder();
            info.append("§7Store: §f").append(Chat.sanitize(core.storeName));
            if (session != null && session.promoCode != null) {
                info.append("\n§aCode: §f").append(Chat.sanitize(session.promoCode));
            }
            if (session != null && session.giftCardCode != null) {
                info.append("\n§aGift card: §f").append(Chat.sanitize(session.giftCardCode));
            }
            if (session != null && session.giftRecipient != null) {
                info.append("\n§eGifting to: §f").append(Chat.sanitize(session.giftRecipient));
            }

            Object builder = simpleBuilder.invoke(null);
            simpleTitle.invoke(builder, RichText.toLegacy(ShopData.expandPlaceholders(core, playerName, menu.name, null)));
            simpleContent.invoke(builder, info.toString());
            for (int i = 0; i < labels.size(); i++) {
                String lbl = labels.get(i);
                String icon = icons.get(i);
                if (icon != null && simpleButtonImage != null && formImageTypeUrl != null) {
                    simpleButtonImage.invoke(builder, lbl, formImageTypeUrl, icon);
                } else {
                    simpleButton.invoke(builder, lbl);
                }
            }
            final int cartCount = canCart ? core.shop.cartCount(playerName) : 0;
            final int cartBtnIdx = (canCart && cartCount > 0) ? entries.size() : -1;
            if (cartBtnIdx >= 0) {
                simpleButton.invoke(builder, "§aShopping Cart (" + cartCount + ")");
            }
            final boolean showCodesBtn = canBuy || canGift;
            final int codesBtnIdx = showCodesBtn ? (cartBtnIdx >= 0 ? entries.size() + 1 : entries.size()) : -1;
            if (showCodesBtn) {
                simpleButton.invoke(builder, canGift ? "§bCodes, Gift Cards & Gifting" : "§bPromo & Gift Card Codes");
            }

            final Consumer<Object> handler = response -> {
                try {
                    int idx = (Integer) simpleClickedId.invoke(response);
                    if (cartBtnIdx >= 0 && idx == cartBtnIdx) {
                        core.platform.sync(() -> actions.runAction("cart"));
                        return;
                    }
                    if (codesBtnIdx >= 0 && idx == codesBtnIdx) {
                        core.platform.sync(() -> openCodesAndGiftForm(core, playerName, uuid, menu, actions, canBuy, canGift));
                        return;
                    }
                    if (idx < 0 || idx >= entries.size()) return;
                    ShopData.Slot slot = entries.get(idx);
                    core.platform.sync(() -> {
                        if ("product".equals(slot.type) && slot.productId != null) {
                            if (!canBuy) return;
                            ShopData.CatalogProduct cp = catalog.get(slot.productId);
                            if (cp != null) actions.buyProduct(cp, null);
                        } else if ("menu".equals(slot.type) && slot.menuId != null) {
                            ShopData.Menu sub = core.shop.findById(slot.menuId);
                            if (sub != null) actions.openMenu(sub);
                        } else if ("item".equals(slot.type)) {
                            if (slot.action != null && !slot.action.trim().isEmpty()) {
                                actions.runAction(slot.action);
                            }
                            if (slot.commands != null && !slot.commands.isEmpty()) {
                                if (!canBuy) return;
                                actions.runCommands(slot.commands);
                            }
                        }
                    });
                } catch (Throwable ignored) {
                }
            };
            simpleHandler.invoke(builder, handler);
            Object form = simpleBuild.invoke(builder);
            sendForm.invoke(fgPlayer, form);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean openVariants(KantoPayCore core, String playerName, String uuid,
                                ShopData.CatalogProduct product, ShopData.Menu parentMenu, MenuActions actions) {
        if (!isBedrockFormPlayer(core, uuid) || product == null) return false;
        Object fgPlayer = resolvePlayer(uuid);
        if (fgPlayer == null) return false;

        try {
            Object builder = simpleBuilder.invoke(null);
            simpleTitle.invoke(builder, "Choose: " + Chat.sanitize(product.name == null ? "" : product.name));
            simpleContent.invoke(builder, "§7Tap an option below to start checkout.");
            for (ShopData.Variant v : product.variants) {
                String p = v.effectiveAmount != null ? v.effectiveAmount : v.amount;
                String lbl = Chat.sanitize(v.name == null ? "Option" : v.name)
                        + (p != null ? "\n§a" + Chat.sanitize(p) : "");
                simpleButton.invoke(builder, lbl);
            }
            final int backIdx = parentMenu != null ? product.variants.size() : -1;
            if (parentMenu != null) {
                simpleButton.invoke(builder, "§7<- Back");
            }
            final Consumer<Object> handler = response -> {
                try {
                    int idx = (Integer) simpleClickedId.invoke(response);
                    if (parentMenu != null && idx == backIdx) {
                        core.platform.sync(() -> actions.openMenu(parentMenu));
                        return;
                    }
                    if (idx >= 0 && idx < product.variants.size()) {
                        ShopData.Variant v = product.variants.get(idx);
                        core.platform.sync(() -> actions.buyProduct(product, v.id));
                    }
                } catch (Throwable ignored) {
                }
            };
            simpleHandler.invoke(builder, handler);
            sendForm.invoke(fgPlayer, simpleBuild.invoke(builder));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void openCodesAndGiftForm(KantoPayCore core, String playerName, String uuid,
                                             ShopData.Menu returnMenu, MenuActions actions,
                                             boolean canBuy, boolean canGift) {
        openCodesAndGiftForm(core, playerName, uuid, canBuy, canGift, () -> {
            if (returnMenu != null) core.platform.sync(() -> actions.reopenMenu(returnMenu));
        });
    }

    private static void openCodesAndGiftForm(KantoPayCore core, String playerName, String uuid,
                                             boolean canBuy, boolean canGift, Runnable onDone) {
        Object fgPlayer = resolvePlayer(uuid);
        if (fgPlayer == null) return;
        ShopEngine.BuyerSession s = core.shop.existingSession(playerName);
        String curPromo = s != null && s.promoCode != null ? s.promoCode : "";
        String curCard = s != null && s.giftCardCode != null ? s.giftCardCode : "";
        String curGift = s != null && s.giftRecipient != null ? s.giftRecipient : "";
        try {
            Object builder = customBuilder.invoke(null);
            customTitle.invoke(builder, canGift ? "Codes & Gifting" : "Promo & Gift Cards");
            int nextIdx = 0;
            final int promoIdx = canBuy ? nextIdx++ : -1;
            if (promoIdx >= 0) {
                customInput.invoke(builder, "Promo or creator code (optional)", "Code or clear", curPromo);
            }
            final int cardIdx = canBuy ? nextIdx++ : -1;
            if (cardIdx >= 0) {
                customInput.invoke(builder, "Gift card code (optional)", "XXXX-XXXX-XXXX-XXXX or clear", curCard);
            }
            final int giftIdx = canGift ? nextIdx++ : -1;
            if (giftIdx >= 0) {
                customInput.invoke(builder, "Gift recipient (optional)", "Player name (blank = self)", curGift);
            }
            final Consumer<Object> handler = response -> {
                try {
                    String promo = promoIdx >= 0 ? asInput(response, promoIdx) : null;
                    String card = cardIdx >= 0 ? asInput(response, cardIdx) : null;
                    String gift = giftIdx >= 0 ? asInput(response, giftIdx) : null;
                    handleFormCodes(core, playerName, promo, card, gift, canBuy, canGift, onDone);
                } catch (Throwable ignored) {
                }
            };
            customHandler.invoke(builder, handler);
            sendForm.invoke(fgPlayer, customBuild.invoke(builder));
        } catch (Throwable ignored) {
        }
    }

    private static void handleFormCodes(KantoPayCore core, String playerName, String promo,
                                        String card, String gift, boolean canBuy, boolean canGift,
                                        Runnable finish) {
        if (canGift && gift != null) {
            core.shop.setGiftRecipient(playerName, gift);
        }
        core.platform.async(() -> {
            if (canBuy && promo != null) {
                String trimmed = promo.trim();
                ShopEngine.BuyerSession cur = core.shop.existingSession(playerName);
                String prev = cur != null && cur.promoCode != null ? cur.promoCode : "";
                if (!trimmed.equals(prev)) {
                    String[] msg = new String[2];
                    core.shop.applyPromoCodeSync(playerName, trimmed.isEmpty() ? "clear" : trimmed, msg);
                    String line = msg[0] != null ? msg[0] : msg[1];
                    if (line != null && !line.isEmpty()) core.platform.sync(() -> core.platform.sendMessage(playerName, line));
                }
            }
            if (canBuy && card != null) {
                String trimmed = card.trim();
                ShopEngine.BuyerSession cur = core.shop.existingSession(playerName);
                String prev = cur != null && cur.giftCardCode != null ? cur.giftCardCode : "";
                if (!trimmed.equals(prev)) {
                    String[] msg = new String[2];
                    core.shop.applyGiftCardSync(playerName, trimmed.isEmpty() ? "clear" : trimmed, msg);
                    String line = msg[0] != null ? msg[0] : msg[1];
                    if (line != null && !line.isEmpty()) core.platform.sync(() -> core.platform.sendMessage(playerName, line));
                }
            }
            finish.run();
        });
    }

    static boolean openCheckoutSummary(KantoPayCore core, String playerName, String uuid,
                                       ShopData.CheckoutResult res) {
        if (!isBedrockFormPlayer(core, uuid) || res == null || res.freeOrder || res.needsRecipientConfirm) {
            return false;
        }
        Object fgPlayer = resolvePlayer(uuid);
        if (fgPlayer == null) return false;
        try {
            StringBuilder body = new StringBuilder();
            if (res.productName != null && !res.productName.isEmpty()) {
                body.append("§fItem: §e").append(Chat.sanitize(res.productName)).append("\n");
            }
            if (res.amount != null && !res.amount.isEmpty()) {
                body.append("§fTotal: §a").append(Chat.sanitize(res.amount)).append("\n");
            }
            if (res.giftRecipient != null && !res.giftRecipient.isEmpty()) {
                body.append("§fGift for: §b").append(Chat.sanitize(res.giftRecipient)).append("\n");
            }
            body.append("\n§7Open this payment link in your browser:\n§f").append(res.payUrl)
                    .append("\n\n§7Or scan the QR Ph map placed in your hand.");

            Object builder = simpleBuilder.invoke(null);
            simpleTitle.invoke(builder, "Complete Purchase");
            simpleContent.invoke(builder, body.toString());
            simpleButton.invoke(builder, "Close");
            sendForm.invoke(fgPlayer, simpleBuild.invoke(builder));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean openGiftConfirm(KantoPayCore core, String playerName, String uuid,
                                   String recipient, String productName, Runnable onConfirm) {
        if (!isBedrockFormPlayer(core, uuid) || modalBuilder == null) return false;
        Object fgPlayer = resolvePlayer(uuid);
        if (fgPlayer == null) return false;
        try {
            Object builder = modalBuilder.invoke(null);
            modalTitle.invoke(builder, "Confirm Gift");
            modalContent.invoke(builder, "§e" + Chat.sanitize(recipient) + " §7has never joined this server.\n"
                    + "Double-check the spelling before buying §f" + Chat.sanitize(productName) + "§7 for them.");
            modalButton1.invoke(builder, "§aConfirm Gift");
            modalButton2.invoke(builder, "§cCancel");
            final Consumer<Object> handler = response -> {
                try {
                    int btn = (Integer) modalClickedButtonId.invoke(response);
                    if (btn == 0 && onConfirm != null) {
                        core.platform.sync(onConfirm);
                    }
                } catch (Throwable ignored) {
                }
            };
            modalHandler.invoke(builder, handler);
            sendForm.invoke(fgPlayer, modalBuild.invoke(builder));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean openCheckoutInputs(KantoPayCore core, String playerName, String uuid,
                                      ShopData.CatalogProduct cp,
                                      Consumer<Map<String, String>> onSubmit) {
        if (!isBedrockFormPlayer(core, uuid) || cp == null || cp.checkoutInputs.isEmpty()) return false;
        Object fgPlayer = resolvePlayer(uuid);
        if (fgPlayer == null) return false;
        try {
            Object builder = customBuilder.invoke(null);
            customTitle.invoke(builder, Chat.sanitize(cp.name == null ? "Checkout" : cp.name));
            final List<ShopData.CheckoutInput> ordered = new ArrayList<>(cp.checkoutInputs);
            final List<String> kinds = new ArrayList<>(ordered.size());
            for (ShopData.CheckoutInput in : ordered) {
                String lbl = Chat.sanitize(in.label != null ? in.label : in.key) + (in.required ? " *" : "");
                String type = in.type == null ? "text" : in.type.toLowerCase(java.util.Locale.ROOT);
                if (("select".equals(type) || "dropdown".equals(type)) && !in.options.isEmpty() && customDropdown != null) {
                    int defIdx = in.defaultValue != null ? Math.max(0, in.options.indexOf(in.defaultValue)) : 0;
                    customDropdown.invoke(builder, lbl, in.options, defIdx);
                    kinds.add("dropdown");
                } else if (("boolean".equals(type) || "toggle".equals(type) || "checkbox".equals(type)) && customToggle != null) {
                    boolean defBool = "true".equalsIgnoreCase(in.defaultValue) || "1".equals(in.defaultValue);
                    customToggle.invoke(builder, lbl, defBool);
                    kinds.add("toggle");
                } else {
                    customInput.invoke(builder, lbl, in.defaultValue != null ? in.defaultValue : "",
                            in.defaultValue != null ? in.defaultValue : "");
                    kinds.add("input");
                }
            }
            final Consumer<Object> handler = response -> {
                try {
                    Map<String, String> vars = new java.util.LinkedHashMap<>();
                    for (int i = 0; i < ordered.size(); i++) {
                        ShopData.CheckoutInput in = ordered.get(i);
                        String k = kinds.get(i);
                        String val;
                        if ("dropdown".equals(k)) {
                            int idx = (Integer) customAsDropdown.invoke(response, i);
                            val = (idx >= 0 && idx < in.options.size()) ? in.options.get(idx) : "";
                        } else if ("toggle".equals(k)) {
                            boolean b = (Boolean) customAsToggle.invoke(response, i);
                            val = b ? "true" : "false";
                        } else {
                            val = asInput(response, i);
                        }
                        if (in.required && (val == null || val.trim().isEmpty())) {
                            core.platform.sync(() -> core.platform.sendMessage(playerName,
                                    "&cPlease fill in &f" + Chat.sanitize(in.label != null ? in.label : in.key) + "&c."));
                            return;
                        }
                        if (val != null && !val.trim().isEmpty()) {
                            vars.put(in.key, val.trim());
                        }
                    }
                    if (onSubmit != null) core.platform.sync(() -> onSubmit.accept(vars));
                } catch (Throwable ignored) {
                }
            };
            customHandler.invoke(builder, handler);
            sendForm.invoke(fgPlayer, customBuild.invoke(builder));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean openCart(KantoPayCore core, String playerName, String uuid,
                            Runnable onCheckout, Runnable onOpenStore, Runnable onOpenGiftPicker) {
        return openCart(core, playerName, uuid, onCheckout, onOpenStore, onOpenGiftPicker, true, true);
    }

    static boolean openCart(KantoPayCore core, String playerName, String uuid,
                            Runnable onCheckout, Runnable onOpenStore, Runnable onOpenGiftPicker,
                            boolean canBuy, boolean canGift) {
        if (!isBedrockFormPlayer(core, uuid)) return false;
        Object fgPlayer = resolvePlayer(uuid);
        if (fgPlayer == null) return false;
        try {
            List<ShopEngine.CartItem> items = core.shop.cartItems(playerName);
            Map<String, ShopData.CatalogProduct> catalog = core.shop.catalog();
            int totalCount = core.shop.cartCount(playerName);
            ShopEngine.BuyerSession sess = core.shop.existingSession(playerName);

            double estTotal = 0.0;
            String samplePrice = null;
            List<String> itemLabels = new ArrayList<>(items.size());
            for (ShopEngine.CartItem ci : items) {
                ShopData.CatalogProduct cp = catalog.get(ci.productId);
                String name = cp != null && cp.name != null ? Chat.sanitize(cp.name) : ci.productId;
                String rawUnit = cp != null
                        ? (cp.effectiveAmount != null && !cp.effectiveAmount.isEmpty() ? cp.effectiveAmount : cp.amount)
                        : null;
                if (cp != null && ci.variantId != null) {
                    for (ShopData.Variant v : cp.variants) {
                        if (ci.variantId.equals(v.id)) {
                            name += " (" + Chat.sanitize(v.name) + ")";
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
                itemLabels.add(ci.quantity + "x " + name + (rawUnit != null && !rawUnit.isEmpty() ? "\n§a" + rawUnit : ""));
            }

            String estStr = (estTotal > 0.0 && samplePrice != null) ? ShopData.formatLike(samplePrice, estTotal) : null;
            StringBuilder body = new StringBuilder();
            if (items.isEmpty()) {
                body.append("§7Your cart is empty.");
            } else {
                body.append("§7Items: §f").append(totalCount);
                if (estStr != null) body.append(" §8· §aEst. total: §f").append(estStr);
            }
            if (sess != null && sess.promoCode != null && !sess.promoCode.isEmpty()) {
                body.append("\n§aCode: §f").append(Chat.sanitize(sess.promoCode));
            }
            if (sess != null && sess.giftCardCode != null && !sess.giftCardCode.isEmpty()) {
                body.append("\n§bGift card: §f").append(Chat.sanitize(sess.giftCardCode));
            }
            if (sess != null && sess.giftRecipient != null && !sess.giftRecipient.isEmpty()) {
                body.append("\n§dGifting to: §f").append(Chat.sanitize(sess.giftRecipient));
            }

            Object builder = simpleBuilder.invoke(null);
            simpleTitle.invoke(builder, "Shopping Cart (" + totalCount + ")");
            simpleContent.invoke(builder, body.toString());

            final List<Runnable> actions = new ArrayList<>();
            if (!items.isEmpty() && canBuy) {
                simpleButton.invoke(builder, "§a§lCheckout Cart" + (estStr != null ? "\n§7Est. " + estStr : ""));
                actions.add(() -> {
                    if (onCheckout != null) core.platform.sync(onCheckout);
                });
            }
            if (!items.isEmpty()) {
                for (int i = 0; i < items.size(); i++) {
                    final int idx = i;
                    final String itemTitle = itemLabels.get(i).replace('\n', ' ');
                    simpleButton.invoke(builder, itemLabels.get(i));
                    actions.add(() -> openCartItemEditForm(core, playerName, uuid, idx, itemTitle,
                            onCheckout, onOpenStore, onOpenGiftPicker, canBuy, canGift));
                }
            }
            if (canBuy) {
                simpleButton.invoke(builder, "§bPromo / Gift Card Codes");
                actions.add(() -> openCodesAndGiftForm(core, playerName, uuid, true, canGift, () ->
                        core.platform.sync(() -> openCart(core, playerName, uuid, onCheckout, onOpenStore, onOpenGiftPicker, canBuy, canGift))));
            }
            if (canGift && onOpenGiftPicker != null) {
                simpleButton.invoke(builder, "§dGift this Cart");
                actions.add(() -> core.platform.sync(onOpenGiftPicker));
            }
            if (!items.isEmpty()) {
                simpleButton.invoke(builder, "§cClear Cart");
                actions.add(() -> {
                    core.shop.clearCart(playerName);
                    core.platform.sync(() -> openCart(core, playerName, uuid, onCheckout, onOpenStore, onOpenGiftPicker, canBuy, canGift));
                });
            }
            if (onOpenStore != null && canBuy) {
                simpleButton.invoke(builder, "§7<- Back to Store");
                actions.add(() -> core.platform.sync(onOpenStore));
            }

            final Consumer<Object> handler = response -> {
                try {
                    int idx = (Integer) simpleClickedId.invoke(response);
                    if (idx >= 0 && idx < actions.size()) {
                        actions.get(idx).run();
                    }
                } catch (Throwable ignored) {
                }
            };
            simpleHandler.invoke(builder, handler);
            sendForm.invoke(fgPlayer, simpleBuild.invoke(builder));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void openCartItemEditForm(KantoPayCore core, String playerName, String uuid,
                                             int cartIndex, String itemTitle,
                                             Runnable onCheckout, Runnable onOpenStore, Runnable onOpenGiftPicker,
                                             boolean canBuy, boolean canGift) {
        Object fgPlayer = resolvePlayer(uuid);
        if (fgPlayer == null) return;
        try {
            Object builder = simpleBuilder.invoke(null);
            simpleTitle.invoke(builder, "Edit Cart Item");
            simpleContent.invoke(builder, "§f" + itemTitle);
            simpleButton.invoke(builder, "§a+1 Quantity");
            simpleButton.invoke(builder, "§e-1 Quantity");
            simpleButton.invoke(builder, "§cRemove Item");
            simpleButton.invoke(builder, "§7<- Back to Cart");
            final Consumer<Object> handler = response -> {
                try {
                    int btn = (Integer) simpleClickedId.invoke(response);
                    if (btn == 0) core.shop.adjustCartQty(playerName, cartIndex, 1);
                    else if (btn == 1) core.shop.adjustCartQty(playerName, cartIndex, -1);
                    else if (btn == 2) core.shop.removeFromCart(playerName, cartIndex);
                    core.platform.sync(() -> openCart(core, playerName, uuid, onCheckout, onOpenStore, onOpenGiftPicker, canBuy, canGift));
                } catch (Throwable ignored) {
                }
            };
            simpleHandler.invoke(builder, handler);
            sendForm.invoke(fgPlayer, simpleBuild.invoke(builder));
        } catch (Throwable ignored) {
        }
    }

    static boolean openGiftPicker(KantoPayCore core, String playerName, String uuid,
                                  List<String> onlineOthers, Consumer<String> onSelected,
                                  Runnable onClear, Runnable onBack) {
        if (!isBedrockFormPlayer(core, uuid)) return false;
        Object fgPlayer = resolvePlayer(uuid);
        if (fgPlayer == null) return false;
        try {
            ShopEngine.BuyerSession sess = core.shop.existingSession(playerName);
            String activeRec = (sess != null && sess.giftRecipient != null && !sess.giftRecipient.isEmpty())
                    ? sess.giftRecipient : null;
            Object builder = simpleBuilder.invoke(null);
            simpleTitle.invoke(builder, "Pick a Player to Gift");
            simpleContent.invoke(builder, activeRec != null
                    ? "§dCurrently gifting to: §f" + Chat.sanitize(activeRec)
                    : "§7Tap a player below or type an offline username.");

            final List<Runnable> actions = new ArrayList<>();
            simpleButton.invoke(builder, "§eType Offline Player Name");
            actions.add(() -> openOfflineGiftInputForm(core, playerName, uuid, onSelected));
            if (activeRec != null && onClear != null) {
                simpleButton.invoke(builder, "§cClear Gift Mode (§f" + Chat.sanitize(activeRec) + "§c)");
                actions.add(() -> core.platform.sync(onClear));
            }
            if (onlineOthers != null) {
                for (String target : onlineOthers) {
                    if (target == null || target.isEmpty()) continue;
                    final String chosen = target;
                    simpleButton.invoke(builder, "§f" + Chat.sanitize(chosen) + "\n§aTap to gift");
                    actions.add(() -> {
                        if (onSelected != null) core.platform.sync(() -> onSelected.accept(chosen));
                    });
                }
            }
            simpleButton.invoke(builder, "§7<- Back");
            actions.add(() -> {
                if (onBack != null) core.platform.sync(onBack);
            });

            final Consumer<Object> handler = response -> {
                try {
                    int idx = (Integer) simpleClickedId.invoke(response);
                    if (idx >= 0 && idx < actions.size()) actions.get(idx).run();
                } catch (Throwable ignored) {
                }
            };
            simpleHandler.invoke(builder, handler);
            sendForm.invoke(fgPlayer, simpleBuild.invoke(builder));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void openOfflineGiftInputForm(KantoPayCore core, String playerName, String uuid,
                                                 Consumer<String> onSelected) {
        Object fgPlayer = resolvePlayer(uuid);
        if (fgPlayer == null) return;
        try {
            Object builder = customBuilder.invoke(null);
            customTitle.invoke(builder, "Gift Offline Player");
            customInput.invoke(builder, "Player username", "Exact in-game name", "");
            final Consumer<Object> handler = response -> {
                try {
                    String raw = asInput(response, 0).trim();
                    if (raw.isEmpty()) {
                        core.platform.sync(() -> core.platform.sendMessage(playerName, "&cPlayer name cannot be empty."));
                        return;
                    }
                    if (raw.equalsIgnoreCase(playerName)) {
                        core.platform.sync(() -> core.platform.sendMessage(playerName,
                                "&eGifting yourself? Use &f" + core.shop.displayBuyCommand() + " <product>&e instead."));
                        return;
                    }
                    if (onSelected != null) core.platform.sync(() -> onSelected.accept(raw));
                } catch (Throwable ignored) {
                }
            };
            customHandler.invoke(builder, handler);
            sendForm.invoke(fgPlayer, customBuild.invoke(builder));
        } catch (Throwable ignored) {
        }
    }

    static boolean openPurchases(KantoPayCore core, String playerName, String uuid,
                                 String targetPlayer, List<String> pendingLines,
                                 List<String> renewableNames, List<String> historyLines,
                                 boolean canClaim, boolean isSelf,
                                 Runnable onClaim, Consumer<String> onRenew) {
        if (!isBedrockFormPlayer(core, uuid)) return false;
        Object fgPlayer = resolvePlayer(uuid);
        if (fgPlayer == null) return false;
        try {
            StringBuilder body = new StringBuilder();
            if (pendingLines != null && !pendingLines.isEmpty()) {
                body.append("§6Pending (").append(pendingLines.size()).append("):\n");
                for (String pl : pendingLines) {
                    body.append("§e- ").append(Chat.color(pl)).append("\n");
                }
                body.append("\n");
            }
            if (historyLines != null && !historyLines.isEmpty()) {
                body.append("§6Recent Purchases:\n");
                int max = Math.min(20, historyLines.size());
                for (int i = 0; i < max; i++) {
                    body.append("§7- ").append(Chat.color(historyLines.get(i))).append("\n");
                }
            } else if (pendingLines == null || pendingLines.isEmpty()) {
                body.append("§7No purchases found yet.");
            }

            Object builder = simpleBuilder.invoke(null);
            simpleTitle.invoke(builder, isSelf ? "Your Purchases" : "Purchases: " + Chat.sanitize(targetPlayer));
            simpleContent.invoke(builder, body.toString().trim());

            final List<Runnable> actions = new ArrayList<>();
            if (canClaim) {
                int pCnt = pendingLines == null ? 0 : pendingLines.size();
                simpleButton.invoke(builder, "§aClaim Pending Rewards"
                        + (pCnt > 0 ? "\n§e" + pCnt + " waiting" : ""));
                actions.add(() -> {
                    if (onClaim != null) core.platform.sync(onClaim);
                });
            }
            if (isSelf && renewableNames != null) {
                for (String rn : renewableNames) {
                    if (rn == null || rn.isEmpty()) continue;
                    final String renewTarget = rn;
                    simpleButton.invoke(builder, "§bRenew: §f" + Chat.sanitize(renewTarget));
                    actions.add(() -> {
                        if (onRenew != null) core.platform.sync(() -> onRenew.accept(renewTarget));
                    });
                }
            }
            simpleButton.invoke(builder, "§7Close");
            actions.add(() -> {});

            final Consumer<Object> handler = response -> {
                try {
                    int idx = (Integer) simpleClickedId.invoke(response);
                    if (idx >= 0 && idx < actions.size()) actions.get(idx).run();
                } catch (Throwable ignored) {
                }
            };
            simpleHandler.invoke(builder, handler);
            sendForm.invoke(fgPlayer, simpleBuild.invoke(builder));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean openTop(KantoPayCore core, String playerName, String uuid,
                           String body, Runnable onOpenStore) {
        if (!isBedrockFormPlayer(core, uuid)) return false;
        Object fgPlayer = resolvePlayer(uuid);
        if (fgPlayer == null) return false;
        try {
            Object builder = simpleBuilder.invoke(null);
            simpleTitle.invoke(builder, "Top Supporters");
            simpleContent.invoke(builder, body == null ? "§7No leaderboard data yet." : body);
            simpleButton.invoke(builder, "§aOpen Store");
            simpleButton.invoke(builder, "§7Close");
            final Consumer<Object> handler = response -> {
                try {
                    int idx = (Integer) simpleClickedId.invoke(response);
                    if (idx == 0 && onOpenStore != null) core.platform.sync(onOpenStore);
                } catch (Throwable ignored) {
                }
            };
            simpleHandler.invoke(builder, handler);
            sendForm.invoke(fgPlayer, simpleBuild.invoke(builder));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String validUrl(String raw) {
        if (raw == null) return null;
        String u = raw.trim();
        return u.startsWith("https://") ? u : null;
    }

    private static String asInput(Object response, int index) throws Exception {
        Object val = customAsInput.invoke(response, index);
        return val == null ? "" : String.valueOf(val);
    }
}
