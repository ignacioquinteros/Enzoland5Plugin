package org.enzoland5.enzoland5Plugin;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Desbloqueos del bestiario por jugador.
 *
 * GANCHO PARA EL FUTURO: las misiones y los encuentros con mobs solo tienen que llamar a
 * {@link #unlock(Player, String)}. El comando /bestiary usa exactamente esa misma funcion.
 */
public class BestiaryManager implements Listener, PluginMessageListener {

    /** Tienen que coincidir con los ids de BestiaryData.java del mod. */
    public static final List<String> MOB_IDS = List.of(
            "zombie", "skeleton", "creeper", "spider", "slime",
            "witch", "enderman", "drowned", "phantom", "pillager"
    );

    private static final String CHANNEL_OUT = "enzoland5:bestiary_unlock";
    private static final String CHANNEL_SEEN = "enzoland5:bestiary_seen";
    private static final String PERMISSION = "enzoland5.bestiary.admin";

    private final Enzoland5Plugin plugin;
    private final File file;
    private final Map<UUID, Set<String>> unlocked = new HashMap<>();
    private final Map<UUID, Set<String>> unseen = new HashMap<>(); // desbloqueadas pero aun no vistas

    public BestiaryManager(Enzoland5Plugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "bestiary.yml");
        load();
    }

    public void register() {
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL_OUT);
        plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin, CHANNEL_SEEN, this);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.getServer().getCommandMap().register("enzoland5", new BestiaryCommand());
    }

    // ------------------------------------------------------------ API publica
    public boolean isUnlocked(Player player, String mobId) {
        return unlocked.getOrDefault(player.getUniqueId(), Set.of()).contains(mobId);
    }

    /** @return true si era nuevo y se desbloqueo; false si el id es invalido o ya lo tenia. */
    public boolean unlock(Player player, String mobId) {
        if (!MOB_IDS.contains(mobId)) return false;
        Set<String> set = unlocked.computeIfAbsent(player.getUniqueId(), k -> new LinkedHashSet<>());
        if (!set.add(mobId)) return false;
        unseen.computeIfAbsent(player.getUniqueId(), k -> new LinkedHashSet<>()).add(mobId);
        save();
        send(player, "add", mobId, "");
        return true;
    }

    /** Vuelve a bloquear una entrada (util para probar). */
    public boolean lock(Player player, String mobId) {
        Set<String> set = unlocked.get(player.getUniqueId());
        if (set == null || !set.remove(mobId)) return false;
        Set<String> pending = unseen.get(player.getUniqueId());
        if (pending != null) pending.remove(mobId);
        save();
        sendSync(player);
        return true;
    }

    public void sendSync(Player player) {
        Set<String> all = unlocked.getOrDefault(player.getUniqueId(), Set.of());
        Set<String> pending = unseen.getOrDefault(player.getUniqueId(), Set.of());
        send(player, "sync", String.join(",", all), String.join(",", pending));
    }

    // ------------------------------------------------------------ red
    // Saliente: tres strings seguidos: modo ("add" o "sync"), ids, ids sin ver.
    private void send(Player player, String mode, String ids, String newIds) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeString(out, mode);
        writeString(out, ids);
        writeString(out, newIds);
        player.sendPluginMessage(plugin, CHANNEL_OUT, out.toByteArray());
    }

    // Entrante: el cliente avisa que vio una entrada.
    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!channel.equals(CHANNEL_SEEN)) return;
        try {
            String id = readString(new DataInputStream(new ByteArrayInputStream(message)));
            Set<String> pending = unseen.get(player.getUniqueId());
            if (pending != null && pending.remove(id)) {
                save();
            }
        } catch (IOException e) {
            plugin.getLogger().warning("Mensaje bestiary_seen invalido: " + e.getMessage());
        }
    }

    private String readString(DataInputStream in) throws IOException {
        int length = 0, position = 0;
        byte b;
        do {
            b = in.readByte();
            length |= (b & 0x7F) << position;
            position += 7;
        } while ((b & 0x80) != 0);
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private void writeString(ByteArrayOutputStream out, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        int value = bytes.length;
        while (true) {
            if ((value & ~0x7F) == 0) { out.write(value); break; }
            out.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write(bytes, 0, bytes.length);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        // Un pequeño delay para que el cliente ya tenga registrado el canal.
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (player.isOnline()) sendSync(player);
        }, 20L);
    }

    // ------------------------------------------------------------ persistencia
    // Formato: <uuid>: { unlocked: [...], unseen: [...] }
    // (tambien lee el formato viejo: <uuid>: [...] = solo desbloqueadas)
    private void load() {
        if (!file.exists()) return;
        YamlConfiguration data = YamlConfiguration.loadConfiguration(file);
        for (String key : data.getKeys(false)) {
            UUID uuid;
            try {
                uuid = UUID.fromString(key);
            } catch (IllegalArgumentException ignored) {
                continue;
            }
            if (data.isList(key)) { // formato viejo
                unlocked.put(uuid, new LinkedHashSet<>(data.getStringList(key)));
            } else {
                unlocked.put(uuid, new LinkedHashSet<>(data.getStringList(key + ".unlocked")));
                unseen.put(uuid, new LinkedHashSet<>(data.getStringList(key + ".unseen")));
            }
        }
    }

    private void save() {
        YamlConfiguration data = new YamlConfiguration();
        for (Map.Entry<UUID, Set<String>> e : unlocked.entrySet()) {
            String key = e.getKey().toString();
            data.set(key + ".unlocked", new ArrayList<>(e.getValue()));
            data.set(key + ".unseen", new ArrayList<>(unseen.getOrDefault(e.getKey(), Set.of())));
        }
        try {
            plugin.getDataFolder().mkdirs();
            data.save(file);
        } catch (IOException e) {
            plugin.getLogger().warning("No se pudo guardar bestiary.yml: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------ comando
    private class BestiaryCommand extends Command {

        BestiaryCommand() {
            super("bestiary");
            setDescription("Gestiona los desbloqueos del bestiario");
            setUsage("/bestiary <add|remove> <jugador> <mob>");
            setPermission(PERMISSION); // por defecto: solo operadores
        }

        @Override
        public boolean execute(CommandSender sender, String label, String[] args) {
            if (!testPermission(sender)) return true;

            if (args.length != 3 || !(args[0].equalsIgnoreCase("add") || args[0].equalsIgnoreCase("remove"))) {
                sender.sendMessage(Component.text("Uso: /bestiary <add|remove> <jugador> <mob>", NamedTextColor.RED));
                return true;
            }

            Player target = Bukkit.getPlayerExact(args[1]);
            if (target == null) {
                sender.sendMessage(Component.text("Jugador no conectado: " + args[1], NamedTextColor.RED));
                return true;
            }

            String mobId = args[2].toLowerCase();
            if (!MOB_IDS.contains(mobId)) {
                sender.sendMessage(Component.text("Mob desconocido: " + mobId
                        + " (validos: " + String.join(", ", MOB_IDS) + ")", NamedTextColor.RED));
                return true;
            }

            boolean add = args[0].equalsIgnoreCase("add");
            boolean changed = add ? unlock(target, mobId) : lock(target, mobId);
            if (changed) {
                sender.sendMessage(Component.text((add ? "Desbloqueado " : "Bloqueado ") + mobId
                        + " para " + target.getName(), NamedTextColor.GREEN));
            } else {
                sender.sendMessage(Component.text(add
                        ? target.getName() + " ya tenia " + mobId
                        : target.getName() + " no tenia " + mobId, NamedTextColor.YELLOW));
            }
            return true;
        }

        @Override
        public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
            if (!sender.hasPermission(PERMISSION)) return List.of();
            String last = args[args.length - 1].toLowerCase();
            List<String> options = new ArrayList<>();
            if (args.length == 1) {
                options.addAll(List.of("add", "remove"));
            } else if (args.length == 2) {
                for (Player p : Bukkit.getOnlinePlayers()) options.add(p.getName());
            } else if (args.length == 3) {
                options.addAll(MOB_IDS);
            }
            options.removeIf(o -> !o.toLowerCase().startsWith(last));
            return options;
        }
    }
}