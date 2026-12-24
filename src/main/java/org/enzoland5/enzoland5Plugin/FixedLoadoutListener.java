package org.enzoland5.enzoland5Plugin;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;

// Mantiene el loadout fijo del jugador: espada (slot 0), hacha (slot 1),
// arco (slot 2) y escudo (offhand, slot 40). Se los da automáticamente
// al conectarse y al respawnear, y bloquea cualquier intento de moverlos,
// soltarlos o intercambiarlos. El tag PDC (FIXED_SLOT_KEY) es lo que
// identifica a un ItemStack como parte del loadout fijo, sin importar
// qué material tenga en ese momento (esto permite que el cambio/mejora
// de arma, más adelante, solo tenga que cambiar el material del ItemStack
// sin tocar nada de esta lógica de bloqueo).
public class FixedLoadoutListener implements Listener {

    private static final int[] FIXED_SLOTS = {0, 1, 2, 40};

    private final JavaPlugin plugin;
    private final NamespacedKey fixedSlotKey;

    public FixedLoadoutListener(JavaPlugin plugin) {
        this.plugin = plugin;
        this.fixedSlotKey = new NamespacedKey(plugin, "fixed_loadout");
    }

    // --- Construcción de ítems ---

    /** Nombre y modelo propios; por debajo sigue siendo el item vanilla. */
    private ItemStack buildCustomItem(Material material, String tag, String name, String model, NamedTextColor color) {
        ItemStack item = buildFixedItem(material, tag);
        ItemMeta meta = item.getItemMeta();
        meta.itemName(Component.text(name, color).decoration(TextDecoration.ITALIC, false));
        meta.setItemModel(new NamespacedKey("enzoland-5-mod", model));
        meta.setEnchantmentGlintOverride(false); // el arco tiene Infinidad y no queremos el brillo
        item.setItemMeta(meta);
        return item;
    }

    private ItemStack buildFixedItem(Material material, String tag) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.getPersistentDataContainer().set(fixedSlotKey, PersistentDataType.STRING, tag);
        meta.setUnbreakable(true);
        item.setItemMeta(meta);
        return item;
    }

    private boolean isFixedItem(ItemStack item) {
        if (item == null || !item.hasItemMeta()) {
            return false;
        }
        return item.getItemMeta().getPersistentDataContainer().has(fixedSlotKey, PersistentDataType.STRING);
    }

    private boolean isFixedSlot(int slot) {
        for (int fixedSlot : FIXED_SLOTS) {
            if (fixedSlot == slot) {
                return true;
            }
        }
        return false;
    }

    // --- Entrega del loadout ---

    public void giveFixedLoadout(Player player) {
        // Placeholder de testeo (espada y hacha de hierro); más adelante
        // el material va a cambiar según el arma equipada/mejorada.
        player.getInventory().setItem(0, buildCustomItem(Material.IRON_SWORD, "sword",
                "Espada de Hierro de EnzoLand", "espada_enzoland", NamedTextColor.WHITE));
        player.getInventory().setItem(1, buildCustomItem(Material.IRON_AXE, "axe",
                "Hacha de Hierro de EnzoLand", "hacha_enzoland", NamedTextColor.WHITE));
        player.getInventory().setItem(2, buildCustomItem(Material.BOW, "bow",
                "Arco rúnico de Hierro", "arco_runico", NamedTextColor.GREEN));
        player.getInventory().setItemInOffHand(buildCustomItem(Material.SHIELD, "shield",
                "Escudo Mágico del Rey", "escudo_rey", NamedTextColor.GOLD));
    }

    private static final double CAMERA_DISTANCE_VALUE = 2.5; // vanilla default es 4.0

    private void applyCameraDistance(Player player) {
        AttributeInstance cameraDistance = player.getAttribute(Attribute.CAMERA_DISTANCE);
        if (cameraDistance != null) {
            cameraDistance.setBaseValue(CAMERA_DISTANCE_VALUE);
        }
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        giveFixedLoadout(event.getPlayer());
        applyCameraDistance(event.getPlayer());
    }

    @EventHandler
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            giveFixedLoadout(event.getPlayer());
            applyCameraDistance(event.getPlayer());
        });
    }

    // --- Que no se pierda al morir ---

    @EventHandler
    public void onPlayerDeath(PlayerDeathEvent event) {
        event.getDrops().removeIf(this::isFixedItem);
    }

    // --- Bloqueo de movimiento/intercambio ---

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (event.getClickedInventory() instanceof PlayerInventory
                && isFixedSlot(event.getSlot())) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onInventoryDrag(InventoryDragEvent event) {
        for (int rawSlot : event.getRawSlots()) {
            if (event.getView().getInventory(rawSlot) instanceof PlayerInventory) {
                int slot = event.getView().convertSlot(rawSlot);
                if (isFixedSlot(slot)) {
                    event.setCancelled(true);
                    return;
                }
            }
        }
    }

    @EventHandler
    public void onPlayerDropItem(PlayerDropItemEvent event) {
        if (isFixedItem(event.getItemDrop().getItemStack())) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onSwapHandItems(PlayerSwapHandItemsEvent event) {
        // El escudo del offhand nunca se intercambia con la mano principal.
        event.setCancelled(true);
    }
}