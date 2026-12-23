package org.enzoland5.enzoland5Plugin;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.IOException;
import java.util.*;

/**
 * Rutas de NPCs. Se graban caminando (/ruta grabar) y despues se le asignan a un NPC,
 * una sola vez o en loop. Se guardan en routes.yml.
 */
public class RouteManager {

    private static final String PERMISSION = "enzoland5.ruta.admin";
    /** Bloques por tick que coinciden con los pasos de la animacion walk del rey. */
    private static final double DEFAULT_SPEED = 0.065;

    private static class Route {
        String world;
        List<Location> points = new ArrayList<>(); // sin mundo, se completa al usarlas
    }

    private static class Walk {
        String route;
        boolean loop;
        double speed;
        int next = 1;       // punto hacia el que camina
        int step = 1;       // 1 = ida, -1 = vuelta
        Location position;
    }

    private final Enzoland5Plugin plugin;
    private final File file;
    private final Map<String, Route> routes = new LinkedHashMap<>();
    private final Map<String, Walk> walks = new LinkedHashMap<>();   // por id de NPC
    private final Map<UUID, Route> recording = new HashMap<>();
    private final Map<UUID, String> recordingName = new HashMap<>();
    private final Map<String, long[]> tickets = new HashMap<>();     // chunk que mantiene cargado cada caminante
    private final Map<String, String> ticketWorld = new HashMap<>();

