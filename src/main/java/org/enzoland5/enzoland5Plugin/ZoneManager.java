package org.enzoland5.enzoland5Plugin;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitRunnable;

import java.io.File;
import java.io.IOException;
import java.util.*;

/**
 * Zonas del mapa (las mismas ids que CodexCategory.ZONAS del codice).
 * Descubrir una zona = entrar caminando a su area por primera vez.
 */
public class ZoneManager implements org.bukkit.event.Listener {

    private record Zone(String id, String world, double minX, double minZ, double maxX, double maxZ) {
        boolean contains(String w, double x, double z) {
            return world.equals(w) && x >= minX && x <= maxX && z >= minZ && z <= maxZ;
        }
    }

    private static final String CHANNEL = "enzoland5:zone_discovered";
    private static final String PERMISSION = "enzoland5.zone.admin";
    private static final String CHANNEL_TERRAIN = "enzoland5:zone_terrain";
    private static final String CHANNEL_ENTER = "enzoland5:zone_entered";
    private static final String CHANNEL_LIST = "enzoland5:zone_list";
    private static final int EXIT_DEBOUNCE_TICKS = 3; // segundos afuera antes de contar como "salida" real

    private static final long STARTUP_RENDER_DELAY_TICKS = 40L;   // espera inicial antes del primer render
    private static final long STARTUP_RETRY_TICKS = 100L;         // cada cuanto reintentar zonas cuyo mundo todavia no cargo
    private static final int STARTUP_MAX_RETRIES = 12;            // ~1 minuto en total
    private static final long JOIN_TERRAIN_DELAY_TICKS = 40L;     // el cliente tiene que estar listo para recibir mensajes
    private static final int MAX_PLUGIN_MESSAGE_BYTES = 32766;    // limite de Bukkit para sendPluginMessage

    private final Enzoland5Plugin plugin;
    private final File file;
    private final Map<String, Zone> zones = new LinkedHashMap<>();

    // Esquinas marcadas temporalmente por cada jugador con /zone pos1 y /zone pos2, antes de guardar.
    private final Map<UUID, double[]> pos1 = new HashMap<>();
    private final Map<UUID, double[]> pos2 = new HashMap<>();
    private final Map<UUID, String> pendingWorld = new HashMap<>();

    private final Map<UUID, Set<String>> insideZones = new HashMap<>();
    private final Map<UUID, Map<String, Integer>> outsideStreak = new HashMap<>();

    private final Map<String, byte[]> terrainCache = new HashMap<>();
    private volatile boolean startupRenderDone = false;
    private final Map<String, int[]> terrainSize = new HashMap<>();

