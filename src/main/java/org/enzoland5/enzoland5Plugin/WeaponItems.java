package org.enzoland5.enzoland5Plugin;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.Consumable;
import io.papermc.paper.datacomponent.item.consumable.ItemUseAnimation;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.List;
import java.util.Locale;

/** Las armas de Enzoland: nombre, modelo y (arco y ballesta) poder mantener el click sin flechas. */
public final class WeaponItems {

    private static final List<String> NAMES = List.of("espada", "hacha", "lanza", "mazo", "arco", "ballesta", "escudo");

    private WeaponItems() {}

    public static ItemStack create(String name) {
        return switch (name) {
            case "espada" -> item(Material.IRON_SWORD, "Espada de Hierro de EnzoLand", "espada_enzoland", NamedTextColor.WHITE);
            case "hacha" -> item(Material.IRON_AXE, "Hacha de Hierro de EnzoLand", "hacha_enzoland", NamedTextColor.WHITE);
            // Lanza y mazo usan la espada de base para no heredar la mecanica vanilla de esas armas
            case "lanza" -> item(Material.IRON_SWORD, "Lanza de Hierro de EnzoLand", "lanza_enzoland", NamedTextColor.WHITE);
            case "mazo" -> item(Material.IRON_SWORD, "Mazo de Hierro de EnzoLand", "mazo_enzoland", NamedTextColor.WHITE);
            case "arco" -> holdable("Arco rúnico de Hierro", "arco_runico");
            case "ballesta" -> holdable("Ballesta rúnica de Hierro", "ballesta_runica");
            case "escudo" -> item(Material.SHIELD, "Escudo Mágico del Rey", "escudo_rey", NamedTextColor.GOLD);
            default -> throw new IllegalArgumentException(name);
        };
    }

    private static ItemStack item(Material material, String title, String model, NamedTextColor color) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.itemName(Component.text(title, color).decoration(TextDecoration.ITALIC, false));
        meta.setItemModel(new NamespacedKey("enzoland-5-mod", model));
        meta.setUnbreakable(true);
        item.setItemMeta(meta);
        return item;
    }

    /** Un item "consumible" que tarda una hora (no usa el palo: es la herramienta de Litematica): se mantiene cuanto se quiera y no necesita flechas. */
    private static ItemStack holdable(String title, String model) {
        ItemStack item = item(Material.PHANTOM_MEMBRANE, title, model, NamedTextColor.GREEN);
        ItemMeta meta = item.getItemMeta();
        meta.setMaxStackSize(1);
        item.setItemMeta(meta);
        item.setData(DataComponentTypes.CONSUMABLE, Consumable.consumable()
                .consumeSeconds(3600f)
                .animation(ItemUseAnimation.NONE)
                .sound(Key.key("minecraft:intentionally_empty"))
                .hasConsumeParticles(false)
                .build());
        return item;
    }

    /** /enzoarma <arma>: para probar las que no estan en el equipo fijo (solo operadores). */
    static void registerCommand(Enzoland5Plugin plugin) {
        Command command = new Command("enzoarma") {
            @Override
            public boolean execute(CommandSender sender, String label, String[] args) {
                if (!testPermission(sender) || !(sender instanceof Player player)) return true;
                if (args.length != 1 || !NAMES.contains(args[0].toLowerCase(Locale.ROOT))) {
                    player.sendMessage(Component.text("Uso: /enzoarma <" + String.join("|", NAMES) + ">", NamedTextColor.RED));
                    return true;
                }
                player.getInventory().addItem(create(args[0].toLowerCase(Locale.ROOT)));
                return true;
            }

            @Override
            public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
                if (args.length != 1) return List.of();
                return NAMES.stream().filter(n -> n.startsWith(args[0].toLowerCase(Locale.ROOT))).toList();
            }
        };
        command.setPermission("enzoland5.arma.admin");
        plugin.getServer().getCommandMap().register("enzoland5", command);
    }
}