package org.enzoland5.enzoland5Plugin;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.messaging.PluginMessageListener;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Items especificos colocables en el mundo con /pickup, que cualquier jugador puede
 * "agarrar" manteniendo F cerca (no desaparecen: cada jugador lo agarra por su cuenta).
 *
 * GANCHO PARA EL FUTURO: cuando un jugador completa un pickup, es un buen lugar para
 * llamar tambien a CodexManager.unlock(player, "CONOCIMIENTO", algunId) si ese pickup
 * especifico esta atado a una entrada del codice.
 */
public class PickupManager implements Listener, PluginMessageListener {

    public record ItemDef(String id, Material material, String displayName) {}

    // Placeholder: agregar mas definiciones aca a medida que se diseñen los items reales.
    public static final Map<String, ItemDef> ITEM_DEFS = Map.of(
            "runic_shard", new ItemDef("runic_shard", Material.PRISMARINE_SHARD, "Fragmento Runico"),
            "ancient_key", new ItemDef("ancient_key", Material.TRIPWIRE_HOOK, "Llave Antigua")
    );

    private static final String CHANNEL_SYNC = "enzoland5:pickup_sync";
    private static final String CHANNEL_COLLECTED = "enzoland5:pickup_collected";
    private static final String CHANNEL_COMPLETE = "enzoland5:pickup_complete";
    private static final String PERMISSION = "enzoland5.pickup.admin";

    // Un poco mas de lo que el cliente exige (INTERACT_RANGE), para tolerar latencia.
    private static final double VALIDATE_RANGE = 5.0;
    private static final float DISPLAY_SCALE = 1.0f;
    private static final float SPIN_DEGREES_PER_TICK = 0f;

    private static class Instance {
        String id, itemDefId, world;
        double x, y, z;
        Set<UUID> collected = new LinkedHashSet<>();
        transient UUID entityUuid;
        transient float yaw = 0f;
    }

    private final Enzoland5Plugin plugin;
    private final File file;
    private final Map<String, Instance> instances = new LinkedHashMap<>();
    private int nextId = 1;