    public ZoneManager(Enzoland5Plugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "zones.yml");
        load();
    }

    public void register() {
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL);
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL_ENTER);
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL_LIST);
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL_TERRAIN);
        plugin.getServer().getCommandMap().register("enzoland5", new ZoneCommand());
        plugin.getServer().getPluginManager().registerEvents(this, plugin);

        new BukkitRunnable() {
            @Override public void run() { tick(); }
        }.runTaskTimer(plugin, 20L, 20L); // una vez por segundo, no hace falta mas seguido

        Bukkit.getScheduler().runTaskLater(plugin, () -> renderPendingZones(0), STARTUP_RENDER_DELAY_TICKS);
    }

    /**
     * Renderiza las zonas que todavia no tienen terreno. Si el mundo de alguna zona aun no esta cargado
     * (por ejemplo, mundos extra de Multiverse), reintenta cada 5 segundos en vez de saltearla en silencio.
     */
    private void renderPendingZones(int attempt) {
        List<Zone> waitingForWorld = new ArrayList<>();
        for (Zone z : zones.values()) {
            if (terrainCache.containsKey(z.id())) continue;
            if (Bukkit.getWorld(z.world()) == null) {
                waitingForWorld.add(z);
                continue;
            }
            renderZoneInternal(z);
        }

        if (!waitingForWorld.isEmpty() && attempt < STARTUP_MAX_RETRIES) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> renderPendingZones(attempt + 1), STARTUP_RETRY_TICKS);
            return;
        }

        for (Zone z : waitingForWorld) {
            plugin.getLogger().warning("No se pudo renderizar la zona '" + z.id() + "': el mundo '" + z.world()
                    + "' no esta cargado. Usa /zone render " + z.id() + " cuando lo este.");
        }
        startupRenderDone = true;
    }

    private void tick() {
        CodexManager codex = plugin.getCodex();
        if (codex == null) return;

        for (Player player : Bukkit.getOnlinePlayers()) {
            UUID uuid = player.getUniqueId();
            String world = player.getWorld().getName();
            double x = player.getLocation().getX();
            double z = player.getLocation().getZ();

            Set<String> physicallyInside = new HashSet<>();
            for (Zone zone : zones.values()) {
                if (zone.contains(world, x, z)) physicallyInside.add(zone.id());
            }

            Set<String> confirmedInside = insideZones.computeIfAbsent(uuid, k -> new HashSet<>());
            Map<String, Integer> streak = outsideStreak.computeIfAbsent(uuid, k -> new HashMap<>());

            for (String id : physicallyInside) {
                streak.remove(id); // seguis adentro, se reinicia cualquier conteo de salida
                if (confirmedInside.add(id)) {
                    boolean discoveredNow = codex.unlock(player, "ZONAS", id);
                    if (discoveredNow) sendDiscovered(player, id);
                    else sendEntered(player, id);
                }
            }

            confirmedInside.removeIf(id -> {
                if (physicallyInside.contains(id)) return false;
                int count = streak.getOrDefault(id, 0) + 1;
                if (count >= EXIT_DEBOUNCE_TICKS) {
                    streak.remove(id);
                    return true; // recien ahora se confirma que salio de verdad
                }
                streak.put(id, count);
                return false;
            });
        }
    }

    @org.bukkit.event.EventHandler
    public void onQuit(org.bukkit.event.player.PlayerQuitEvent event) {
        insideZones.remove(event.getPlayer().getUniqueId());
        outsideStreak.remove(event.getPlayer().getUniqueId());
    }

    @org.bukkit.event.EventHandler
    public void onClientReady(Player player) {
        sendZoneList(player);
        sendTerrainWhenReady(player, 0);
    }

    private void sendTerrainWhenReady(Player player, int attempt) {
        if (!player.isOnline()) return;
        if (!startupRenderDone && attempt < 10) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> sendTerrainWhenReady(player, attempt + 1), 10L);
            return;
        }
        // Lo que todavia no este renderizado le llega despues por broadcastTerrain, apenas termine.
        for (String zoneId : new ArrayList<>(terrainCache.keySet())) sendTerrain(player, zoneId);
    }

    // ------------------------------------------------------------ red
    private void sendDiscovered(Player player, String zoneId) {
        var out = new java.io.ByteArrayOutputStream();
        writeString(out, zoneId);
        player.sendPluginMessage(plugin, CHANNEL, out.toByteArray());
    }

    private void sendEntered(Player player, String zoneId) {
        var out = new java.io.ByteArrayOutputStream();
        writeString(out, zoneId);
        player.sendPluginMessage(plugin, CHANNEL_ENTER, out.toByteArray());
    }

    public String buildZoneListData() {
        StringBuilder sb = new StringBuilder();
        for (Zone z : zones.values()) {
            if (sb.length() > 0) sb.append(';');
            sb.append(z.id()).append(':').append(z.world()).append(':')
                    .append(z.minX()).append(':').append(z.minZ()).append(':')
                    .append(z.maxX()).append(':').append(z.maxZ());
        }
        return sb.toString();
    }

    private void sendZoneList(Player player) {
        var out = new java.io.ByteArrayOutputStream();
        writeString(out, buildZoneListData());
        player.sendPluginMessage(plugin, CHANNEL_LIST, out.toByteArray());
    }

    private void broadcastZoneList() {
        for (Player p : Bukkit.getOnlinePlayers()) sendZoneList(p);
    }

    private void sendTerrain(Player player, String zoneId) {
        byte[] data = terrainCache.get(zoneId);
        int[] size = terrainSize.get(zoneId);
        if (data == null || size == null) return;
        String b64 = java.util.Base64.getEncoder().encodeToString(data);
        var out = new java.io.ByteArrayOutputStream();
        writeString(out, zoneId);
        writeString(out, size[0] + "x" + size[1]);
        writeString(out, b64);

        if (out.size() > MAX_PLUGIN_MESSAGE_BYTES) {
            plugin.getLogger().warning("El terreno de la zona '" + zoneId + "' pesa " + out.size()
                    + " bytes y supera el limite de " + MAX_PLUGIN_MESSAGE_BYTES
                    + " de los plugin messages. Hay que achicar la zona o partir el mensaje.");
            return;
        }
        try {
            player.sendPluginMessage(plugin, CHANNEL_TERRAIN, out.toByteArray());
        } catch (RuntimeException e) {
            plugin.getLogger().warning("No se pudo mandar el terreno de '" + zoneId + "' a "
                    + player.getName() + ": " + e.getMessage());
        }
    }

    private void broadcastTerrain(String zoneId) {
        for (Player p : Bukkit.getOnlinePlayers()) sendTerrain(p, zoneId);
    }

    private void renderZoneInternal(Zone z) {
        World world = Bukkit.getWorld(z.world());
        if (world == null) return;
        long start = System.currentTimeMillis();
        int[] size = new int[2];
        byte[] data = TerrainRenderer.renderZone(world, z.minX(), z.minZ(), z.maxX(), z.maxZ(), size);
        terrainCache.put(z.id(), data);
        terrainSize.put(z.id(), size);
        plugin.getLogger().info("Terreno de la zona '" + z.id() + "' renderizado (" + size[0] + "x" + size[1]
                + ") en " + (System.currentTimeMillis() - start) + " ms.");
        broadcastTerrain(z.id());
    }

    private void writeString(java.io.ByteArrayOutputStream out, String text) {
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int value = bytes.length;
        while (true) {
            if ((value & ~0x7F) == 0) { out.write(value); break; }
            out.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write(bytes, 0, bytes.length);
    }

    // ------------------------------------------------------------ persistencia
    private void load() {
        if (!file.exists()) return;
        YamlConfiguration data = YamlConfiguration.loadConfiguration(file);
        for (String key : data.getKeys(false)) {
            zones.put(key, new Zone(key,
                    data.getString(key + ".world"),
                    data.getDouble(key + ".minX"), data.getDouble(key + ".minZ"),
                    data.getDouble(key + ".maxX"), data.getDouble(key + ".maxZ")));
        }
    }

    private void save() {
        YamlConfiguration data = new YamlConfiguration();
        for (Zone z : zones.values()) {
            data.set(z.id() + ".world", z.world());
            data.set(z.id() + ".minX", z.minX());
            data.set(z.id() + ".minZ", z.minZ());
            data.set(z.id() + ".maxX", z.maxX());
            data.set(z.id() + ".maxZ", z.maxZ());
        }
        try {
            plugin.getDataFolder().mkdirs();
            data.save(file);
        } catch (IOException e) {
            plugin.getLogger().warning("No se pudo guardar zones.yml: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------ comando
    private class ZoneCommand extends Command {

        ZoneCommand() {
            super("zone");
            setDescription("Define el area de las zonas del mapa");
            setUsage("/zone pos1|pos2 [x z]  |  /zone save <id>  |  /zone remove <id>  |  /zone render <id>  |  /zone list");
            setPermission(PERMISSION);
        }

        @Override
        public boolean execute(CommandSender sender, String label, String[] args) {
            if (!testPermission(sender)) return true;
            if (args.length == 0) {
                sender.sendMessage(Component.text("Uso: " + getUsage(), NamedTextColor.RED));
                return true;
            }

            if (args[0].equalsIgnoreCase("list")) {
                if (zones.isEmpty()) {
                    sender.sendMessage(Component.text("No hay zonas definidas.", NamedTextColor.YELLOW));
                } else {
                    for (Zone z : zones.values()) {
                        sender.sendMessage(Component.text(z.id() + " en " + z.world() + ": ("
                                + (int) z.minX() + "," + (int) z.minZ() + ") a ("
                                + (int) z.maxX() + "," + (int) z.maxZ() + ")", NamedTextColor.GRAY));
                    }
                }
                return true;
            }

            if (args[0].equalsIgnoreCase("remove")) {
                if (args.length != 2) {
                    sender.sendMessage(Component.text("Uso: /zone remove <id>", NamedTextColor.RED));
                    return true;
                }
                boolean ok = zones.remove(args[1]) != null;
                if (ok) { save(); broadcastZoneList(); }
                sender.sendMessage(ok
                        ? Component.text("Zona " + args[1] + " eliminada.", NamedTextColor.GREEN)
                        : Component.text("No existe esa zona: " + args[1], NamedTextColor.RED));
                return true;
            }

            if (args[0].equalsIgnoreCase("pos1") || args[0].equalsIgnoreCase("pos2")) {
                if (!(sender instanceof Player p) && args.length < 3) {
                    sender.sendMessage(Component.text("Desde la consola hay que dar x y z.", NamedTextColor.RED));
                    return true;
                }
                double x, z;
                String world;
                if (args.length >= 3) {
                    try {
                        x = Double.parseDouble(args[1]);
                        z = Double.parseDouble(args[2]);
                    } catch (NumberFormatException e) {
                        sender.sendMessage(Component.text("Coordenadas invalidas.", NamedTextColor.RED));
                        return true;
                    }
                    world = (sender instanceof Player p) ? p.getWorld().getName() : Bukkit.getWorlds().get(0).getName();
                } else {
                    Player p = (Player) sender;
                    x = p.getLocation().getX();
                    z = p.getLocation().getZ();
                    world = p.getWorld().getName();
                }

                UUID key = (sender instanceof Player p) ? p.getUniqueId() : new UUID(0, 0);
                if (args[0].equalsIgnoreCase("pos1")) pos1.put(key, new double[]{x, z});
                else pos2.put(key, new double[]{x, z});
                pendingWorld.put(key, world);

                sender.sendMessage(Component.text((args[0].equalsIgnoreCase("pos1") ? "Posicion 1" : "Posicion 2")
                        + " marcada en (" + (int) x + ", " + (int) z + ") - " + world, NamedTextColor.GREEN));
                return true;
            }

            if (args[0].equalsIgnoreCase("save")) {
                if (args.length != 2) {
                    sender.sendMessage(Component.text("Uso: /zone save <id>", NamedTextColor.RED));
                    return true;
                }
                UUID key = (sender instanceof Player p) ? p.getUniqueId() : new UUID(0, 0);
                double[] a = pos1.get(key), b = pos2.get(key);
                String world = pendingWorld.get(key);
                if (a == null || b == null || world == null) {
                    sender.sendMessage(Component.text("Primero marca /zone pos1 y /zone pos2.", NamedTextColor.RED));
                    return true;
                }
                String id = args[1];
                zones.put(id, new Zone(id, world,
                        Math.min(a[0], b[0]), Math.min(a[1], b[1]),
                        Math.max(a[0], b[0]), Math.max(a[1], b[1])));
                save();
                broadcastZoneList();
                renderZoneInternal(zones.get(id));
                sender.sendMessage(Component.text("Zona " + id + " guardada.", NamedTextColor.GREEN));
                return true;
            }

            if (args[0].equalsIgnoreCase("render")) {
                if (args.length != 2) {
                    sender.sendMessage(Component.text("Uso: /zone render <id>", NamedTextColor.RED));
                    return true;
                }
                Zone z = zones.get(args[1]);
                if (z == null) {
                    sender.sendMessage(Component.text("No existe esa zona: " + args[1], NamedTextColor.RED));
                    return true;
                }
                renderZoneInternal(z);
                int[] size = terrainSize.get(z.id());
                sender.sendMessage(Component.text("Terreno re-renderizado para " + z.id()
                        + (size != null ? " (" + size[0] + "x" + size[1] + ")" : ""), NamedTextColor.GREEN));
                return true;
            }

            sender.sendMessage(Component.text("Uso: " + getUsage(), NamedTextColor.RED));
            return true;
        }

        @Override
        public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
            if (!sender.hasPermission(PERMISSION)) return List.of();
            String last = args[args.length - 1].toLowerCase();
            List<String> options = new ArrayList<>();
            if (args.length == 1) options.addAll(List.of("pos1", "pos2", "save", "remove", "render", "list"));
            else if (args.length == 2 && (args[0].equalsIgnoreCase("save"))) options.addAll(CodexManager.IDS_BY_CATEGORY.get("ZONAS"));
            else if (args.length == 2 && (args[0].equalsIgnoreCase("remove") || args[0].equalsIgnoreCase("render"))) options.addAll(zones.keySet());
            options.removeIf(o -> !o.toLowerCase().startsWith(last));
            return options;
        }
    }
}