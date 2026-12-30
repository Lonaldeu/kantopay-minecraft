package dev.lonaldeo.kantopay;

import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;

/**
 * Isolated holder for {@link EquipmentSlot#HAND} + {@link Player#sendEquipmentChange} (Spigot 1.18+).
 * Kept separate so CraftBukkit 1.8-1.17 servers never fail class verification when loading
 * {@link QrMapSpigot} or {@link KantoPayPlugin}.
 */
final class SpigotFakeHand {

    private SpigotFakeHand() {
    }

    static boolean send(Player player, ItemStack item) {
        player.sendEquipmentChange(player, EquipmentSlot.HAND, item);
        return true;
    }
}
