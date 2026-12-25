package org.enzoland5.enzoland5Plugin;

import io.papermc.paper.entity.TeleportFlag;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Input;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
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

    private static final double MAX_SPEED = 0.2;       // bloques por tick (coincide con el giro de las ruedas)
    private static final double ACCEL = 0.006;
    private static final double FRICTION = 0.004;      // al soltar W
    private static final double BRAKE = 0.015;         // con S (no hay marcha atras)
    private static final float TURN_SPEED = 3.0f;      // grados por tick
    private static final double SEAT_Y = 0.0;          // subir o bajar a los sentados
    private static final String CHANNEL = "enzoland5:carts";
    private static final String PERMISSION = "enzoland5.carreta.admin";

    /** Posiciones en pixeles del modelo: x = derecha, z negativo = adelante. El asiento 0 es el conductor. */
    private enum Kind {
        GRANDE("carreta_grande", -88, new double[][]{
                {0, 23.6, -46},
                {17, 21.6, -32}, {17, 21.6, -15}, {17, 21.6, 2}, {17, 21.6, 19}, {17, 21.6, 36},
                {-17, 21.6, -23.5}, {-17, 21.6, -6.5}, {-17, 21.6, 10.5}, {-17, 21.6, 27.5}}),
        CHICA("carreta_chica", -60, new double[][]{{0, 23.6, -18}, {14, 21.6, 3}, {-14, 21.6, 3}});

        final String model;
        final double horseZ;
        final double[][] seats;

        Kind(String model, double horseZ, double[][] seats) {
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

    public CartManager(Enzoland5Plugin plugin) {
        this.plugin = plugin;
        this.key = new NamespacedKey(plugin, "carreta");
        this.file = new File(plugin.getDataFolder(), "carts.yml");
    }

    public void register() {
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
            if (cart.body == null || !cart.body.isValid()) {
                if (world.isChunkLoaded((int) cart.x >> 4, (int) cart.z >> 4)) spawn(cart, world);
                continue;
            }
            drive(cart, world);
        }
        if (ticks % 5 == 0) broadcast();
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
                cart.y += Math.max(-0.25, Math.min(0.25, ground - cart.y));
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
            move(cart.clicks.get(i), at(cart, world, s[0], s[1], s[2], yaw));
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
            Location loc = at(cart, world, s[0], s[1], s[2], seatYaw(cart, i));
            cart.seats.add(marker(world, loc, true));
            cart.clicks.add(world.spawn(loc, Interaction.class, in -> {
                tag(in);
                in.setInteractionWidth(0.7f);
                in.setInteractionHeight(0.6f);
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
        place(cart, world);
    }

    private void despawn(Cart cart) {
        if (cart.body != null) cart.body.remove();
        cart.body = null;
        cart.seats.forEach(Entity::remove);
        cart.clicks.forEach(Entity::remove);
        cart.horses.forEach(Entity::remove);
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
            int seat = cart.clicks.indexOf(event.getRightClicked());
            if (seat >= 0 && cart.seats.get(seat).getPassengers().isEmpty()) {
                cart.seats.get(seat).addPassenger(player);
                broadcast();
                return;
            }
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
        });
        try {
            data.save(file);
        } catch (IOException e) {
            plugin.getLogger().warning("No se pudo guardar carts.yml: " + e.getMessage());
        }
    }

    private class CartCommand extends Command {
        CartCommand() {
            super("carreta");
            setUsage("/carreta <grande|chica|quitar>");
            setPermission(PERMISSION); // solo operadores
        }

        @Override
        public boolean execute(CommandSender sender, String label, String[] args) {
            if (!testPermission(sender) || !(sender instanceof Player player)) return true;
            String sub = args.length == 1 ? args[0].toLowerCase(Locale.ROOT) : "";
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
                spawn(cart, loc.getWorld());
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
            return args.length == 1 ? List.of("grande", "chica", "quitar") : List.of();
        }
    }
}
