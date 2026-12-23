package org.enzoland5.enzoland5Plugin;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.messaging.PluginMessageListener;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.bukkit.block.data.BlockData;
import java.util.Comparator;

/** Portales de viaje rapido 100% propios: no usan Multiverse-Portals para nada. */
public class PortalManager implements Listener, PluginMessageListener {


    private record FakeBlock(int dx, int dy, int dz, BlockData data) {}
    private record Template(String id, List<FakeBlock> blocks) {}
    private record Portal(String id, String world, double x, double y, double z, float yaw, int color, String templateId, int rotation) {}

    private static final String CHANNEL_LIST = "enzoland5:portal_list";
    private static final String CHANNEL_TRAVEL = "enzoland5:portal_travel";
    private static final String PERMISSION = "enzoland5.portal.admin";

    private static final double UNLOCK_RADIUS = 5.0;
    private static final long CONSTRUCTION_ANIMATION_TICKS = 60L; // 3 segundos, de punta a punta
    private static final long GLOW_TICKS = 12L;   // cuanto dura el contorno antes de volverse bloque
    private static final int GROW_TICKS = 6;      // cuanto tarda en "crecer" el bloque
    private static final double USE_RADIUS = 2.0;
    private static final double AMBIENT_SOUND_RADIUS = 16.0;
    private static final int DEFAULT_COLOR = 0x33CCFF; // celeste, para diferenciarlo del violeta del nether

    private final Enzoland5Plugin plugin;
    private final File file;
    private final Map<String, Portal> portals = new LinkedHashMap<>();
    private final Map<UUID, Set<String>> unlocked = new HashMap<>();

    /** Clave "uuid:portalId" -> momento (ms) hasta el cual ese portal se esta animando para ese jugador. */
    private final Map<String, Long> animatingUntil = new HashMap<>();

    private final Map<UUID, double[]> captureOrigin = new HashMap<>();
    private final Map<UUID, double[]> capturePos1 = new HashMap<>();
    private final Map<UUID, double[]> capturePos2 = new HashMap<>();
    private final Map<UUID, String> captureWorld = new HashMap<>();
    private final Map<String, Template> templates = new LinkedHashMap<>();

