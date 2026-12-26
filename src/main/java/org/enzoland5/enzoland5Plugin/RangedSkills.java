package org.enzoland5.enzoland5Plugin;

import io.papermc.paper.event.player.PlayerStopUsingItemEvent;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.util.Vector;

/** Habilidad basica de arco y ballesta: mantener click derecho, soltar, y cooldown. */
public class RangedSkills implements Listener {

    private static final int COOLDOWN_TICKS = 100;        // 5 segundos
    private static final int BOW_CHARGE_TICKS = 7;        // mismos valores que RangedAim en el mod
    private static final int CROSSBOW_CHARGE_TICKS = 20;
    private static final int ARROW_LIFETIME_TICKS = 60;   // sin gravedad volaria para siempre

    private final Enzoland5Plugin plugin;

    public RangedSkills(Enzoland5Plugin plugin) {
        this.plugin = plugin;
    }

    public void register() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        WeaponItems.registerCommand(plugin);
    }

    @EventHandler
    public void onStopUsing(PlayerStopUsingItemEvent event) {
        ItemStack item = event.getItem();
        ItemMeta meta = item.getItemMeta();
        if (meta == null || !meta.hasItemModel()) return;
        NamespacedKey model = meta.getItemModel();
        boolean crossbow = model.getKey().equals("ballesta_runica");
        if (!crossbow && !model.getKey().equals("arco_runico")) return;
        if (event.getTicksHeldFor() < (crossbow ? CROSSBOW_CHARGE_TICKS : BOW_CHARGE_TICKS)) return;

        Player player = event.getPlayer();
        @SuppressWarnings("deprecation")
        boolean grounded = player.isOnGround();
        if (player.isSwimming() || (player.isInWater() && !grounded)) return; // nadando no se dispara
        Vector velocity = player.getEyeLocation().getDirection().multiply(crossbow ? 3.5 : 3.0);
        Arrow arrow = player.launchProjectile(Arrow.class, velocity);
        arrow.setVelocity(velocity); // sin dispersion
        arrow.setGravity(false);     // vuela recta, hacia donde marca la mira
        arrow.setPickupStatus(AbstractArrow.PickupStatus.DISALLOWED);
        Bukkit.getScheduler().runTaskLater(plugin, arrow::remove, ARROW_LIFETIME_TICKS);

        player.getWorld().playSound(player.getLocation(),
                crossbow ? Sound.ITEM_CROSSBOW_SHOOT : Sound.ENTITY_ARROW_SHOOT, 1f, 1f);
        player.setCooldown(item, COOLDOWN_TICKS);
    }
}