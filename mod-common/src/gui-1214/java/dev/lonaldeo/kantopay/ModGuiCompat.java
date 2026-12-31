package dev.lonaldeo.kantopay;

import com.mojang.authlib.properties.PropertyMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundMapItemDataPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Unit;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomModelData;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.component.ResolvableProfile;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;

import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * Version adapter for Minecraft 1.21.4 (CustomModelData switched to float/flag/string/color lists).
 */
final class ModGuiCompat {

    @FunctionalInterface
    interface SlotClickHandler {
        void onClick(int slot, boolean rightClick);
    }

    private ModGuiCompat() {
    }

    static void styleItem(ItemStack stack, Component customName, boolean hideTooltip,
                          List<Component> lore, Integer customModelData,
                          boolean glint, boolean hideAttributes, String headOwner) {
        if (customName != null) {
            stack.set(DataComponents.CUSTOM_NAME, customName);
        }
        if (hideTooltip) {
            stack.set(DataComponents.HIDE_TOOLTIP, Unit.INSTANCE);
        }
        if (lore != null && !lore.isEmpty()) {
            stack.set(DataComponents.LORE, new ItemLore(lore));
        }
        if (customModelData != null) {
            stack.set(DataComponents.CUSTOM_MODEL_DATA, new CustomModelData(
                    Collections.singletonList(customModelData.floatValue()),
                    Collections.emptyList(), Collections.emptyList(), Collections.emptyList()));
        }
        if (glint) {
            stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, Boolean.TRUE);
        }
        if (hideAttributes) {
            stack.set(DataComponents.HIDE_ADDITIONAL_TOOLTIP, Unit.INSTANCE);
            stack.set(DataComponents.ATTRIBUTE_MODIFIERS, ItemAttributeModifiers.EMPTY.withTooltip(false));
        }
        if (headOwner != null && headOwner.matches("[A-Za-z0-9_]{1,16}")) {
            stack.set(DataComponents.PROFILE, new ResolvableProfile(Optional.of(headOwner), Optional.empty(), new PropertyMap()));
        }
    }

    static MutableComponent linkComponent(MutableComponent label, String url, Component hover) {
        return label.withStyle(s -> {
            s = s.withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url));
            if (hover != null) s = s.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, hover));
            return s;
        });
    }

    static MutableComponent commandComponent(MutableComponent label, String command, Component hover) {
        return label.withStyle(s -> {
            s = s.withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command));
            if (hover != null) s = s.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, hover));
            return s;
        });
    }

    static void openLockedChest(ServerPlayer player, int rows, Component title,
                                SimpleContainer container, SlotClickHandler onClick) {
        final int r = Math.max(1, Math.min(6, rows));
        final MenuType<ChestMenu> type = menuType(r);
        player.openMenu(new SimpleMenuProvider((syncId, inv, p) -> new ChestMenu(type, syncId, inv, container, r) {
            @Override
            public ItemStack quickMoveStack(Player who, int index) {
                return ItemStack.EMPTY;
            }

            @Override
            public void clicked(int slotId, int button, ClickType clickType, Player who) {
                setCarried(ItemStack.EMPTY);
                sendAllDataToRemote();
                if (clickType == ClickType.PICKUP && (button == 0 || button == 1)
                        && slotId >= 0 && slotId < r * 9) {
                    onClick.onClick(slotId, button == 1);
                }
            }
        }, title));
    }

    static int currentHotbarSlot(ServerPlayer player) {
        return player.getInventory().selected;
    }

    static int sendVirtualQrMap(ServerPlayer player, int mapId, byte[] pixels, Component mapName) {
        MapId id = new MapId(mapId);
        ItemStack map = new ItemStack(Items.FILLED_MAP);
        map.set(DataComponents.MAP_ID, id);
        if (mapName != null) map.set(DataComponents.CUSTOM_NAME, mapName);

        player.connection.send(new ClientboundMapItemDataPacket(
                id, (byte) 0, true, Optional.empty(),
                Optional.of(new MapItemSavedData.MapPatch(0, 0, QrMap.SIZE, QrMap.SIZE, pixels))));

        int sel = currentHotbarSlot(player);
        player.connection.send(new ClientboundContainerSetSlotPacket(
                0, player.inventoryMenu.incrementStateId(), 36 + sel, map));
        return sel;
    }

    static void restoreHotbarSlot(ServerPlayer player, int slot) {
        if (slot >= 0 && slot < 9) {
            player.connection.send(new ClientboundContainerSetSlotPacket(
                    0, player.inventoryMenu.incrementStateId(), 36 + slot, player.getInventory().getItem(slot)));
        }
        player.inventoryMenu.sendAllDataToRemote();
    }

    private static MenuType<ChestMenu> menuType(int rows) {
        switch (rows) {
            case 1: return MenuType.GENERIC_9x1;
            case 2: return MenuType.GENERIC_9x2;
            case 3: return MenuType.GENERIC_9x3;
            case 4: return MenuType.GENERIC_9x4;
            case 5: return MenuType.GENERIC_9x5;
            default: return MenuType.GENERIC_9x6;
        }
    }
}