    public PortalManager(Enzoland5Plugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "portals.yml");
        load();
    }

    public void register() {
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL_LIST);
        plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin, CHANNEL_TRAVEL, this);
        plugin.getServer().getCommandMap().register("enzoland5", new PortalCommand());
        plugin.getServer().getPluginManager().registerEvents(this, plugin);

        new BukkitRunnable() {
            @Override public void run() { tickUnlock(); }
        }.runTaskTimer(plugin, 20L, 20L); // una vez por segundo

        new BukkitRunnable() {
            @Override public void run() { tickParticles(); }
        }.runTaskTimer(plugin, 5L, 5L); // varias veces por segundo, para que el brillo se vea animado

        new BukkitRunnable() {
            @Override public void run() { tickRefreshFakeBlocks(); }
        }.runTaskTimer(plugin, 100L, 100L); // cada 5 segundos, para sostener los bloques falsos si el chunk se recarga

        new BukkitRunnable() {
            @Override public void run() { tickAmbientSound(); }
        }.runTaskTimer(plugin, 60L, 90L); // cada ~4.5 s, para que el zumbido sea continuo sin pisarse
    }

    // ------------------------------------------------------------ helpers de animacion
    private String animKey(Player player, Portal p) {
        return player.getUniqueId() + ":" + p.id();
    }

    private boolean isAnimating(Player player, Portal p) {
        String key = animKey(player, p);
        Long until = animatingUntil.get(key);
        if (until == null) return false;
        if (System.currentTimeMillis() < until) return true;
        animatingUntil.remove(key);
        return false;
    }

    // ------------------------------------------------------------ desbloqueo
    private void tickUnlock() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            Set<String> set = unlocked.computeIfAbsent(player.getUniqueId(), k -> new LinkedHashSet<>());
            boolean changed = false;
            for (Portal p : portals.values()) {
                if (set.contains(p.id())) continue;
                if (!p.world().equals(player.getWorld().getName())) continue;
                double dx = p.x() - player.getLocation().getX();
                double dy = p.y() - player.getLocation().getY();
                double dz = p.z() - player.getLocation().getZ();
                if (dx * dx + dy * dy + dz * dz <= UNLOCK_RADIUS * UNLOCK_RADIUS) {
                    set.add(p.id());
                    changed = true;
                    playConstructionAnimation(player, p);
                }
            }
            if (changed) {
                save();
                sendList(player);
            }
        }
    }

    // ------------------------------------------------------------ brillo (particulas, solo a quien lo desbloqueo)
    private void tickParticles() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            Set<String> set = unlocked.get(player.getUniqueId());
            if (set == null || set.isEmpty()) continue;
            for (Portal p : portals.values()) {
                if (!set.contains(p.id())) continue;
                if (!p.world().equals(player.getWorld().getName())) continue;
                if (isAnimating(player, p)) continue; // el portal "se enciende" recien cuando termina la construccion
                double dx = p.x() - player.getLocation().getX();
                double dz = p.z() - player.getLocation().getZ();
                if (dx * dx + dz * dz > 32 * 32) continue; // no gastar particulas en portales lejos de la vista
                spawnSwirl(player, p);
            }
        }
    }

    private void spawnSwirl(Player player, Portal p) {
        Template t = p.templateId() != null ? templates.get(p.templateId()) : null;

        double minDx = -0.3, maxDx = 0.3, minDz = -0.3, maxDz = 0.3, minDy = 0, maxDy = 2.0;
        if (t != null && !t.blocks().isEmpty()) {
            double[] h = templateHorizontalExtent(t, p.rotation());
            double[] v = templateVerticalExtent(t);
            minDx = h[0] + 0.5; maxDx = h[1] + 0.5;
            minDz = h[2] + 0.5; maxDz = h[3] + 0.5;
            minDy = v[0]; maxDy = v[1] + 1.0;
        }

        int r = (p.color() >> 16) & 0xFF, g = (p.color() >> 8) & 0xFF, b = p.color() & 0xFF;
        var dust = new Particle.DustOptions(Color.fromRGB(r, g, b), 1.6f);

        double area = Math.max(1, (maxDx - minDx) * (maxDy - minDy));
        int count = (int) Math.max(8, Math.min(28, area * 1.8));

        for (int i = 0; i < count; i++) {
            double px = p.x() + biasedPoint(minDx, maxDx);
            double py = p.y() + biasedPoint(minDy, maxDy);
            double pz = p.z() + biasedPoint(minDz, maxDz);
            player.spawnParticle(Particle.DUST, px, py, pz, 1, 0, 0, 0, 0, dust);
        }

        // Nucleo: particulas concentradas en el centro (los offsets son dispersion gaussiana)
        Location c = new Location(player.getWorld(),
                p.x() + (minDx + maxDx) / 2, p.y() + (minDy + maxDy) / 2, p.z() + (minDz + maxDz) / 2);
        double sx = Math.max(0.25, (maxDx - minDx) * 0.18);
        double sy = Math.max(0.35, (maxDy - minDy) * 0.22);
        double sz = Math.max(0.25, (maxDz - minDz) * 0.18);
        var coreDust = new Particle.DustOptions(Color.fromRGB(r, g, b), 1.0f);
        player.spawnParticle(Particle.DUST, c, 22, sx, sy, sz, 0, coreDust);
        player.spawnParticle(Particle.END_ROD, c, 3, sx, sy, sz, 0.015);
    }

    /** Promedia 3 numeros al azar en vez de 1: el resultado tiende a juntarse cerca del centro del rango. */
    private double biasedPoint(double min, double max) {
        double avg = (Math.random() + Math.random() + Math.random()) / 3.0;
        return min + avg * (max - min);
    }

    // ------------------------------------------------------------ sonido ambiente del portal encendido
    private void tickAmbientSound() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            Set<String> set = unlocked.get(player.getUniqueId());
            if (set == null || set.isEmpty()) continue;
            for (Portal p : portals.values()) {
                if (!set.contains(p.id()) || p.templateId() == null) continue;
                if (!p.world().equals(player.getWorld().getName())) continue;
                if (isAnimating(player, p)) continue;

                double dx = p.x() - player.getLocation().getX();
                double dy = p.y() - player.getLocation().getY();
                double dz = p.z() - player.getLocation().getZ();
                double dist2 = dx * dx + dy * dy + dz * dz;
                if (dist2 > AMBIENT_SOUND_RADIUS * AMBIENT_SOUND_RADIUS) continue;

                Template t = templates.get(p.templateId());
                World w = Bukkit.getWorld(p.world());
                if (t == null || t.blocks().isEmpty() || w == null) continue;

                float volume = (float) (0.35 + 0.65 * (1.0 - Math.sqrt(dist2) / AMBIENT_SOUND_RADIUS)); // mas fuerte cuanto mas cerca
                float pitch = 0.9f + (float) Math.random() * 0.3f;
                player.playSound(portalCenter(p, w, t), Sound.BLOCK_PORTAL_AMBIENT, SoundCategory.BLOCKS, volume, pitch);
            }
        }
    }

    // ------------------------------------------------------------ bloques falsos
    private void tickRefreshFakeBlocks() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            Set<String> set = unlocked.get(player.getUniqueId());
            if (set == null || set.isEmpty()) continue;
            for (Portal p : portals.values()) {
                if (!set.contains(p.id())) continue;
                if (!p.world().equals(player.getWorld().getName())) continue;
                double dx = p.x() - player.getLocation().getX();
                double dz = p.z() - player.getLocation().getZ();
                if (dx * dx + dz * dz > 32 * 32) continue;
                if (isAnimating(player, p)) continue; // todavia se esta construyendo: no pisar la animacion
                sendFakeBlocks(player, p);
            }
        }
    }

    private void sendFakeBlocks(Player player, Portal p) {
        if (p.templateId() == null) return;
        Template t = templates.get(p.templateId());
        if (t == null) return;
        World world = Bukkit.getWorld(p.world());
        if (world == null) return;

        for (FakeBlock fb : t.blocks()) {
            int[] rotated = rotateOffset(fb.dx(), fb.dz(), p.rotation());
            Location loc = new Location(world, p.x() + rotated[0], p.y() + fb.dy(), p.z() + rotated[1]);
            BlockData data = rotateBlockData(fb.data(), p.rotation());
            try {
                player.sendBlockChange(loc, data);
            } catch (Exception ignored) {}
        }
    }

    private Transformation scaleTransform(float s) {
        float t = (1f - s) / 2f; // mantiene el bloque centrado mientras crece
        return new Transformation(new Vector3f(t, t, t), new AxisAngle4f(),
                new Vector3f(s, s, s), new AxisAngle4f());
    }

    private Location portalCenter(Portal p, World world, Template t) {
        double[] h = templateHorizontalExtent(t, p.rotation());
        double[] v = templateVerticalExtent(t);
        return new Location(world,
                p.x() + (h[0] + h[1]) / 2 + 0.5,
                p.y() + (v[0] + v[1] + 1) / 2,
                p.z() + (h[2] + h[3]) / 2 + 0.5);
    }

    /** Estallido unico en el instante en que el portal termina de encenderse. */
    private void burstCenter(Player player, Portal p, Location c) {
        Color color = Color.fromRGB((p.color() >> 16) & 0xFF, (p.color() >> 8) & 0xFF, p.color() & 0xFF);
        var dust = new Particle.DustOptions(color, 2.0f);
        player.spawnParticle(Particle.DUST, c, 80, 0.6, 0.9, 0.6, 0, dust);
        player.spawnParticle(Particle.END_ROD, c, 40, 0.5, 0.8, 0.5, 0.08);
        try {
            player.spawnParticle(Particle.FLASH, c, 1, 0, 0, 0, 0, color);
        } catch (Exception ignored) {
            // si esta version de Paper no acepta este dato para FLASH, simplemente se omite el destello
        }
    }

    private void playConstructionAnimation(Player player, Portal p) {
        if (p.templateId() == null) return;
        Template t = templates.get(p.templateId());
        if (t == null || t.blocks().isEmpty()) return;
        World world = Bukkit.getWorld(p.world());
        if (world == null) return;

        long totalTicks = CONSTRUCTION_ANIMATION_TICKS + GLOW_TICKS + 20L;
        animatingUntil.put(animKey(player, p), System.currentTimeMillis() + totalTicks * 50L);

        Location center = portalCenter(p, world, t);
        player.playSound(center, Sound.BLOCK_BEACON_ACTIVATE, SoundCategory.BLOCKS, 0.8f, 1.3f);

        // Remate cuando termina de construirse
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!player.isOnline()) return;
            player.playSound(center, Sound.BLOCK_END_PORTAL_SPAWN, SoundCategory.BLOCKS, 0.4f, 1.6f);
            burstCenter(player, p, center);
        }, CONSTRUCTION_ANIMATION_TICKS + GLOW_TICKS);

        List<FakeBlock> ordered = new ArrayList<>(t.blocks());
        ordered.sort(Comparator.comparingInt(FakeBlock::dy)); // de abajo hacia arriba

        int total = ordered.size();
        int r = (p.color() >> 16) & 0xFF, g = (p.color() >> 8) & 0xFF, b = p.color() & 0xFF;
        Color glowColor = Color.fromRGB(r, g, b);
        var dust = new Particle.DustOptions(glowColor, 1.4f);

        for (int i = 0; i < total; i++) {
            FakeBlock fb = ordered.get(i);
            final int idx = i;
            long delay = (long) ((i * (double) CONSTRUCTION_ANIMATION_TICKS) / total);

            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (!player.isOnline()) return;
                int[] rotated = rotateOffset(fb.dx(), fb.dz(), p.rotation());
                Location loc = new Location(world, p.x() + rotated[0], p.y() + fb.dy(), p.z() + rotated[1]);
                BlockData data = rotateBlockData(fb.data(), p.rotation());

                // Display invisible para todos, visible solo para este jugador
                BlockDisplay display = world.spawn(loc, BlockDisplay.class, d -> {
                    d.setVisibleByDefault(false);
                    d.setPersistent(false);
                    d.setBlock(data);
                    d.setGlowing(true);
                    d.setGlowColorOverride(glowColor);
                    d.setTransformation(scaleTransform(0.2f));
                });
                player.showEntity(plugin, display);

                // Un par de ticks despues, animar el crecimiento hasta el tamano final
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    if (!display.isValid()) return;
                    display.setInterpolationDelay(0);
                    display.setInterpolationDuration(GROW_TICKS);
                    display.setTransformation(scaleTransform(1.02f));
                }, 2L);

                // Estallido de particulas
                for (int k = 0; k < 6; k++) {
                    player.spawnParticle(Particle.DUST,
                            loc.getX() + 0.5 + (Math.random() - 0.5) * 0.8,
                            loc.getY() + 0.5 + (Math.random() - 0.5) * 0.8,
                            loc.getZ() + 0.5 + (Math.random() - 0.5) * 0.8,
                            1, 0, 0, 0, 0, dust);
                }
                player.spawnParticle(Particle.END_ROD, loc.getX() + 0.5, loc.getY() + 0.5, loc.getZ() + 0.5,
                        2, 0.25, 0.25, 0.25, 0.01);

                // Campanita que sube de tono a medida que avanza la construccion
                if (idx % 3 == 0) { // una cada 3 bloques, para no saturar
                    float pitch = 0.6f + 1.4f * ((float) idx / total);
                    player.playSound(loc, Sound.BLOCK_AMETHYST_BLOCK_CHIME, SoundCategory.BLOCKS, 0.6f, pitch);
                }

                // Pasado el brillo: bloque falso real + se borra el display
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    if (player.isOnline()) {
                        try { player.sendBlockChange(loc, data); } catch (Exception ignored) {}
                    }
                    display.remove(); // se borra siempre, aunque el jugador se haya desconectado
                }, GLOW_TICKS);
            }, delay);
        }
    }

    private int[] rotateOffset(int dx, int dz, int degrees) {
        return switch (degrees) {
            case 90 -> new int[]{-dz, dx};
            case 180 -> new int[]{-dx, -dz};
            case 270 -> new int[]{dz, -dx};
            default -> new int[]{dx, dz};
        };
    }

    private double[] templateHorizontalExtent(Template t, int rotation) {
        int minDx = 0, maxDx = 0, minDz = 0, maxDz = 0;
        boolean first = true;
        for (FakeBlock fb : t.blocks()) {
            int[] r = rotateOffset(fb.dx(), fb.dz(), rotation);
            if (first) { minDx = maxDx = r[0]; minDz = maxDz = r[1]; first = false; }
            else {
                minDx = Math.min(minDx, r[0]); maxDx = Math.max(maxDx, r[0]);
                minDz = Math.min(minDz, r[1]); maxDz = Math.max(maxDz, r[1]);
            }
        }
        return new double[]{minDx, maxDx, minDz, maxDz};
    }

    private double[] templateVerticalExtent(Template t) {
        int minDy = 0, maxDy = 0;
        boolean first = true;
        for (FakeBlock fb : t.blocks()) {
            if (first) { minDy = maxDy = fb.dy(); first = false; }
            else { minDy = Math.min(minDy, fb.dy()); maxDy = Math.max(maxDy, fb.dy()); }
        }
        return new double[]{minDy, maxDy};
    }

    private BlockData rotateBlockData(BlockData original, int degrees) {
        if (degrees == 0) return original;
        BlockData data = original.clone();

        if (data instanceof org.bukkit.block.data.Directional directional) {
            org.bukkit.block.BlockFace face = directional.getFacing();
            org.bukkit.block.BlockFace rotated = rotateHorizontalFace(face, degrees);
            if (directional.getFaces().contains(rotated)) directional.setFacing(rotated);
        }
        if (data instanceof org.bukkit.block.data.Orientable orientable && (degrees == 90 || degrees == 270)) {
            var axis = orientable.getAxis();
            if (axis == org.bukkit.Axis.X) orientable.setAxis(org.bukkit.Axis.Z);
            else if (axis == org.bukkit.Axis.Z) orientable.setAxis(org.bukkit.Axis.X);
        }
        if (data instanceof org.bukkit.block.data.Rotatable rotatable) {
            org.bukkit.block.BlockFace rotated = rotateHorizontalFace(rotatable.getRotation(), degrees);
            rotatable.setRotation(rotated);
        }
        return data;
    }

    private org.bukkit.block.BlockFace rotateHorizontalFace(org.bukkit.block.BlockFace face, int degrees) {
        org.bukkit.block.BlockFace[] order = {
                org.bukkit.block.BlockFace.NORTH, org.bukkit.block.BlockFace.EAST,
                org.bukkit.block.BlockFace.SOUTH, org.bukkit.block.BlockFace.WEST
        };
        int idx = -1;
        for (int i = 0; i < order.length; i++) if (order[i] == face) idx = i;
        if (idx == -1) return face; // UP, DOWN, etc. no rotan en horizontal
        int steps = degrees / 90;
        return order[(idx + steps) % 4];
    }

    // ------------------------------------------------------------ viaje
    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!channel.equals(CHANNEL_TRAVEL)) return;
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(message));
            String sourceId = readString(in);
            String destId = readString(in);
            travel(player, sourceId, destId);
        } catch (IOException e) {
            plugin.getLogger().warning("Mensaje portal_travel invalido: " + e.getMessage());
        }
    }

    private void travel(Player player, String sourceId, String destId) {
        Set<String> set = unlocked.getOrDefault(player.getUniqueId(), Set.of());
        Portal source = portals.get(sourceId);
        Portal dest = portals.get(destId);
        if (source == null || dest == null) return;
        if (!set.contains(sourceId) || !set.contains(destId)) return;
        if (!source.world().equals(player.getWorld().getName())) return;

        double dx = source.x() - player.getLocation().getX();
        double dz = source.z() - player.getLocation().getZ();
        if (dx * dx + dz * dz > USE_RADIUS * USE_RADIUS) return; // tenes que seguir parado cerca del portal de origen

        World destWorld = Bukkit.getWorld(dest.world());
        if (destWorld == null) return;
        player.teleport(new Location(destWorld, dest.x() + 0.5, dest.y(), dest.z() + 0.5, dest.yaw(), 0));
    }

    // ------------------------------------------------------------ red
    private void sendList(Player player) {
        Set<String> set = unlocked.getOrDefault(player.getUniqueId(), Set.of());
        StringBuilder sb = new StringBuilder();
        for (Portal p : portals.values()) {
            if (sb.length() > 0) sb.append(';');
            sb.append(p.id()).append(':').append(p.world()).append(':')
                    .append(p.x()).append(':').append(p.y()).append(':').append(p.z()).append(':')
                    .append(p.yaw()).append(':').append(set.contains(p.id()) ? 1 : 0);
        }
        var out = new ByteArrayOutputStream();
        writeString(out, sb.toString());
        player.sendPluginMessage(plugin, CHANNEL_LIST, out.toByteArray());
    }

    private void broadcastList() {
        for (Player p : Bukkit.getOnlinePlayers()) sendList(p);
    }

    public void onClientReady(Player player) {
        sendList(player);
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

    // ------------------------------------------------------------ persistencia
    private void load() {
        if (!file.exists()) return;
        YamlConfiguration data = YamlConfiguration.loadConfiguration(file);
        for (String key : data.getKeys(false)) {
            if (key.equals("players") || key.equals("templates")) continue;
            portals.put(key, new Portal(key,
                    data.getString(key + ".world"),
                    data.getDouble(key + ".x"), data.getDouble(key + ".y"), data.getDouble(key + ".z"),
                    (float) data.getDouble(key + ".yaw"),
                    data.getInt(key + ".color", DEFAULT_COLOR),
                    data.getString(key + ".template", null),
                    data.getInt(key + ".rotation", 0)));
        }
        if (data.isConfigurationSection("players")) {
            for (String uuidStr : data.getConfigurationSection("players").getKeys(false)) {
                try {
                    UUID uuid = UUID.fromString(uuidStr);
                    unlocked.put(uuid, new LinkedHashSet<>(data.getStringList("players." + uuidStr)));
                } catch (IllegalArgumentException ignored) {}
            }
        }
        if (data.isConfigurationSection("templates")) {
            for (String tid : data.getConfigurationSection("templates").getKeys(false)) {
                List<FakeBlock> blocks = new ArrayList<>();
                for (String line : data.getStringList("templates." + tid)) {
                    String[] f = line.split(",", 4);
                    if (f.length != 4) continue;
                    try {
                        blocks.add(new FakeBlock(Integer.parseInt(f[0]), Integer.parseInt(f[1]), Integer.parseInt(f[2]),
                                Bukkit.createBlockData(f[3])));
                    } catch (Exception ignored) {}
                }
                templates.put(tid, new Template(tid, blocks));
            }
        }
    }

    private void save() {
        YamlConfiguration data = new YamlConfiguration();
        for (Portal p : portals.values()) {
            data.set(p.id() + ".world", p.world());
            data.set(p.id() + ".x", p.x());
            data.set(p.id() + ".y", p.y());
            data.set(p.id() + ".z", p.z());
            data.set(p.id() + ".yaw", p.yaw());
            data.set(p.id() + ".color", p.color());
            data.set(p.id() + ".template", p.templateId());
            data.set(p.id() + ".rotation", p.rotation());
        }
        for (Template t : templates.values()) {
            List<String> lines = new ArrayList<>();
            for (FakeBlock fb : t.blocks()) {
                lines.add(fb.dx() + "," + fb.dy() + "," + fb.dz() + "," + fb.data().getAsString());
            }
            data.set("templates." + t.id(), lines);
        }
        for (Map.Entry<UUID, Set<String>> e : unlocked.entrySet()) {
            data.set("players." + e.getKey(), new ArrayList<>(e.getValue()));
        }
        try {
            plugin.getDataFolder().mkdirs();
            data.save(file);
        } catch (IOException e) {
            plugin.getLogger().warning("No se pudo guardar portals.yml: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------ comando
    private class PortalCommand extends Command {

        PortalCommand() {
            super("portal");
            setDescription("Define portales de viaje rapido propios");
            setUsage("/portal save <id> [x y z] [yaw]  |  /portal captureorigin|capturepos1|capturepos2  |  /portal capture <id>  |  /portal remove <id>  |  /portal color <id> <r> <g> <b>  |  /portal list");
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
                if (portals.isEmpty()) {
                    sender.sendMessage(Component.text("No hay portales definidos.", NamedTextColor.YELLOW));
                } else {
                    for (Portal p : portals.values()) {
                        sender.sendMessage(Component.text(p.id() + " en " + p.world() + " ("
                                + (int) p.x() + "," + (int) p.y() + "," + (int) p.z() + ")", NamedTextColor.GRAY));
                    }
                }
                return true;
            }

            if (args[0].equalsIgnoreCase("remove")) {
                if (args.length != 2) {
                    sender.sendMessage(Component.text("Uso: /portal remove <id>", NamedTextColor.RED));
                    return true;
                }
                boolean ok = portals.remove(args[1]) != null;
                if (ok) { save(); broadcastList(); }
                sender.sendMessage(ok
                        ? Component.text("Portal " + args[1] + " eliminado.", NamedTextColor.GREEN)
                        : Component.text("No existe ese portal: " + args[1], NamedTextColor.RED));
                return true;
            }

            if (args[0].equalsIgnoreCase("color")) {
                if (args.length != 5) {
                    sender.sendMessage(Component.text("Uso: /portal color <id> <r> <g> <b>", NamedTextColor.RED));
                    return true;
                }
                Portal old = portals.get(args[1]);
                if (old == null) {
                    sender.sendMessage(Component.text("No existe ese portal: " + args[1], NamedTextColor.RED));
                    return true;
                }
                try {
                    int r = Integer.parseInt(args[2]), g = Integer.parseInt(args[3]), b = Integer.parseInt(args[4]);
                    int color = (r << 16) | (g << 8) | b;
                    portals.put(old.id(), new Portal(old.id(), old.world(), old.x(), old.y(), old.z(), old.yaw(), color, old.templateId(), old.rotation()));
                    save();
                    sender.sendMessage(Component.text("Color actualizado para " + old.id(), NamedTextColor.GREEN));
                } catch (NumberFormatException e) {
                    sender.sendMessage(Component.text("Los valores de color van de 0 a 255.", NamedTextColor.RED));
                }
                return true;
            }

            if (args[0].equalsIgnoreCase("captureorigin") || args[0].equalsIgnoreCase("capturepos1") || args[0].equalsIgnoreCase("capturepos2")) {
                if (!(sender instanceof Player p)) {
                    sender.sendMessage(Component.text("Este comando lo tiene que ejecutar un jugador.", NamedTextColor.RED));
                    return true;
                }
                double[] pos = {p.getLocation().getX(), p.getLocation().getY(), p.getLocation().getZ()};
                if (args[0].equalsIgnoreCase("captureorigin")) captureOrigin.put(p.getUniqueId(), pos);
                else if (args[0].equalsIgnoreCase("capturepos1")) capturePos1.put(p.getUniqueId(), pos);
                else capturePos2.put(p.getUniqueId(), pos);
                captureWorld.put(p.getUniqueId(), p.getWorld().getName());
                sender.sendMessage(Component.text(args[0] + " marcado en ("
                        + (int) pos[0] + ", " + (int) pos[1] + ", " + (int) pos[2] + ")", NamedTextColor.GREEN));
                return true;
            }

            if (args[0].equalsIgnoreCase("capturetemplate")) {
                if (args.length != 2) {
                    sender.sendMessage(Component.text("Uso: /portal capturetemplate <nombre>", NamedTextColor.RED));
                    return true;
                }
                if (!(sender instanceof Player p)) {
                    sender.sendMessage(Component.text("Este comando lo tiene que ejecutar un jugador.", NamedTextColor.RED));
                    return true;
                }
                UUID uid = p.getUniqueId();
                double[] origin = captureOrigin.get(uid), c1 = capturePos1.get(uid), c2 = capturePos2.get(uid);
                String world = captureWorld.get(uid);
                if (origin == null || c1 == null || c2 == null) {
                    sender.sendMessage(Component.text("Primero marca /portal captureorigin, capturepos1 y capturepos2.", NamedTextColor.RED));
                    return true;
                }
                World w = Bukkit.getWorld(world);
                if (w == null) {
                    sender.sendMessage(Component.text("Ese mundo no esta cargado.", NamedTextColor.RED));
                    return true;
                }

                int minX = (int) Math.floor(Math.min(c1[0], c2[0]));
                int minY = (int) Math.floor(Math.min(c1[1], c2[1]));
                int minZ = (int) Math.floor(Math.min(c1[2], c2[2]));
                int maxX = (int) Math.floor(Math.max(c1[0], c2[0]));
                int maxY = (int) Math.floor(Math.max(c1[1], c2[1]));
                int maxZ = (int) Math.floor(Math.max(c1[2], c2[2]));
                int ox = (int) Math.floor(origin[0]), oy = (int) Math.floor(origin[1]), oz = (int) Math.floor(origin[2]);

                List<FakeBlock> blocks = new ArrayList<>();
                for (int x = minX; x <= maxX; x++) {
                    for (int y = minY; y <= maxY; y++) {
                        for (int z = minZ; z <= maxZ; z++) {
                            var block = w.getBlockAt(x, y, z);
                            if (block.getType().isAir()) continue;
                            blocks.add(new FakeBlock(x - ox, y - oy, z - oz, block.getBlockData()));
                        }
                    }
                }

                templates.put(args[1], new Template(args[1], blocks));
                save();
                sender.sendMessage(Component.text("Plantilla " + args[1] + " guardada con " + blocks.size() + " bloques.", NamedTextColor.GREEN));
                return true;
            }

            if (args[0].equalsIgnoreCase("template")) {
                if (args.length != 3 && args.length != 4) {
                    sender.sendMessage(Component.text("Uso: /portal template <id> <plantilla> [rotacion: 0|90|180|270]", NamedTextColor.RED));
                    return true;
                }
                Portal old = portals.get(args[1]);
                if (old == null) {
                    sender.sendMessage(Component.text("No existe ese portal: " + args[1], NamedTextColor.RED));
                    return true;
                }
                if (!templates.containsKey(args[2])) {
                    sender.sendMessage(Component.text("No existe esa plantilla: " + args[2]
                            + " (validas: " + String.join(", ", templates.keySet()) + ")", NamedTextColor.RED));
                    return true;
                }
                int rotation = 0;
                if (args.length == 4) {
                    try {
                        rotation = Integer.parseInt(args[3]);
                        if (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270) {
                            sender.sendMessage(Component.text("La rotacion tiene que ser 0, 90, 180 o 270.", NamedTextColor.RED));
                            return true;
                        }
                    } catch (NumberFormatException e) {
                        sender.sendMessage(Component.text("Rotacion invalida.", NamedTextColor.RED));
                        return true;
                    }
                }
                portals.put(old.id(), new Portal(old.id(), old.world(), old.x(), old.y(), old.z(), old.yaw(), old.color(), args[2], rotation));
                save();
                sender.sendMessage(Component.text("Portal " + old.id() + " ahora usa la plantilla " + args[2]
                        + " con rotacion " + rotation + "°", NamedTextColor.GREEN));
                return true;
            }

            if (args[0].equalsIgnoreCase("save")) {
                if (args.length != 2 && args.length != 5 && args.length != 6) {
                    sender.sendMessage(Component.text("Uso: /portal save <id> [x y z] [yaw]", NamedTextColor.RED));
                    return true;
                }
                String id = args[1];
                String world; double x, y, z; float yaw;

                if (args.length == 2) {
                    if (!(sender instanceof Player p)) {
                        sender.sendMessage(Component.text("Desde la consola hay que dar coordenadas.", NamedTextColor.RED));
                        return true;
                    }
                    world = p.getWorld().getName();
                    x = p.getLocation().getX(); y = p.getLocation().getY(); z = p.getLocation().getZ();
                    yaw = p.getLocation().getYaw();
                } else {
                    world = (sender instanceof Player p) ? p.getWorld().getName() : Bukkit.getWorlds().get(0).getName();
                    try {
                        x = Double.parseDouble(args[2]);
                        y = Double.parseDouble(args[3]);
                        z = Double.parseDouble(args[4]);
                        yaw = args.length == 6 ? Float.parseFloat(args[5]) : 0f;
                    } catch (NumberFormatException e) {
                        sender.sendMessage(Component.text("Coordenadas invalidas.", NamedTextColor.RED));
                        return true;
                    }
                }

                int color = portals.containsKey(id) ? portals.get(id).color() : DEFAULT_COLOR;
                String existingTemplate = portals.containsKey(id) ? portals.get(id).templateId() : null;
                int existingRotation = portals.containsKey(id) ? portals.get(id).rotation() : 0;
                portals.put(id, new Portal(id, world, x, y, z, yaw, color, existingTemplate, existingRotation));
                save();
                broadcastList();
                sender.sendMessage(Component.text("Portal " + id + " guardado.", NamedTextColor.GREEN));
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
            if (args.length == 1) options.addAll(List.of("save", "remove", "color", "captureorigin", "capturepos1", "capturepos2", "capture", "template", "capturetemplate", "list"));
            else if (args.length == 2 && (args[0].equalsIgnoreCase("remove") || args[0].equalsIgnoreCase("color")
                    || args[0].equalsIgnoreCase("capture") || args[0].equalsIgnoreCase("template"))) options.addAll(portals.keySet());
            options.removeIf(o -> !o.toLowerCase().startsWith(last));
            return options;
        }
    }
}