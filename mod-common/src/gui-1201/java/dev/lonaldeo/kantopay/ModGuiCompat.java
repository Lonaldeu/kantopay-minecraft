package dev.lonaldeo.kantopay;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundMapItemDataPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;

import java.util.Collections;
import java.util.List;

/**
 * Version adapter for Minecraft 1.20.1 - 1.20.4 (NBT-based ItemStack tags and int-id maps).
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
            stack.setHoverName(customName);
        }
        if (lore != null && !lore.isEmpty()) {
            ListTag loreTag = new ListTag();
            for (Component c : lore) {
                loreTag.add(StringTag.valueOf(Component.Serializer.toJson(c)));
            }
            stack.getOrCreateTagElement("display").put("Lore", loreTag);
        }
        if (customModelData != null) {
            stack.getOrCreateTag().putInt("CustomModelData", customModelData);
        }
        int hideFlags = 0;
        if (hideAttributes) hideFlags |= 2 | 32;
        if (glint) {
            ListTag ench = new ListTag();
            CompoundTag e = new CompoundTag();
            e.putString("id", "minecraft:unbreaking");
            e.putShort("lvl", (short) 1);
            ench.add(e);
            stack.getOrCreateTag().put("Enchantments", ench);
            hideFlags |= 1;
        }
        if (hideFlags != 0) {
            stack.getOrCreateTag().putInt("HideFlags", hideFlags);
        }
        if (headOwner != null && headOwner.matches("[A-Za-z0-9_]{1,16}")) {
            stack.getOrCreateTag().putString("SkullOwner", headOwner);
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
        ItemStack map = new ItemStack(Items.FILLED_MAP);
        map.getOrCreateTag().putInt("map", mapId);
        if (mapName != null) map.setHoverName(mapName);

        player.connection.send(new ClientboundMapItemDataPacket(
                mapId, (byte) 0, true, Collections.emptyList(),
                new MapItemSavedData.MapPatch(0, 0, QrMap.SIZE, QrMap.SIZE, pixels)));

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
