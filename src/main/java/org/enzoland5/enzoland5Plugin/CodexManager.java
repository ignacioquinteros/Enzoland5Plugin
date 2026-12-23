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
import java.util.*;

/**
 * Desbloqueos del codice por jugador, separados por categoria.
 * GANCHO PARA EL FUTURO: llamar a unlock(player, categoria, id) desde misiones o encuentros.
 */
public class CodexManager implements Listener, PluginMessageListener {

    // Solo las categorias ya implementadas tienen ids validos por ahora.
    public static final Map<String, List<String>> IDS_BY_CATEGORY = Map.of(
            "ZONAS", List.of("bosque_susurrante", "ciudad_principal", "pantano_gris"),
            "CONOCIMIENTO", List.of("runa_antigua", "carta_perdida"),
            "ALIADOS", List.of("herrero_dorn", "guia_elin"),
            "ADVERSARIOS", List.of("capitan_negro", "bruja_cenizas")
    );

    private static final String CHANNEL_OUT = "enzoland5:codex_unlock";
    private static final String CHANNEL_SEEN = "enzoland5:codex_seen";
    private static final String PERMISSION = "enzoland5.codex.admin";

    private final Enzoland5Plugin plugin;
    private final File file;
    // clave interna: "CATEGORIA:id"
    private final Map<UUID, Set<String>> unlocked = new HashMap<>();
    private final Map<UUID, Set<String>> unseen = new HashMap<>();

    public CodexManager(Enzoland5Plugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "codex.yml");
        load();
    }

    public void register() {
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL_OUT);
        plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin, CHANNEL_SEEN, this);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.getServer().getCommandMap().register("enzoland5", new CodexCommand());
    }

    private static String key(String category, String id) { return category + ":" + id; }

    public boolean unlock(Player player, String category, String id) {
        List<String> valid = IDS_BY_CATEGORY.get(category);
        if (valid == null || !valid.contains(id)) return false;
        Set<String> set = unlocked.computeIfAbsent(player.getUniqueId(), k -> new LinkedHashSet<>());
        if (!set.add(key(category, id))) return false;
        unseen.computeIfAbsent(player.getUniqueId(), k -> new LinkedHashSet<>()).add(key(category, id));
        save();
        sendCategory(player, category, "add", List.of(id), List.of());
        return true;
    }

    public boolean lock(Player player, String category, String id) {
        Set<String> set = unlocked.get(player.getUniqueId());
        if (set == null || !set.remove(key(category, id))) return false;
        Set<String> pending = unseen.get(player.getUniqueId());
        if (pending != null) pending.remove(key(category, id));
        save();
        sendCategorySync(player, category);
        return true;
    }

    private void sendCategorySync(Player player, String category) {
        List<String> u = idsOf(unlocked.get(player.getUniqueId()), category);
        List<String> n = idsOf(unseen.get(player.getUniqueId()), category);
        sendCategory(player, category, "sync", u, n);
    }

    private List<String> idsOf(Set<String> keys, String category) {
        if (keys == null) return List.of();
        List<String> out = new ArrayList<>();
        String prefix = category + ":";
        for (String k : keys) if (k.startsWith(prefix)) out.add(k.substring(prefix.length()));
        return out;
    }

    public void sendAllSync(Player player) {
        for (String category : IDS_BY_CATEGORY.keySet()) sendCategorySync(player, category);
    }

    private void sendCategory(Player player, String category, String mode, List<String> ids, List<String> newIds) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeString(out, category);
        writeString(out, mode);
        writeString(out, String.join(",", ids));
        writeString(out, String.join(",", newIds));
        player.sendPluginMessage(plugin, CHANNEL_OUT, out.toByteArray());
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!channel.equals(CHANNEL_SEEN)) return;
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(message));
            String category = readString(in);
            String id = readString(in);
            Set<String> pending = unseen.get(player.getUniqueId());
            if (pending != null && pending.remove(key(category, id))) save();
        } catch (IOException e) {
            plugin.getLogger().warning("Mensaje codex_seen invalido: " + e.getMessage());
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
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (player.isOnline()) sendAllSync(player);
        }, 20L);
    }

    private void load() {
        if (!file.exists()) return;
        YamlConfiguration data = YamlConfiguration.loadConfiguration(file);
        for (String key : data.getKeys(false)) {
            UUID uuid;
            try { uuid = UUID.fromString(key); } catch (IllegalArgumentException ignored) { continue; }
            unlocked.put(uuid, new LinkedHashSet<>(data.getStringList(key + ".unlocked")));
            unseen.put(uuid, new LinkedHashSet<>(data.getStringList(key + ".unseen")));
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
            plugin.getLogger().warning("No se pudo guardar codex.yml: " + e.getMessage());
        }
    }

    private class CodexCommand extends Command {

        CodexCommand() {
            super("codex");
            setDescription("Gestiona los desbloqueos del codice");
            setUsage("/codex <add|remove> <jugador> <categoria> <id>");
            setPermission(PERMISSION);
        }

        @Override
        public boolean execute(CommandSender sender, String label, String[] args) {
            if (!testPermission(sender)) return true;
            if (args.length != 4 || !(args[0].equalsIgnoreCase("add") || args[0].equalsIgnoreCase("remove"))) {
                sender.sendMessage(Component.text("Uso: /codex <add|remove> <jugador> <categoria> <id>", NamedTextColor.RED));
                return true;
            }
            Player target = Bukkit.getPlayerExact(args[1]);
            if (target == null) {
                sender.sendMessage(Component.text("Jugador no conectado: " + args[1], NamedTextColor.RED));
                return true;
            }
            String category = args[2].toUpperCase();
            List<String> valid = IDS_BY_CATEGORY.get(category);
            if (valid == null) {
                sender.sendMessage(Component.text("Categoria invalida o sin implementar: " + args[2]
                        + " (validas: " + String.join(", ", IDS_BY_CATEGORY.keySet()) + ")", NamedTextColor.RED));
                return true;
            }
            String id = args[3].toLowerCase();
            if (!valid.contains(id)) {
                sender.sendMessage(Component.text("Id desconocido en " + category + ": " + id
                        + " (validos: " + String.join(", ", valid) + ")", NamedTextColor.RED));
                return true;
            }

            boolean add = args[0].equalsIgnoreCase("add");
            boolean changed = add ? unlock(target, category, id) : lock(target, category, id);
            if (changed) {
                sender.sendMessage(Component.text((add ? "Desbloqueado " : "Bloqueado ") + category + ":" + id
                        + " para " + target.getName(), NamedTextColor.GREEN));
            } else {
                sender.sendMessage(Component.text(target.getName() + (add ? " ya tenia " : " no tenia ")
                        + category + ":" + id, NamedTextColor.YELLOW));
            }
            return true;
        }

        @Override
        public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
            if (!sender.hasPermission(PERMISSION)) return List.of();
            String last = args[args.length - 1].toLowerCase();
            List<String> options = new ArrayList<>();
            if (args.length == 1) options.addAll(List.of("add", "remove"));
            else if (args.length == 2) for (Player p : Bukkit.getOnlinePlayers()) options.add(p.getName());
            else if (args.length == 3) options.addAll(IDS_BY_CATEGORY.keySet());
            else if (args.length == 4) {
                List<String> valid = IDS_BY_CATEGORY.get(args[2].toUpperCase());
                if (valid != null) options.addAll(valid);
            }
            options.removeIf(o -> !o.toLowerCase().startsWith(last));
            return options;
        }
    }
}