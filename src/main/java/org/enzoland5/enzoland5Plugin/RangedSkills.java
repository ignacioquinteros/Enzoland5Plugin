package org.enzoland5.enzoland5Plugin;

import io.papermc.paper.event.entity.EntityLoadCrossbowEvent;
import io.papermc.paper.event.player.PlayerStopUsingItemEvent;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.ItemStack;

/** Habilidad basica de arco y ballesta: mantener click derecho, soltar, y cooldown. */
public class RangedSkills implements Listener {

    private static final int COOLDOWN_TICKS = 100;        // 5 segundos
    private static final float MIN_BOW_FORCE = 0.35f;     // un toque rapido no dispara ni gasta cooldown
    private static final int CROSSBOW_CHARGE_TICKS = 20;  // igual que en el cliente (RangedAim)

    private final Enzoland5Plugin plugin;

    public RangedSkills(Enzoland5Plugin plugin) {
        this.plugin = plugin;
    }

    public void register() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        Bukkit.getOnlinePlayers().forEach(this::ensureAmmoLater);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        ensureAmmoLater(event.getPlayer());
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent event) {
        ensureAmmoLater(event.getPlayer());
    }

    /** Sin una flecha en el inventario el arco no se puede tensar; con Infinidad nunca se gasta. */
    private void ensureAmmoLater(Player player) {
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!player.isOnline()) return;
            for (ItemStack item : player.getInventory().getContents()) {
                if (item != null && item.getType() == Material.BOW) {
                    item.addUnsafeEnchantment(Enchantment.INFINITY, 1);
                }
            }
            if (!player.getInventory().contains(Material.ARROW)) {
                player.getInventory().setItem(35, new ItemStack(Material.ARROW));
            }
        }, 20L);
    }

    @EventHandler(ignoreCancelled = true)
    public void onShootBow(EntityShootBowEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        if (event.getBow() == null || event.getBow().getType() != Material.BOW) return;
        if (event.getForce() < MIN_BOW_FORCE) {
            event.setCancelled(true);
            return;
        }
        if (event.getProjectile() instanceof AbstractArrow arrow) {
            arrow.setPickupStatus(AbstractArrow.PickupStatus.DISALLOWED);
        }
        player.setCooldown(Material.BOW, COOLDOWN_TICKS);
    }

    /** La ballesta vanilla "carga" y dispara con otro click: aca no queremos eso. */
    @EventHandler
    public void onLoadCrossbow(EntityLoadCrossbowEvent event) {
        if (event.getEntity() instanceof Player) event.setCancelled(true);
    }

    @EventHandler
    public void onStopUsing(PlayerStopUsingItemEvent event) {
        Player player = event.getPlayer();
        if (event.getItem().getType() != Material.CROSSBOW) return;
        if (event.getTicksHeldFor() < CROSSBOW_CHARGE_TICKS) return;
        Arrow arrow = player.launchProjectile(Arrow.class, player.getEyeLocation().getDirection().multiply(3.15));
        arrow.setPickupStatus(AbstractArrow.PickupStatus.DISALLOWED);
        player.getWorld().playSound(player.getLocation(), Sound.ITEM_CROSSBOW_SHOOT, 1f, 1f);
        player.setCooldown(Material.CROSSBOW, COOLDOWN_TICKS);
    }
}