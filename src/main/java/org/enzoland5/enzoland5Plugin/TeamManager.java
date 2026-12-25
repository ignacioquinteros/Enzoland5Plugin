package org.enzoland5.enzoland5Plugin;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.IOException;
import java.util.*;

/** Equipos sin nada visual: solo quien esta en cada uno. Se guardan en teams.yml. */
public class TeamManager {

    public static final int TEAMS = 4;

    private final Enzoland5Plugin plugin;
    private final File file;
    private final Map<UUID, Integer> members = new LinkedHashMap<>();

    public TeamManager(Enzoland5Plugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "teams.yml");
    }

    /** 0 si no tiene equipo. */
    public int teamOf(UUID player) {
        return members.getOrDefault(player, 0);
    }

    private static int maxSize(int team) {
        return team == 1 ? 1 : 3;
    }

    public void register() {
        if (file.exists()) {
            YamlConfiguration data = YamlConfiguration.loadConfiguration(file);
            for (String key : data.getKeys(false)) members.put(UUID.fromString(key), data.getInt(key));
        }
        plugin.getServer().getCommandMap().register("enzoland5", new TeamCommand());
    }

    private void save() {
        YamlConfiguration data = new YamlConfiguration();
        members.forEach((id, team) -> data.set(id.toString(), team));
        try {
            data.save(file);
        } catch (IOException e) {
            plugin.getLogger().warning("No se pudo guardar teams.yml: " + e.getMessage());
        }
    }

    private class TeamCommand extends Command {
        TeamCommand() {
            super("equipo");
            setUsage("/equipo agregar <1-4> <jugador> | quitar <jugador> | lista");
            setPermission("enzoland5.equipo.admin"); // solo operadores
        }

        @Override
        public boolean execute(CommandSender sender, String label, String[] args) {
            if (!testPermission(sender)) return true;
            String sub = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);

            if (sub.equals("agregar") && args.length == 3) {
                int team = args[1].matches("[1-4]") ? Integer.parseInt(args[1]) : 0;
                OfflinePlayer player = find(args[2]);
                if (team == 0) return say(sender, "El equipo va del 1 al " + TEAMS + ".", NamedTextColor.RED);
                if (player == null) return say(sender, "Ese jugador nunca entro al servidor.", NamedTextColor.RED);
                long size = members.entrySet().stream()
                        .filter(e -> e.getValue() == team && !e.getKey().equals(player.getUniqueId())).count();
                if (size >= maxSize(team)) return say(sender, "El equipo " + team + " esta completo.", NamedTextColor.RED);
                members.put(player.getUniqueId(), team);
                save();
                return say(sender, args[2] + " ahora esta en el equipo " + team + ".", NamedTextColor.GREEN);
            }
            if (sub.equals("quitar") && args.length == 2) {
                OfflinePlayer player = find(args[1]);
                if (player == null || members.remove(player.getUniqueId()) == null) {
                    return say(sender, "Ese jugador no esta en ningun equipo.", NamedTextColor.RED);
                }
                save();
                return say(sender, args[1] + " salio de su equipo.", NamedTextColor.GREEN);
            }
            if (sub.equals("lista")) {
                for (int team = 1; team <= TEAMS; team++) {
                    int t = team;
                    String names = String.join(", ", members.entrySet().stream().filter(e -> e.getValue() == t)
                            .map(e -> String.valueOf(Bukkit.getOfflinePlayer(e.getKey()).getName())).toList());
                    say(sender, "Equipo " + t + ": " + (names.isEmpty() ? "-" : names), NamedTextColor.YELLOW);
                }
                return true;
            }
            return say(sender, "Uso: " + getUsage(), NamedTextColor.RED);
        }

        private OfflinePlayer find(String name) {
            Player online = Bukkit.getPlayerExact(name);
            return online != null ? online : Bukkit.getOfflinePlayerIfCached(name);
        }

        private boolean say(CommandSender sender, String text, NamedTextColor color) {
            sender.sendMessage(Component.text(text, color));
            return true;
        }

        @Override
        public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
            if (args.length == 1) return List.of("agregar", "quitar", "lista");
            if (args.length == 2 && args[0].equalsIgnoreCase("agregar")) return List.of("1", "2", "3", "4");
            return Bukkit.getOnlinePlayers().stream().map(Player::getName)
                    .filter(n -> n.toLowerCase(Locale.ROOT).startsWith(args[args.length - 1].toLowerCase(Locale.ROOT)))
                    .toList();
        }
    }
}