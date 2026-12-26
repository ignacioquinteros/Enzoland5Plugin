package org.enzoland5.enzoland5Plugin;

import io.papermc.paper.entity.TeleportFlag;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Input;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Carretas: el cuerpo lo dibuja el mod sobre un soporte de armadura; los caballos son de Minecraft. */
public class CartManager implements Listener {

    private static final double MAX_SPEED = 0.45;      // bloques por tick: 9 por segundo (correr a pie son 5,6)
    private static final double ACCEL = 0.01;
    private static final double FRICTION = 0.006;      // al soltar W
    private static final double BRAKE = 0.03;          // con S (no hay marcha atras)
    private static final float TURN_SPEED = 3.0f;      // grados por tick
    private static final double SEAT_Y = 0.0;          // subir o bajar a los sentados
    private static final String CHANNEL = "enzoland5:carts";
    private static final String PERMISSION = "enzoland5.carreta.admin";

    /** Posiciones en pixeles del modelo: x = derecha, z negativo = adelante. El asiento 0 es el conductor. */
    private enum Kind {
        GRANDE("carreta_grande", -88, new double[]{-40, -4, 30}, 2.8f, new double[][]{
                {0, 23.6, -46},
                {17, 21.6, -32}, {17, 21.6, -15}, {17, 21.6, 2}, {17, 21.6, 19}, {17, 21.6, 36},
                {-17, 21.6, -23.5}, {-17, 21.6, -6.5}, {-17, 21.6, 10.5}, {-17, 21.6, 27.5}}),
        CHICA("carreta_chica", -60, new double[]{-14, 8}, 2.6f, new double[][]{{0, 23.6, -18}, {14, 21.6, 3}, {-14, 21.6, 3}});

        final String model;
        final double horseZ;
        final double[][] seats;
        final double[] hitboxZ;   // donde van las cajas clickeables a lo largo de la carreta
        final float hitboxWidth;

        Kind(String model, double horseZ, double[] hitboxZ, float hitboxWidth, double[][] seats) {
            this.hitboxZ = hitboxZ;
            this.hitboxWidth = hitboxWidth;
            this.model = model;
            this.horseZ = horseZ;
            this.seats = seats;
        }
    }

    private static class Cart {
        Kind kind;
        String world;
        double x, y, z;
        float yaw;
        double speed;
        int team;              // 0 = no es la carreta de ningun equipo
        boolean appearing;     // mientras se junta la magia todavia no hay entidades
        long movingSince, stoppedSince;
        ArmorStand body;
        final List<ArmorStand> seats = new ArrayList<>();
        final List<Interaction> clicks = new ArrayList<>();
        final List<Horse> horses = new ArrayList<>();
    }

    private final Enzoland5Plugin plugin;
    private final NamespacedKey key;
    private final File file;
    private final Map<String, Cart> carts = new LinkedHashMap<>();
    private int ticks;

    /** Zona sin carretas: rectangulo en el plano, a cualquier altura. */
    private record Zone(String world, int minX, int minZ, int maxX, int maxZ) {
        boolean contains(String w, double x, double z) {
            return world.equals(w) && x >= minX && x < maxX + 1 && z >= minZ && z < maxZ + 1;
        }
    }

    private final List<Zone> zones = new ArrayList<>();
    private final Map<UUID, Location[]> corners = new HashMap<>();

    /** Donde aparece la carreta de cada equipo y que boton la llama. */
    private record Spot(Location spawn, Location button) {}

    private record Request(UUID requester, int team, boolean button, long expires) {}

    private final TeamManager teams;
    private final File spotsFile;
    private final Map<Integer, Spot> spots = new HashMap<>();
    private final Map<Integer, Request> requests = new HashMap<>();

    public CartManager(Enzoland5Plugin plugin) {
        this.plugin = plugin;
        this.key = new NamespacedKey(plugin, "carreta");
        this.file = new File(plugin.getDataFolder(), "carts.yml");
        this.spotsFile = new File(plugin.getDataFolder(), "cartspots.yml");
        this.teams = new TeamManager(plugin);
    }