    public RouteManager(Enzoland5Plugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "routes.yml");
    }

    public void register() {
        plugin.getServer().getCommandMap().register("enzoland5", new RouteCommand());
        // Se carga un poco despues para que los NPCs y los mundos extra ya existan.
        loadRoutes();
        Bukkit.getScheduler().runTaskLater(plugin, this::resumeWalks, 140L);
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    /** Llamar en onDisable: los NPCs en loop vuelven al inicio para que no queden duplicados. */
    public void shutdown() {
        for (Map.Entry<String, Walk> e : walks.entrySet()) {
            Route route = routes.get(e.getValue().route);
            if (route == null) continue;
            World world = Bukkit.getWorld(route.world);
            if (world == null) continue;
            plugin.getNpcs().get(e.getKey()).ifPresent(h -> h.teleport(at(route, 0, world)));
        }
    }

    // ------------------------------------------------------------ grabacion y movimiento
    private void tick() {
        for (Map.Entry<UUID, Route> e : recording.entrySet()) {
            Player p = Bukkit.getPlayer(e.getKey());
            if (p != null) record(p, e.getValue());
        }
        Iterator<Map.Entry<String, Walk>> it = walks.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Walk> e = it.next();
            if (!advance(e.getKey(), e.getValue())) {
                releaseTicket(e.getKey());
                it.remove();
                save();
            }
        }
    }

    private void record(Player p, Route route) {
        // Solo puntos en el suelo: asi los saltos y escalones quedan como rampas suaves.
        @SuppressWarnings("deprecation")
        boolean ground = p.isOnGround();
        if (!ground || !p.getWorld().getName().equals(route.world)) return;
        Location loc = p.getLocation();
        if (!route.points.isEmpty()
                && distanceSquared(route.points.get(route.points.size() - 1), loc) < 0.25) return;
        route.points.add(flat(loc));
    }

    /** Devuelve false cuando la caminata termino. */
    private boolean advance(String npcId, Walk walk) {
        Route route = routes.get(walk.route);
        Optional<NpcManager.NpcHandle> handle = plugin.getNpcs().get(npcId);
        if (route == null || handle.isEmpty()) return false;
        Mannequin npc = handle.get().entity();
        World world = Bukkit.getWorld(route.world);
        if (npc == null || world == null) return true; // no cargado todavia: esperar

        double remaining = walk.speed;
        float yaw = walk.position.getYaw();
        while (remaining > 0) {
            Location target = at(route, walk.next, world);
            double dx = target.getX() - walk.position.getX();
            double dy = target.getY() - walk.position.getY();
            double dz = target.getZ() - walk.position.getZ();
            double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (dx * dx + dz * dz > 0.0001) yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));

            if (distance > remaining) {
                walk.position.add(dx / distance * remaining, dy / distance * remaining, dz / distance * remaining);
                break;
            }
            walk.position = target;
            remaining -= distance;
            walk.next += walk.step;

            if (walk.next >= 0 && walk.next < route.points.size()) continue;
            if (!walk.loop) {
                walk.position.setYaw(yaw);
                finish(npcId, handle.get(), walk.position);
                return false;
            }
            boolean closed = distanceSquared(route.points.get(0), route.points.get(route.points.size() - 1)) < 4;
            if (closed) {
                walk.next = 0;                      // circuito cerrado: sigue dando vueltas
            } else {
                walk.step = -walk.step;             // ida y vuelta
                walk.next += 2 * walk.step;
            }
        }
        walk.position.setYaw(yaw);
        walk.position.setWorld(world);
        keepLoaded(npcId, walk.position);
        npc.teleport(walk.position);
        return true;
    }

    private void finish(String npcId, NpcManager.NpcHandle handle, Location end) {
        handle.teleport(end); // guarda la posicion final como su nueva casa
        pose(npcId, handle, "stand");
    }

    private void start(String npcId, NpcManager.NpcHandle handle, Walk walk) {
        Route route = routes.get(walk.route);
        World world = Bukkit.getWorld(route.world);
        walk.position = at(route, 0, world);
        handle.teleport(walk.position);
        walk.position = walk.position.clone();
        walks.put(npcId, walk);
        pose(npcId, handle, "walk");
    }

    private void stop(String npcId) {
        Walk walk = walks.remove(npcId);
        releaseTicket(npcId);
        if (walk == null) return;
        plugin.getNpcs().get(npcId).ifPresent(h -> finish(npcId, h, walk.position));
        save();
    }

    private void pose(String npcId, NpcManager.NpcHandle handle, String pose) {
        Mannequin npc = handle.entity();
        if (npcId.equals("rey") && npc != null) {
            plugin.broadcastNpcAnimation(npc.getUniqueId(), "rey:" + pose);
        }
    }

    private void keepLoaded(String npcId, Location loc) {
        long x = loc.getBlockX() >> 4, z = loc.getBlockZ() >> 4;
        long[] old = tickets.get(npcId);
        if (old != null && old[0] == x && old[1] == z && loc.getWorld().getName().equals(ticketWorld.get(npcId))) return;
        releaseTicket(npcId);
        loc.getWorld().addPluginChunkTicket((int) x, (int) z, plugin);
        tickets.put(npcId, new long[]{x, z});
        ticketWorld.put(npcId, loc.getWorld().getName());
    }

    private void releaseTicket(String npcId) {
        long[] old = tickets.remove(npcId);
        String name = ticketWorld.remove(npcId);
        if (old == null) return;
        World world = Bukkit.getWorld(name);
        if (world == null) return;
        // Otro caminante puede estar en el mismo chunk.
        for (Map.Entry<String, long[]> e : tickets.entrySet()) {
            if (Arrays.equals(e.getValue(), old) && name.equals(ticketWorld.get(e.getKey()))) return;
        }
        world.removePluginChunkTicket((int) old[0], (int) old[1], plugin);
    }

    /** Location.distanceSquared falla con puntos sin mundo, por eso se calcula aca. */
    private static double distanceSquared(Location a, Location b) {
        double dx = a.getX() - b.getX(), dy = a.getY() - b.getY(), dz = a.getZ() - b.getZ();
        return dx * dx + dy * dy + dz * dz;
    }

    private static Location flat(Location l) {
        return new Location(null, l.getX(), l.getY(), l.getZ(), l.getYaw(), 0f);
    }

    private static Location at(Route route, int index, World world) {
        Location l = route.points.get(index).clone();
        l.setWorld(world);
        return l;
    }

    // ------------------------------------------------------------ persistencia
    private void loadRoutes() {
        if (!file.exists()) return;
        YamlConfiguration data = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection rs = data.getConfigurationSection("routes");
        if (rs != null) for (String name : rs.getKeys(false)) {
            Route route = new Route();
            route.world = rs.getString(name + ".world");
            for (String line : rs.getStringList(name + ".points")) {
                String[] f = line.split(",");
                route.points.add(new Location(null, Double.parseDouble(f[0]), Double.parseDouble(f[1]),
                        Double.parseDouble(f[2]), Float.parseFloat(f[3]), 0f));
            }
            if (route.points.size() > 1) routes.put(name, route);
        }
    }

    private void resumeWalks() {
        if (!file.exists()) return;
        YamlConfiguration data = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection ws = data.getConfigurationSection("walks");
        if (ws != null) for (String npcId : ws.getKeys(false)) {
            Walk walk = new Walk();
            walk.route = ws.getString(npcId + ".route");
            walk.loop = true; // solo se guardan los loops
            walk.speed = ws.getDouble(npcId + ".speed", DEFAULT_SPEED);
            Route route = routes.get(walk.route);
            if (route == null || Bukkit.getWorld(route.world) == null) continue;
            plugin.getNpcs().get(npcId).ifPresent(h -> start(npcId, h, walk));
        }
    }

    private void save() {
        YamlConfiguration data = new YamlConfiguration();
        routes.forEach((name, route) -> {
            data.set("routes." + name + ".world", route.world);
            data.set("routes." + name + ".points", route.points.stream()
                    .map(l -> l.getX() + "," + l.getY() + "," + l.getZ() + "," + l.getYaw()).toList());
        });
        walks.forEach((npcId, walk) -> {
            if (!walk.loop) return;
            data.set("walks." + npcId + ".route", walk.route);
            data.set("walks." + npcId + ".speed", walk.speed);
        });
        try {
            data.save(file);
        } catch (IOException e) {
            plugin.getLogger().warning("No se pudo guardar routes.yml: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------ comandos
    private class RouteCommand extends Command {

        RouteCommand() {
            super("ruta");
            setDescription("Graba rutas y se las asigna a NPCs");
            setUsage("/ruta grabar <nombre> | parar | cancelar | usar <npc> <ruta> <loop|una> [velocidad]"
                    + " | detener <npc> | borrar <ruta> | list");
            setPermission(PERMISSION); // por defecto: solo operadores
        }

        @Override
        public boolean execute(CommandSender sender, String label, String[] args) {
            if (!testPermission(sender)) return true;
            String sub = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);

            if (sub.equals("grabar") && args.length == 2 && sender instanceof Player p) {
                if (!args[1].matches("[A-Za-z0-9_-]+")) return error(sender, "Nombre invalido.");
                Route route = new Route();
                route.world = p.getWorld().getName();
                recording.put(p.getUniqueId(), route);
                recordingName.put(p.getUniqueId(), args[1]);
                return ok(sender, "Grabando '" + args[1] + "'. Camina y usa /ruta parar.");
            }
            if (sub.equals("parar") && sender instanceof Player p) {
                Route route = recording.get(p.getUniqueId());
                if (route == null) return error(sender, "No estas grabando.");
                if (route.points.size() < 2) return error(sender, "No se grabo ningun recorrido: camina por el suelo, o usa /ruta cancelar.");
                String name = recordingName.remove(p.getUniqueId());
                recording.remove(p.getUniqueId());
                routes.put(name, route);
                save();
                return ok(sender, "Ruta '" + name + "' guardada (" + route.points.size() + " puntos).");
            }
            if (sub.equals("cancelar") && sender instanceof Player p) {
                recording.remove(p.getUniqueId());
                recordingName.remove(p.getUniqueId());
                return ok(sender, "Grabacion cancelada.");
            }
            if (sub.equals("usar") && (args.length == 4 || args.length == 5)) {
                Optional<NpcManager.NpcHandle> handle = plugin.getNpcs().get(args[1]);
                Route route = routes.get(args[2]);
                String mode = args[3].toLowerCase(Locale.ROOT);
                if (handle.isEmpty()) return error(sender, "No existe ese NPC.");
                if (route == null) return error(sender, "No existe esa ruta.");
                if (Bukkit.getWorld(route.world) == null) return error(sender, "El mundo de la ruta no esta cargado.");
                if (!mode.equals("loop") && !mode.equals("una")) return error(sender, "Elegi loop o una.");
                Walk walk = new Walk();
                walk.route = args[2];
                walk.loop = mode.equals("loop");
                walk.speed = DEFAULT_SPEED;
                if (args.length == 5) {
                    try {
                        walk.speed = Double.parseDouble(args[4]);
                    } catch (NumberFormatException e) {
                        return error(sender, "La velocidad es un numero, ej. 0.065");
                    }
                    if (!(walk.speed > 0 && walk.speed <= 1)) return error(sender, "Velocidad entre 0 y 1.");
                }
                releaseTicket(args[1]);
                start(args[1], handle.get(), walk);
                save();
                return ok(sender, args[1] + " empezo la ruta " + args[2] + " (" + mode + ").");
            }
            if (sub.equals("detener") && args.length == 2) {
                if (!walks.containsKey(args[1])) return error(sender, "Ese NPC no esta caminando.");
                stop(args[1]);
                return ok(sender, args[1] + " se detuvo.");
            }
            if (sub.equals("borrar") && args.length == 2) {
                if (!routes.containsKey(args[1])) return error(sender, "No existe esa ruta.");
                new ArrayList<>(walks.keySet()).stream()
                        .filter(id -> walks.get(id).route.equals(args[1]))
                        .forEach(RouteManager.this::stop);
                routes.remove(args[1]);
                save();
                return ok(sender, "Ruta borrada.");
            }
            if (sub.equals("list")) {
                return ok(sender, routes.isEmpty() ? "No hay rutas." : "Rutas: " + String.join(", ", routes.keySet()));
            }
            return error(sender, "Uso: " + getUsage());
        }

        @Override
        public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
            if (!sender.hasPermission(PERMISSION)) return List.of();
            List<String> options = new ArrayList<>();
            String sub = args[0].toLowerCase(Locale.ROOT);
            if (args.length == 1) options.addAll(List.of("grabar", "parar", "cancelar", "usar", "detener", "borrar", "list"));
            else if (args.length == 2 && sub.equals("usar")) {
                for (NpcManager.NpcType type : NpcManager.NpcType.values()) {
                    plugin.getNpcs().byType(type).forEach(h -> options.add(h.id()));
                }
            }
            else if (args.length == 2 && sub.equals("detener")) options.addAll(walks.keySet());
            else if (args.length == 2 && sub.equals("borrar")) options.addAll(routes.keySet());
            else if (args.length == 3 && sub.equals("usar")) options.addAll(routes.keySet());
            else if (args.length == 4 && sub.equals("usar")) options.addAll(List.of("loop", "una"));
            String last = args[args.length - 1].toLowerCase(Locale.ROOT);
            options.removeIf(o -> !o.toLowerCase(Locale.ROOT).startsWith(last));
            return options;
        }

        private boolean ok(CommandSender s, String text) {
            s.sendMessage(Component.text(text, NamedTextColor.GREEN));
            return true;
        }

        private boolean error(CommandSender s, String text) {
            s.sendMessage(Component.text(text, NamedTextColor.RED));
            return true;
        }
    }
}