    public PickupManager(Enzoland5Plugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "pickups.yml");
        load();
    }

    public void register() {
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL_SYNC);
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL_COLLECTED);
        plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin, CHANNEL_COMPLETE, this);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.getServer().getCommandMap().register("enzoland5", new PickupCommand());

        for (Instance inst : instances.values()) spawnEntity(inst);

        new BukkitRunnable() {
            @Override public void run() {
                for (Instance inst : instances.values()) {
                    if (liveEntity(inst) == null) continue;
                    inst.yaw = (inst.yaw + SPIN_DEGREES_PER_TICK) % 360f;
                    applyTransform(inst);
                }
            }
        }.runTaskTimer(plugin, 1L, 1L);
    }

    private static final int GROUND_SEARCH_UP = 5;
    private static final int GROUND_SEARCH_DOWN = 40;

    /** Sube si el punto quedo embebido en un bloque, y despues baja hasta apoyarse en el primer piso solido real. */
    private Location snapToGround(Location loc) {
        World world = loc.getWorld();
        int x = loc.getBlockX(), z = loc.getBlockZ();
        int y = loc.getBlockY();
        int minY = Math.max(world.getMinHeight(), y - GROUND_SEARCH_DOWN);
        int maxY = Math.min(world.getMaxHeight() - 1, y + GROUND_SEARCH_UP);

        while (y < maxY && world.getBlockAt(x, y, z).getType().isSolid()) {
            y++;
        }
        while (y > minY && !world.getBlockAt(x, y - 1, z).getType().isSolid()) {
            y--;
        }

        Location snapped = loc.clone();
        snapped.setY(y);
        return snapped;
    }

    // ------------------------------------------------------------ entidad
    private void spawnEntity(Instance inst) {
        World world = Bukkit.getWorld(inst.world);
        if (world == null) return;
        ItemDef def = ITEM_DEFS.get(inst.itemDefId);
        if (def == null) {
            plugin.getLogger().warning("Pickup " + inst.id + " usa un itemDefId desconocido: " + inst.itemDefId);
            return;
        }
        Location loc = new Location(world, inst.x, inst.y, inst.z);
        world.getChunkAt(loc); // fuerza a cargar el chunk para poder ver las entidades que ya haya ahi

        NamespacedKey key = new NamespacedKey(plugin, "pickup_instance");
        ItemDisplay found = null;
        for (org.bukkit.entity.Entity e : world.getNearbyEntities(loc, 3, 3, 3)) {
            if (!(e instanceof ItemDisplay display)) continue;
            String tag = display.getPersistentDataContainer().get(key, org.bukkit.persistence.PersistentDataType.STRING);
            if (!inst.id.equals(tag)) continue;
            if (found == null) {
                found = display; // reutilizamos la primera que encontramos
            } else {
                display.remove(); // era una duplicada de una ejecucion anterior con el bug -> se borra
            }
        }

        if (found != null) {
            inst.entityUuid = found.getUniqueId();
            applyTransform(inst);
            return;
        }

        ItemDisplay display = world.spawn(loc, ItemDisplay.class, d -> {
            ItemStack stack = new ItemStack(def.material());
            ItemMeta meta = stack.getItemMeta();
            meta.displayName(Component.text(def.displayName(), NamedTextColor.WHITE));
            stack.setItemMeta(meta);
            d.setItemStack(stack);
            d.setBillboard(org.bukkit.entity.Display.Billboard.FIXED);
            d.setPersistent(true);
            d.getPersistentDataContainer().set(key, org.bukkit.persistence.PersistentDataType.STRING, inst.id);
        });
        inst.entityUuid = display.getUniqueId();
        applyTransform(inst);
    }

    private static final float GROUND_Y_OFFSET = 0.05f; // separacion del piso, para que no se pise con la textura del bloque

    private void applyTransform(Instance inst) {
        ItemDisplay display = liveEntity(inst);
        if (display == null) return;

        Quaternionf spin = new Quaternionf(new AxisAngle4f((float) Math.toRadians(inst.yaw), 0, 1, 0));
        Quaternionf lieFlat = new Quaternionf(new AxisAngle4f((float) Math.toRadians(-90), 1, 0, 0));

        Transformation t = new Transformation(
                new Vector3f(0, GROUND_Y_OFFSET, 0),
                spin,     // gira en el mundo (alrededor del eje vertical) -> efecto "moneda tirada"
                new Vector3f(DISPLAY_SCALE, DISPLAY_SCALE, DISPLAY_SCALE),
                lieFlat   // pose propia del modelo -> lo acuesta
        );
        display.setTransformation(t);
    }

    private ItemDisplay liveEntity(Instance inst) {
        if (inst.entityUuid == null) return null;
        org.bukkit.entity.Entity e = Bukkit.getEntity(inst.entityUuid);
        return (e instanceof ItemDisplay display && !display.isDead()) ? display : null;
    }

    // ------------------------------------------------------------ colocar / quitar
    public String place(String itemDefId, Location loc) {
        if (!ITEM_DEFS.containsKey(itemDefId)) return null;
        loc = snapToGround(loc);
        String id = "pk" + (nextId++);
        Instance inst = new Instance();
        inst.id = id;
        inst.itemDefId = itemDefId;
        inst.world = loc.getWorld().getName();
        inst.x = loc.getX(); inst.y = loc.getY(); inst.z = loc.getZ();
        instances.put(id, inst);
        spawnEntity(inst);
        save();
        broadcastFullSync();
        return id;
    }

    public boolean remove(String instanceId) {
        Instance inst = instances.remove(instanceId);
        if (inst == null) return false;
        ItemDisplay live = liveEntity(inst);
        if (live != null) live.remove();
        save();
        broadcastFullSync();
        return true;
    }

    // ------------------------------------------------------------ pickup
    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!channel.equals(CHANNEL_COMPLETE)) return;
        try {
            String instanceId = readString(new DataInputStream(new ByteArrayInputStream(message)));
            Instance inst = instances.get(instanceId);
            if (inst == null) return;
            World world = Bukkit.getWorld(inst.world);
            if (world == null || !world.equals(player.getWorld())) return;
            Location target = new Location(world, inst.x, inst.y, inst.z);
            if (player.getLocation().distanceSquared(target) > VALIDATE_RANGE * VALIDATE_RANGE) return;
            if (!inst.collected.add(player.getUniqueId())) return; // ya lo tenia

            save();
            broadcast(new PickupCollectedWrite(instanceId, player.getUniqueId().toString()));
        } catch (IOException e) {
            plugin.getLogger().warning("Mensaje pickup_complete invalido: " + e.getMessage());
        }
    }

    @EventHandler
    public void onClientReady(Player player) {
        sendFullSync(player);
    }

    private void sendFullSync(Player player) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeString(out, buildSyncData());
        player.sendPluginMessage(plugin, CHANNEL_SYNC, out.toByteArray());
    }

    private void broadcastFullSync() {
        for (Player p : Bukkit.getOnlinePlayers()) sendFullSync(p);
    }

    private String buildSyncData() {
        StringBuilder sb = new StringBuilder();
        for (Instance inst : instances.values()) {
            if (sb.length() > 0) sb.append(';');
            sb.append(inst.id).append(':').append(inst.itemDefId).append(':').append(inst.world)
                    .append(':').append(inst.x).append(':').append(inst.y).append(':').append(inst.z)
                    .append(':');
            List<String> uuids = new ArrayList<>();
            for (UUID u : inst.collected) uuids.add(u.toString());
            sb.append(String.join(",", uuids));
        }
        return sb.toString();
    }

    private record PickupCollectedWrite(String instanceId, String uuid) {}

    private void broadcast(PickupCollectedWrite w) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeString(out, w.instanceId());
        writeString(out, w.uuid());
        byte[] data = out.toByteArray();
        for (Player p : Bukkit.getOnlinePlayers()) p.sendPluginMessage(plugin, CHANNEL_COLLECTED, data);
    }

    // ------------------------------------------------------------ persistencia
    private void load() {
        if (!file.exists()) return;
        YamlConfiguration data = YamlConfiguration.loadConfiguration(file);
        for (String key : data.getKeys(false)) {
            Instance inst = new Instance();
            inst.id = key;
            inst.itemDefId = data.getString(key + ".itemDefId");
            inst.world = data.getString(key + ".world");
            inst.x = data.getDouble(key + ".x");
            inst.y = data.getDouble(key + ".y");
            inst.z = data.getDouble(key + ".z");
            for (String u : data.getStringList(key + ".collected")) {
                try { inst.collected.add(UUID.fromString(u)); } catch (IllegalArgumentException ignored) {}
            }
            instances.put(key, inst);
            try {
                int n = Integer.parseInt(key.replace("pk", ""));
                if (n >= nextId) nextId = n + 1;
            } catch (NumberFormatException ignored) {}
        }
    }

    private void save() {
        YamlConfiguration data = new YamlConfiguration();
        for (Instance inst : instances.values()) {
            data.set(inst.id + ".itemDefId", inst.itemDefId);
            data.set(inst.id + ".world", inst.world);
            data.set(inst.id + ".x", inst.x);
            data.set(inst.id + ".y", inst.y);
            data.set(inst.id + ".z", inst.z);
            List<String> uuids = new ArrayList<>();
            for (UUID u : inst.collected) uuids.add(u.toString());
            data.set(inst.id + ".collected", uuids);
        }
        try {
            plugin.getDataFolder().mkdirs();
            data.save(file);
        } catch (IOException e) {
            plugin.getLogger().warning("No se pudo guardar pickups.yml: " + e.getMessage());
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

    // ------------------------------------------------------------ comando
    private class PickupCommand extends Command {

        PickupCommand() {
            super("pickup");
            setDescription("Coloca o quita items especificos recolectables del mundo");
            setUsage("/pickup place <id> [x y z]  |  /pickup remove <instanceId>  |  /pickup list");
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
                if (instances.isEmpty()) {
                    sender.sendMessage(Component.text("No hay pickups colocados.", NamedTextColor.YELLOW));
                } else {
                    for (Instance inst : instances.values()) {
                        sender.sendMessage(Component.text(inst.id + " -> " + inst.itemDefId + " en "
                                + inst.world + " (" + (int) inst.x + ", " + (int) inst.y + ", " + (int) inst.z
                                + ") - " + inst.collected.size() + " jugador(es)", NamedTextColor.GRAY));
                    }
                }
                return true;
            }

            if (args[0].equalsIgnoreCase("remove")) {
                if (args.length != 2) {
                    sender.sendMessage(Component.text("Uso: /pickup remove <instanceId>", NamedTextColor.RED));
                    return true;
                }
                boolean ok = remove(args[1]);
                sender.sendMessage(ok
                        ? Component.text("Pickup " + args[1] + " eliminado.", NamedTextColor.GREEN)
                        : Component.text("No existe ese pickup: " + args[1], NamedTextColor.RED));
                return true;
            }

            if (args[0].equalsIgnoreCase("place")) {
                if (args.length != 2 && args.length != 5) {
                    sender.sendMessage(Component.text("Uso: /pickup place <id> [x y z]", NamedTextColor.RED));
                    return true;
                }
                String defId = args[1];
                if (!ITEM_DEFS.containsKey(defId)) {
                    sender.sendMessage(Component.text("Item desconocido: " + defId
                            + " (validos: " + String.join(", ", ITEM_DEFS.keySet()) + ")", NamedTextColor.RED));
                    return true;
                }

                Location loc;
                if (args.length == 2) {
                    if (!(sender instanceof Player p)) {
                        sender.sendMessage(Component.text("Desde la consola hay que dar coordenadas.", NamedTextColor.RED));
                        return true;
                    }
                    loc = p.getLocation();
                } else {
                    World world = (sender instanceof Player p) ? p.getWorld() : Bukkit.getWorlds().get(0);
                    try {
                        double x = Double.parseDouble(args[2]);
                        double y = Double.parseDouble(args[3]);
                        double z = Double.parseDouble(args[4]);
                        loc = new Location(world, x, y, z);
                    } catch (NumberFormatException e) {
                        sender.sendMessage(Component.text("Coordenadas invalidas.", NamedTextColor.RED));
                        return true;
                    }
                }

                String id = place(defId, loc);
                sender.sendMessage(Component.text("Colocado " + defId + " como " + id, NamedTextColor.GREEN));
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
            if (args.length == 1) options.addAll(List.of("place", "remove", "list"));
            else if (args.length == 2 && args[0].equalsIgnoreCase("place")) options.addAll(ITEM_DEFS.keySet());
            else if (args.length == 2 && args[0].equalsIgnoreCase("remove")) options.addAll(instances.keySet());
            options.removeIf(o -> !o.toLowerCase().startsWith(last));
            return options;
        }
    }
}