    public void register() {
        teams.register();
        loadSpots();
        loadZones();
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL);
        plugin.getServer().getCommandMap().register("enzoland5", new CartCommand());
        Bukkit.getScheduler().runTaskLater(plugin, this::load, 100L);
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 101L, 1L);
    }

    public void shutdown() {
        save();
        carts.values().forEach(this::despawn);
    }

    // ------------------------------------------------------------ movimiento
    private void tick() {
        ticks++;
        for (Cart cart : carts.values()) {
            World world = Bukkit.getWorld(cart.world);
            if (world == null) continue;
            if (cart.appearing) continue;
            if (cart.body == null || !cart.body.isValid()) {
                if (world.isChunkLoaded((int) cart.x >> 4, (int) cart.z >> 4)) spawn(cart, world);
                continue;
            }
            drive(cart, world);
        }
        vanishInZones();
        if (ticks % 5 == 0) broadcast();
    }

    // ------------------------------------------------------------ zonas sin carretas
    /** Se miran el centro y la punta de los caballos, para que no lleguen a meterse. */
    private boolean forbidden(Cart cart) {
        double rad = Math.toRadians(cart.yaw), front = -cart.kind.horseZ / 16.0 + 1.0;
        double fx = cart.x - Math.sin(rad) * front, fz = cart.z + Math.cos(rad) * front;
        return zones.stream().anyMatch(z -> z.contains(cart.world, cart.x, cart.z) || z.contains(cart.world, fx, fz));
    }

    private boolean forbidden(Location loc) {
        return zones.stream().anyMatch(z -> z.contains(loc.getWorld().getName(), loc.getX(), loc.getZ()));
    }

    private void vanishInZones() {
        if (zones.isEmpty()) return;
        boolean removed = false;
        for (Iterator<Cart> it = carts.values().iterator(); it.hasNext(); ) {
            Cart cart = it.next();
            World world = Bukkit.getWorld(cart.world);
            if (world == null || cart.body == null || !forbidden(cart)) continue;
            riders(cart).forEach(p -> say(p, "La magia del rey no permite carretas en esta zona.", NamedTextColor.YELLOW));
            burst(cart, world);
            world.playSound(at(cart, world, 0, 16, 0, 0), Sound.BLOCK_BEACON_DEACTIVATE, 1.2f, 1.6f);
            despawn(cart);
            it.remove();
            removed = true;
        }
        if (removed) {
            save();
            broadcast();
        }
    }

    private void loadZones() {
        File file = new File(plugin.getDataFolder(), "cartzones.yml");
        if (!file.exists()) return;
        for (Map<?, ?> m : YamlConfiguration.loadConfiguration(file).getMapList("zonas")) {
            zones.add(new Zone((String) m.get("mundo"), (Integer) m.get("minX"), (Integer) m.get("minZ"),
                    (Integer) m.get("maxX"), (Integer) m.get("maxZ")));
        }
    }

    private void saveZones() {
        YamlConfiguration data = new YamlConfiguration();
        data.set("zonas", zones.stream().map(z -> Map.of("mundo", z.world(), "minX", z.minX(), "minZ", z.minZ(),
                "maxX", z.maxX(), "maxZ", z.maxZ())).toList());
        try {
            data.save(new File(plugin.getDataFolder(), "cartzones.yml"));
        } catch (IOException e) {
            plugin.getLogger().warning("No se pudo guardar cartzones.yml: " + e.getMessage());
        }
    }

    /** /carreta pos <1|2> y /carreta zona <quitar|lista>. */
    private void zoneCommand(Player player, String[] args) {
        Location here = player.getLocation();
        if (args[0].equalsIgnoreCase("pos") && args.length == 2 && args[1].matches("[12]")) {
            Location[] pair = corners.computeIfAbsent(player.getUniqueId(), k -> new Location[2]);
            pair[Integer.parseInt(args[1]) - 1] = here;
            if (pair[0] == null || pair[1] == null || !pair[0].getWorld().equals(pair[1].getWorld())) {
                say(player, "Posicion " + args[1] + " marcada. Falta la otra esquina.", NamedTextColor.GREEN);
                return;
            }
            zones.add(new Zone(here.getWorld().getName(),
                    Math.min(pair[0].getBlockX(), pair[1].getBlockX()), Math.min(pair[0].getBlockZ(), pair[1].getBlockZ()),
                    Math.max(pair[0].getBlockX(), pair[1].getBlockX()), Math.max(pair[0].getBlockZ(), pair[1].getBlockZ())));
            corners.remove(player.getUniqueId());
            saveZones();
            say(player, "Zona sin carretas creada.", NamedTextColor.GREEN);
        } else if (args.length == 2 && args[1].equalsIgnoreCase("quitar")) {
            boolean removed = zones.removeIf(z -> z.contains(here.getWorld().getName(), here.getX(), here.getZ()));
            if (removed) saveZones();
            say(player, removed ? "Zona quitada." : "No estas dentro de ninguna zona.", NamedTextColor.GREEN);
        } else if (args.length == 2 && args[1].equalsIgnoreCase("lista")) {
            say(player, zones.isEmpty() ? "No hay zonas." : "", NamedTextColor.YELLOW);
            zones.forEach(z -> say(player, z.world() + ": " + z.minX() + "," + z.minZ() + " a " + z.maxX() + "," + z.maxZ(),
                    NamedTextColor.YELLOW));
        } else {
            say(player, "Uso: /carreta pos <1|2> | zona <quitar|lista>", NamedTextColor.RED);
        }
    }

    private Player driver(Cart cart) {
        List<Entity> passengers = cart.seats.isEmpty() ? List.of() : cart.seats.get(0).getPassengers();
        return !passengers.isEmpty() && passengers.get(0) instanceof Player p ? p : null;
    }

    private void drive(Cart cart, World world) {
        double before = cart.speed;
        Player driver = driver(cart);
        float turn = 0;
        if (driver != null) {
            Input input = driver.getCurrentInput();
            if (input.isBackward()) cart.speed -= BRAKE;
            else if (input.isForward()) cart.speed += ACCEL;
            else cart.speed -= FRICTION;
            turn = (input.isRight() ? 1 : 0) - (input.isLeft() ? 1 : 0);
        } else {
            cart.speed -= FRICTION * 2;
        }
        cart.speed = Math.max(0, Math.min(MAX_SPEED, cart.speed));

        if (cart.speed > 0) {
            // Para doblar hay que estar avanzando, como una carreta de verdad
            float yaw = cart.yaw + turn * TURN_SPEED * (float) Math.min(1, cart.speed / (MAX_SPEED * 0.5));
            double nx = cart.x - Math.sin(Math.toRadians(yaw)) * cart.speed;
            double nz = cart.z + Math.cos(Math.toRadians(yaw)) * cart.speed;
            double front = -cart.kind.horseZ / 16.0 + 1.0;
            double fx = nx - Math.sin(Math.toRadians(yaw)) * front;
            double fz = nz + Math.cos(Math.toRadians(yaw)) * front;
            Double ground = ground(world, nx, cart.y, nz);
            Double ahead = ground(world, fx, cart.y, fz);
            boolean wall = ahead == null || ground == null || ahead - cart.y > 1.2
                    || !world.getBlockAt((int) Math.floor(fx), (int) Math.floor(ahead + 1.2), (int) Math.floor(fz)).isPassable();
            if (wall) {
                cart.speed = 0;
            } else {
                cart.x = nx;
                cart.z = nz;
                cart.yaw = yaw;
                cart.y += Math.max(-0.45, Math.min(0.45, ground - cart.y));
            }
        }

        long now = System.currentTimeMillis();
        if (before == 0 && cart.speed > 0) cart.movingSince = now;
        if (before > 0 && cart.speed == 0) {
            cart.stoppedSince = now;
            save();
        }
        place(cart, world);
    }

    /** Altura del suelo bajo un punto, o null si es un precipicio. */
    private Double ground(World world, double x, double y, double z) {
        RayTraceResult hit = world.rayTraceBlocks(new Location(world, x, y + 1.6, z), new Vector(0, -1, 0),
                6, FluidCollisionMode.NEVER, true);
        return hit == null ? null : hit.getHitPosition().getY();
    }

    /** Convierte una posicion del modelo (pixeles) en una del mundo. */
    private Location at(Cart cart, World world, double px, double py, double pz, float yaw) {
        double rad = Math.toRadians(cart.yaw);
        double right = px / 16.0, forward = -pz / 16.0;
        return new Location(world,
                cart.x - Math.cos(rad) * right - Math.sin(rad) * forward,
                cart.y + py / 16.0,
                cart.z - Math.sin(rad) * right + Math.cos(rad) * forward,
                yaw, 0);
    }

    private float seatYaw(Cart cart, int seat) {
        if (seat == 0) return cart.yaw;
        return cart.yaw + (cart.kind.seats[seat][0] > 0 ? -90 : 90); // los pasajeros miran hacia adentro
    }

    private void move(Entity entity, Location to) {
        entity.teleport(to, TeleportFlag.EntityState.RETAIN_PASSENGERS);
    }

    private void place(Cart cart, World world) {
        move(cart.body, at(cart, world, 0, 0, 0, cart.yaw));
        cart.body.setBodyYaw(cart.yaw);
        for (int i = 0; i < cart.seats.size(); i++) {
            double[] s = cart.kind.seats[i];
            float yaw = seatYaw(cart, i);
            move(cart.seats.get(i), at(cart, world, s[0], s[1] + SEAT_Y * 16, s[2], yaw));
            cart.seats.get(i).setBodyYaw(yaw);
        }
        for (int i = 0; i < cart.clicks.size(); i++) {
            move(cart.clicks.get(i), at(cart, world, 0, 0, cart.kind.hitboxZ[i], cart.yaw));
        }
        for (int i = 0; i < cart.horses.size(); i++) {
            Horse horse = cart.horses.get(i);
            Location to = at(cart, world, i == 0 ? -11 : 11, 0, cart.kind.horseZ, cart.yaw);
            Double ground = ground(world, to.getX(), cart.y, to.getZ());
            if (ground != null) to.setY(ground);
            move(horse, to);
            horse.setBodyYaw(cart.yaw);
        }
    }

    // ------------------------------------------------------------ entidades
    private <T extends Entity> T tag(T entity) {
        entity.setPersistent(false);
        entity.setInvulnerable(true);
        entity.setGravity(false);
        entity.setSilent(true);
        entity.getPersistentDataContainer().set(key, PersistentDataType.BYTE, (byte) 1);
        return entity;
    }

    private ArmorStand marker(World world, Location at, boolean invisible) {
        return world.spawn(at, ArmorStand.class, a -> {
            tag(a);
            a.setMarker(true);
            a.setInvisible(invisible);
            a.setBasePlate(false);
        });
    }

    private void spawn(Cart cart, World world) {
        despawn(cart);
        cart.body = marker(world, at(cart, world, 0, 0, 0, cart.yaw), false); // el mod dibuja la carreta aca
        for (int i = 0; i < cart.kind.seats.length; i++) {
            double[] s = cart.kind.seats[i];
            cart.seats.add(marker(world, at(cart, world, s[0], s[1], s[2], seatYaw(cart, i)), true));
        }
        for (double z : cart.kind.hitboxZ) {
            cart.clicks.add(world.spawn(at(cart, world, 0, 0, z, cart.yaw), Interaction.class, in -> {
                tag(in);
                in.setInteractionWidth(cart.kind.hitboxWidth);
                in.setInteractionHeight(1.35f);
            }));
        }
        Horse.Color[] colors = {Horse.Color.BROWN, Horse.Color.DARK_BROWN};
        for (Horse.Color color : colors) {
            cart.horses.add(world.spawn(at(cart, world, 0, 0, cart.kind.horseZ, cart.yaw), Horse.class, h -> {
                tag(h);
                h.setAI(false);
                h.setAdult();
                h.setCollidable(false);
                h.setColor(color);
                h.setStyle(Horse.Style.NONE);
            }));
        }
        // Un caballo con algo montado no come pasto (y asi las riendas no quedan flotando)
        for (Horse horse : cart.horses) {
            horse.addPassenger(marker(world, horse.getLocation(), true));
        }
        place(cart, world);
    }

    private void despawn(Cart cart) {
        if (cart.body != null) cart.body.remove();
        cart.body = null;
        cart.seats.forEach(Entity::remove);
        cart.clicks.forEach(Entity::remove);
        cart.horses.forEach(h -> {
            h.getPassengers().forEach(Entity::remove);
            h.remove();
        });
        cart.seats.clear();
        cart.clicks.clear();
        cart.horses.clear();
    }

    private boolean isCartEntity(Entity entity) {
        return entity.getPersistentDataContainer().has(key, PersistentDataType.BYTE);
    }

    @EventHandler
    public void onClick(PlayerInteractEntityEvent event) {
        if (!isCartEntity(event.getRightClicked())) return;
        event.setCancelled(true); // nadie monta ni ensilla a los caballos
        Player player = event.getPlayer();
        if (event.getHand() != EquipmentSlot.HAND || player.isInsideVehicle()) return;
        for (Cart cart : carts.values()) {
            if (!cart.clicks.contains(event.getRightClicked()) && !cart.horses.contains(event.getRightClicked())) continue;
            // El primero libre: el 0 es el conductor
            for (ArmorStand seat : cart.seats) {
                if (seat.getPassengers().isEmpty()) {
                    seat.addPassenger(player);
                    broadcast();
                    return;
                }
            }
            player.sendMessage(Component.text("La carreta esta llena.", NamedTextColor.RED));
            return;
        }
    }

    @EventHandler
    public void onClickAt(PlayerInteractAtEntityEvent event) {
        if (isCartEntity(event.getRightClicked())) event.setCancelled(true);
    }

    @EventHandler
    public void onDamage(EntityDamageEvent event) {
        if (isCartEntity(event.getEntity())) event.setCancelled(true);
    }

    // ------------------------------------------------------------ red y guardado
    private String animation(Cart cart) {
        long now = System.currentTimeMillis();
        if (cart.speed > 0) {
            if (driver(cart) == null) return "rolling";
            return now - cart.movingSince < 1200 ? "start" : "drive";
        }
        if (driver(cart) == null) return "idle";
        return now - cart.stoppedSince < 1000 ? "stop" : "idle_driver";
    }

    private void broadcast() {
        StringBuilder data = new StringBuilder();
        for (Cart cart : carts.values()) {
            if (cart.body == null) continue;
            data.append(cart.body.getUniqueId()).append(',').append(cart.kind.model).append(',')
                    .append(animation(cart)).append(';');
        }
        byte[] text = data.toString().getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int length = text.length;
        while ((length & ~0x7F) != 0) {
            out.write((length & 0x7F) | 0x80);
            length >>>= 7;
        }
        out.write(length);
        out.write(text, 0, text.length);
        byte[] message = out.toByteArray();
        Bukkit.getOnlinePlayers().forEach(p -> p.sendPluginMessage(plugin, CHANNEL, message));
    }

    private void load() {
        if (!file.exists()) return;
        YamlConfiguration data = YamlConfiguration.loadConfiguration(file);
        for (String id : data.getKeys(false)) {
            Cart cart = new Cart();
            cart.kind = Kind.valueOf(data.getString(id + ".tipo"));
            cart.world = data.getString(id + ".mundo");
            cart.x = data.getDouble(id + ".x");
            cart.y = data.getDouble(id + ".y");
            cart.z = data.getDouble(id + ".z");
            cart.yaw = (float) data.getDouble(id + ".yaw");
            cart.team = data.getInt(id + ".equipo");
            carts.put(id, cart);
        }
    }

    private void save() {
        YamlConfiguration data = new YamlConfiguration();
        carts.forEach((id, c) -> {
            data.set(id + ".tipo", c.kind.name());
            data.set(id + ".mundo", c.world);
            data.set(id + ".x", c.x);
            data.set(id + ".y", c.y);
            data.set(id + ".z", c.z);
            data.set(id + ".yaw", c.yaw);
            data.set(id + ".equipo", c.team);
        });
        try {
            data.save(file);
        } catch (IOException e) {
            plugin.getLogger().warning("No se pudo guardar carts.yml: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------ carreta de cada equipo
    private Cart teamCart(int team) {
        return carts.values().stream().filter(c -> c.team == team).findFirst().orElse(null);
    }

    private List<Player> riders(Cart cart) {
        List<Player> riders = new ArrayList<>();
        for (ArmorStand seat : cart.seats) {
            for (Entity e : seat.getPassengers()) if (e instanceof Player p) riders.add(p);
        }
        return riders;
    }

    /** El boton la lleva a su punto; /carreta pedir la lleva al lado de quien la pide. */
    private void request(Player player, boolean button) {
        int team = teams.teamOf(player.getUniqueId());
        Spot spot = spots.get(team);
        if (team == 0) {
            say(player, "No estas en ningun equipo.", NamedTextColor.RED);
            return;
        }
        if (button && spot == null) {
            say(player, "Tu equipo todavia no tiene un punto para la carreta.", NamedTextColor.RED);
            return;
        }
        Cart cart = teamCart(team);
        List<Player> riders = cart == null ? List.of() : riders(cart);
        if (riders.contains(player)) {
            say(player, "Ya estas en la carreta.", NamedTextColor.YELLOW);
            return;
        }
        if (riders.isEmpty()) {
            bring(team, button ? spot.spawn() : beside(player));
            say(player, "La magia del rey trae la carreta.", NamedTextColor.GREEN);
            return;
        }
        Request pending = requests.get(team);
        if (pending != null && pending.expires() > System.currentTimeMillis()) {
            say(player, "Ya hay un pedido esperando respuesta.", NamedTextColor.YELLOW);
            return;
        }
        requests.put(team, new Request(player.getUniqueId(), team, button, System.currentTimeMillis() + 30_000));
        say(player, "Alguien de tu equipo esta utilizando la carreta, solicitando permiso...", NamedTextColor.YELLOW);

        // Se les pregunta a los que van arriba y a los companeros que esten cerca
        Set<Player> asked = new LinkedHashSet<>(riders);
        for (Player other : Bukkit.getOnlinePlayers()) {
            if (other != player && teams.teamOf(other.getUniqueId()) == team && near(other, cart, 10)) asked.add(other);
        }
        Component question = Component.text("Alguien de tu equipo esta solicitando la carreta, dar permiso? ", NamedTextColor.YELLOW)
                .append(Component.text("[Aceptar]", NamedTextColor.GREEN).clickEvent(ClickEvent.runCommand("/carreta responder si")))
                .append(Component.text("  "))
                .append(Component.text("[Rechazar]", NamedTextColor.RED).clickEvent(ClickEvent.runCommand("/carreta responder no")));
        asked.forEach(p -> p.sendMessage(question));
    }

    private boolean near(Player player, Cart cart, double distance) {
        if (!player.getWorld().getName().equals(cart.world)) return false;
        double dx = player.getLocation().getX() - cart.x, dz = player.getLocation().getZ() - cart.z;
        return dx * dx + dz * dz <= distance * distance;
    }

    private void answer(Player player, boolean yes) {
        int team = teams.teamOf(player.getUniqueId());
        Request request = requests.get(team);
        Cart cart = teamCart(team);
        if (request == null || request.expires() < System.currentTimeMillis()) {
            say(player, "Ese pedido ya no esta activo.", NamedTextColor.RED);
            return;
        }
        if (request.requester().equals(player.getUniqueId())
                || (cart != null && !riders(cart).contains(player) && !near(player, cart, 10))) {
            say(player, "No podes responder ese pedido.", NamedTextColor.RED);
            return;
        }
        requests.remove(team);
        Player requester = Bukkit.getPlayer(request.requester());
        say(player, yes ? "Diste permiso." : "Rechazaste el pedido.", NamedTextColor.GRAY);
        if (yes && request.button() && spots.containsKey(team)) bring(team, spots.get(team).spawn());
        else if (yes && !request.button() && requester != null) bring(team, beside(requester));
        if (requester != null) {
            say(requester, yes ? "Permiso concedido: la carreta va en camino." : "Tu equipo rechazo el pedido.",
                    yes ? NamedTextColor.GREEN : NamedTextColor.RED);
        }
    }

    /** Al lado del jugador (3,5 bloques a su derecha) para no aparecerle encima. */
    private Location beside(Player player) {
        Location loc = player.getLocation();
        double rad = Math.toRadians(loc.getYaw());
        Location side = loc.clone().add(-Math.cos(rad) * 3.5, 0, -Math.sin(rad) * 3.5);
        Double ground = ground(loc.getWorld(), side.getX(), loc.getY(), side.getZ());
        if (ground == null || ground - loc.getY() > 1.2) return loc;
        side.setY(ground);
        return side;
    }

    /** Lleva (o crea) la carreta del equipo; los que iban arriba se bajan. */
    private void bring(int team, Location to) {
        if (forbidden(to)) {
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (teams.teamOf(p.getUniqueId()) == team) say(p, "Ahi no se puede traer la carreta.", NamedTextColor.RED);
            }
            return;
        }
        Cart cart = teamCart(team);
        if (cart == null) {
            cart = new Cart();
            cart.kind = Kind.CHICA;
            cart.team = team;
            carts.put("equipo_" + team, cart);
        }
        if (cart.appearing) return;
        World old = cart.world == null ? null : Bukkit.getWorld(cart.world);
        if (cart.body != null && old != null) burst(cart, old); // se desvanece de donde estaba
        despawn(cart);
        cart.world = to.getWorld().getName();
        cart.x = to.getX();
        cart.y = to.getY();
        cart.z = to.getZ();
        cart.yaw = to.getYaw();
        cart.speed = 0;
        appear(cart, to.getWorld());
        save();
        broadcast();
    }

    // ------------------------------------------------------------ magia del rey
    /** El fuego verde se junta durante un segundo y recien ahi aparece la carreta. */
    private void appear(Cart cart, World world) {
        cart.appearing = true;
        world.playSound(at(cart, world, 0, 16, 0, 0), Sound.BLOCK_BEACON_ACTIVATE, 1.2f, 1.6f);
        Random random = new Random();
        new org.bukkit.scheduler.BukkitRunnable() {
            private int tick;

            @Override
            public void run() {
                if (!carts.containsValue(cart)) { // la quitaron mientras aparecia
                    cancel();
                    return;
                }
                if (tick++ < 20) {
                    for (int i = 0; i < 25; i++) {
                        Location target = randomPoint(cart, world, random);
                        double dx = random.nextDouble() * 3 - 1.5, dz = random.nextDouble() * 3 - 1.5;
                        // count 0: la particula sale con esa direccion (hacia la carreta)
                        world.spawnParticle(Particle.COPPER_FIRE_FLAME, target.clone().add(dx, 0, dz),
                                0, -dx, 0, -dz, 0.08);
                    }
                    return;
                }
                cart.appearing = false;
                if (world.isChunkLoaded((int) cart.x >> 4, (int) cart.z >> 4)) spawn(cart, world);
                burst(cart, world);
                broadcast();
                cancel();
            }
        }.runTaskTimer(plugin, 0L, 1L);
    }

    private void burst(Cart cart, World world) {
        Random random = new Random();
        for (int i = 0; i < 220; i++) {
            world.spawnParticle(Particle.COPPER_FIRE_FLAME, randomPoint(cart, world, random), 1, 0, 0, 0, 0.03);
        }
    }

    /** Un punto al azar dentro del volumen de la carreta y los caballos. */
    private Location randomPoint(Cart cart, World world, Random random) {
        double front = cart.kind.horseZ - 20, back = 45;
        return at(cart, world, random.nextDouble() * 48 - 24, random.nextDouble() * 32,
                front + random.nextDouble() * (back - front), 0);
    }

    @EventHandler
    public void onButton(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getHand() != EquipmentSlot.HAND
                || event.getClickedBlock() == null) return;
        Location clicked = event.getClickedBlock().getLocation();
        for (Map.Entry<Integer, Spot> e : spots.entrySet()) {
            if (!e.getValue().button().equals(clicked)) continue;
            if (teams.teamOf(event.getPlayer().getUniqueId()) != e.getKey()) {
                say(event.getPlayer(), "Este boton es de otro equipo.", NamedTextColor.RED);
            } else {
                request(event.getPlayer(), true);
            }
            return;
        }
    }

    private void loadSpots() {
        if (!spotsFile.exists()) return;
        // Se lee un poco despues para que los mundos extra ya esten cargados
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            YamlConfiguration data = YamlConfiguration.loadConfiguration(spotsFile);
            for (String key : data.getKeys(false)) {
                Location spawn = data.getLocation(key + ".punto");
                Location button = data.getLocation(key + ".boton");
                if (spawn != null && button != null) spots.put(Integer.parseInt(key), new Spot(spawn, button));
            }
        }, 90L);
    }

    private void saveSpots() {
        YamlConfiguration data = new YamlConfiguration();
        spots.forEach((team, spot) -> {
            data.set(team + ".punto", spot.spawn());
            data.set(team + ".boton", spot.button());
        });
        try {
            data.save(spotsFile);
        } catch (IOException e) {
            plugin.getLogger().warning("No se pudo guardar cartspots.yml: " + e.getMessage());
        }
    }

    private static void say(Player player, String text, NamedTextColor color) {
        player.sendMessage(Component.text(text, color));
    }

    private class CartCommand extends Command {
        CartCommand() {
            super("carreta");
            setUsage("/carreta <pedir|grande|chica|quitar|boton <1-4>>");
        }

        @Override
        public boolean execute(CommandSender sender, String label, String[] args) {
            if (!(sender instanceof Player player)) return true;
            String first = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "";

            // Para cualquier jugador
            if (first.equals("pedir")) {
                request(player, false);
                return true;
            }
            if (first.equals("responder") && args.length == 2) {
                answer(player, args[1].equalsIgnoreCase("si"));
                return true;
            }

            // El resto, solo operadores
            if (!player.hasPermission(PERMISSION) && !player.isOp()) {
                say(player, "No tenes permiso.", NamedTextColor.RED);
                return true;
            }
            if (first.equals("boton") && args.length == 2 && args[1].matches("[1-4]")) {
                var block = player.getTargetBlockExact(5);
                if (block == null || !block.getType().name().endsWith("_BUTTON")) {
                    say(player, "Mira un boton mientras usas el comando.", NamedTextColor.RED);
                    return true;
                }
                spots.put(Integer.parseInt(args[1]), new Spot(player.getLocation(), block.getLocation()));
                saveSpots();
                say(player, "Boton del equipo " + args[1] + " listo: la carreta aparecera donde estas parado.",
                        NamedTextColor.GREEN);
                return true;
            }
            if (first.equals("pos") || first.equals("zona")) {
                zoneCommand(player, args);
                return true;
            }
            String sub = args.length == 1 ? first : "";
            if ((sub.equals("grande") || sub.equals("chica")) && forbidden(player.getLocation())) {
                say(player, "Esta es una zona sin carretas.", NamedTextColor.RED);
                return true;
            }
            if (sub.equals("grande") || sub.equals("chica")) {
                Cart cart = new Cart();
                cart.kind = Kind.valueOf(sub.toUpperCase(Locale.ROOT));
                Location loc = player.getLocation();
                cart.world = loc.getWorld().getName();
                cart.x = loc.getX();
                cart.y = loc.getY();
                cart.z = loc.getZ();
                cart.yaw = loc.getYaw();
                carts.put("carreta_" + System.currentTimeMillis(), cart);
                appear(cart, loc.getWorld());
                save();
                player.sendMessage(Component.text("Carreta creada.", NamedTextColor.GREEN));
            } else if (sub.equals("quitar")) {
                Location here = player.getLocation();
                String nearest = null;
                double best = 100;
                for (Map.Entry<String, Cart> e : carts.entrySet()) {
                    Cart c = e.getValue();
                    if (!c.world.equals(here.getWorld().getName())) continue;
                    double d = Math.pow(c.x - here.getX(), 2) + Math.pow(c.z - here.getZ(), 2);
                    if (d < best) {
                        best = d;
                        nearest = e.getKey();
                    }
                }
                if (nearest == null) {
                    player.sendMessage(Component.text("No hay una carreta cerca.", NamedTextColor.RED));
                    return true;
                }
                despawn(carts.remove(nearest));
                save();
                player.sendMessage(Component.text("Carreta quitada.", NamedTextColor.GREEN));
            } else {
                player.sendMessage(Component.text("Uso: " + getUsage(), NamedTextColor.RED));
            }
            return true;
        }

        @Override
        public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
            if (args.length == 1) return List.of("pedir", "grande", "chica", "quitar", "boton", "pos", "zona");
            return args.length == 2 && args[0].equalsIgnoreCase("boton") ? List.of("1", "2", "3", "4") : List.of();
        }
    }
}