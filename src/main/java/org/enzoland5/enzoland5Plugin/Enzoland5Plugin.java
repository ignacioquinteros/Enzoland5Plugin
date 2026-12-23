package org.enzoland5.enzoland5Plugin;

import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.PluginMessageListener;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.util.Vector;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;


public class Enzoland5Plugin extends JavaPlugin implements PluginMessageListener, Listener {

    private static final int DASH_MOVEMENT_TICKS = 5;
    private static final int DASH_INVULN_TICKS = 10;
    private static final double DASH_SPEED = 0.4;
    private static final long DASH_COOLDOWN_MS = 1500;

    private static final int PARRY_WINDOW_TICKS = 5;
    private static final int PARRY_MOVEMENT_LOCK_TICKS = 13;
    private static final long PARRY_COOLDOWN_MS = 800;
    private static final int STAGGER_DURATION_TICKS = 20;

    // --- Combo de ataque (valores placeholder, pendiente de calibrar) ---
    private static final Map<String, Double> ATTACK_DAMAGE = Map.of(
            "attack_sword_1", 4.0, "attack_sword_2", 4.0, "attack_sword_3", 7.0,
            "attack_axe_1", 5.0, "attack_axe_2", 5.0, "attack_axe_3", 9.0
    );
    private static final long ATTACK_MIN_INTERVAL_MS = 300; // resguardo anti-spam básico
    // Un poco mas que el ATTACK_RANGE del cliente (4.0), para tolerar
    // latencia entre el click y que este mensaje llegue al servidor.
    private static final double ATTACK_VALIDATION_RANGE = 6.0;

    private final Map<UUID, Long> dashInvulnerableUntilTick = new HashMap<>();
    private final Map<UUID, Long> lastDashTimestamp = new HashMap<>();

    private final Map<UUID, Long> parryWindowUntilTick = new HashMap<>();
    private final Map<UUID, Long> parryMovementLockUntilTick = new HashMap<>();
    private final Map<UUID, Long> lastParryTimestamp = new HashMap<>();

    private final Map<UUID, Long> lastAttackTimestamp = new HashMap<>();

    private final java.util.Set<UUID> suppressCancelForEntity = new java.util.HashSet<>();

    private BestiaryManager bestiary;

    private CodexManager codex;

    private PickupManager pickup;

    private ZoneManager zones;

    private PlayerPositionBroadcaster positions;

    private PortalManager portals2;

    private NpcManager npcs;

    private DialogueManager dialogues;

    private CinematicManager cinematics;

    private RouteManager routes;

    @Override
    public void onEnable() {
        getServer().getMessenger().registerIncomingPluginChannel(this, "enzoland5:test", this);
        getServer().getMessenger().registerIncomingPluginChannel(this, "enzoland5:player_action", this);
        // Este es para ENVIAR mensajes a los clientes (broadcast de acciones).
        getServer().getMessenger().registerOutgoingPluginChannel(this, "enzoland5:player_action_broadcast");
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getPluginManager().registerEvents(new FixedLoadoutListener(this), this);
        getServer().getMessenger().registerOutgoingPluginChannel(this, "enzoland5:impact_feedback");
        bestiary = new BestiaryManager(this);
        bestiary.register();
        codex = new CodexManager(this);
        codex.register();
        pickup = new PickupManager(this);
        pickup.register();
        zones = new ZoneManager(this);
        zones.register();
        portals2 = new PortalManager(this);
        portals2.register();
        positions = new PlayerPositionBroadcaster(this);
        positions.register();
        npcs = new NpcManager(this);
        npcs.register();
        dialogues = new DialogueManager(this);
        dialogues.register();
        cinematics = new CinematicManager(this);
        cinematics.register();
        routes = new RouteManager(this);
        routes.register();
        if (getServer().getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            new EnzoPlaceholders(this).register();
            getLogger().info("Placeholders de Enzoland registrados.");
        }
        getLogger().info("Canales de red y eventos registrados.");
    }

    @Override
    public void onDisable() {
        if (routes != null) routes.shutdown();
    }

    public BestiaryManager getBestiary() {   // <-- agregalo acá
        return bestiary;
    }

    public CodexManager getCodex() {
        return codex;
    }

    public PickupManager getPickup() {
        return pickup;
    }

    public ZoneManager getZones() {
        return zones;
    }

    public PortalManager getPortals() {
        return portals2;
    }

    public NpcManager getNpcs() {
        return npcs;
    }

    public DialogueManager getDialogues() {
        return dialogues;
    }

    public CinematicManager getCinematics() {
        return cinematics;
    }

    // Hace que un NPC reproduzca una animación en todos los clientes (la misma vía que dash y parry).
    public void broadcastNpcAnimation(UUID entityUuid, String action) {
        byte[] data = construirMensajeBroadcast(entityUuid.toString(), action);
        for (Player p : getServer().getOnlinePlayers()) {
            p.sendPluginMessage(this, "enzoland5:player_action_broadcast", data);
        }
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(message));

            if (channel.equals("enzoland5:test")) {
                String texto = leerStringDeMinecraft(in);
                getServer().broadcastMessage("[Enzoland5] Mensaje del mod de " + player.getName() + ": " + texto);

            } else if (channel.equals("enzoland5:player_action")) {
                String action = leerStringDeMinecraft(in);
                String targetUuid = leerStringDeMinecraft(in);
                handlePlayerAction(player, action, targetUuid);
            }
        } catch (IOException e) {
            getLogger().warning("Error leyendo un mensaje del mod: " + e.getMessage());
        }
    }

    private void handlePlayerAction(Player player, String action, String targetUuid) {
        if (action.equals("client_ready")) {
            getLogger().info("Cliente listo: " + player.getName() + " -> enviando zonas, terreno, pickups y portales");
            zones.onClientReady(player);
            pickup.onClientReady(player);
            portals2.onClientReady(player);
            npcs.onClientReady(player);
            return;
        }
        if (action.equals("npc_interact")) {
            npcs.handleInteract(player, targetUuid); // acá "targetUuid" lleva el id del NPC
            return;
        }
        if (action.equals("book_open") || action.equals("book_close")) {
            broadcastActionToOthers(player, action);
            return;
        }

        if (dialogues != null && dialogues.isInDialogue(player)) {
            return; // durante un dialogo no hay dash, parry ni ataques
        }

        if ((dialogues != null && dialogues.isInDialogue(player))
                || (cinematics != null && cinematics.isWatching(player))) {
            return;
        }

        // Ni el dash, ni el parry, ni los ataques se pueden hacer en el aire (saltando).
        if (!player.isOnGround()) {
            return;
        }

        if (action.equals("dash_left") || action.equals("dash_right")) {
            // El dash sí se permite agachado.
            UUID playerId = player.getUniqueId();
            long now = System.currentTimeMillis();
            Long lastDash = lastDashTimestamp.get(playerId);

            if (lastDash != null && (now - lastDash) < DASH_COOLDOWN_MS) {
                return;
            }

            lastDashTimestamp.put(playerId, now);
            applyDash(player, action.equals("dash_left") ? 1 : -1);
            broadcastActionToOthers(player, action);

        } else if (action.equals("parry")) {
            if (player.isSneaking()) {
                return;
            }

            UUID playerId = player.getUniqueId();
            long now = System.currentTimeMillis();
            Long lastParry = lastParryTimestamp.get(playerId);

            if (lastParry != null && (now - lastParry) < PARRY_COOLDOWN_MS) {
                return;
            }

            lastParryTimestamp.put(playerId, now);
            applyParry(player);
            broadcastActionToOthers(player, action);

        } else if (action.startsWith("attack_")) {
            if (player.isSneaking()) {
                return;
            }
            handleAttack(player, action, targetUuid);
        }
    }

    private void handleAttack(Player player, String action, String targetUuidString) {
        Double damage = ATTACK_DAMAGE.get(action);
        if (damage == null) {
            return; // acción de ataque desconocida, se ignora
        }

        UUID playerId = player.getUniqueId();
        long now = System.currentTimeMillis();
        Long lastAttack = lastAttackTimestamp.get(playerId);
        if (lastAttack != null && (now - lastAttack) < ATTACK_MIN_INTERVAL_MS) {
            return;
        }
        lastAttackTimestamp.put(playerId, now);

        boolean heavyHit = action.endsWith("_3");
        applyAttackPush(player, heavyHit ? 0.18 : 0.1, heavyHit ? 3 : 2);
        broadcastActionToOthers(player, action);

        if (targetUuidString == null || targetUuidString.isEmpty()) {
            return; // el golpe no conecto con nada, segun el raycast del cliente
        }

        for (String uuidPart : targetUuidString.split(",")) {
            applyDirectAttackDamage(player, uuidPart, damage);
        }
    }

    // Aplica el daño directo a la entidad que el cliente indicó (via su
    // propio raycast desde la cámara), en vez de depender de que Minecraft
    // detecte el golpe por su cuenta.
    private void applyDirectAttackDamage(Player player, String targetUuidString, double damage) {
        UUID targetUuid;
        try {
            targetUuid = UUID.fromString(targetUuidString);
        } catch (IllegalArgumentException e) {
            return;
        }

        Entity targetEntity = getServer().getEntity(targetUuid);
        if (!(targetEntity instanceof LivingEntity target) || !target.isValid() || target.isDead()) {
            return;
        }

        if (target.getLocation().distanceSquared(player.getLocation()) > ATTACK_VALIDATION_RANGE * ATTACK_VALIDATION_RANGE) {
            return;
        }

        suppressCancelForEntity.add(target.getUniqueId());
        try {
            target.damage(damage, player);
        } finally {
            suppressCancelForEntity.remove(target.getUniqueId());
        }
    }

    private void applyAttackPush(Player player, double pushSpeed, int ticks) {
        double yawRad = Math.toRadians(player.getLocation().getYaw());
        double forwardX = -Math.sin(yawRad);
        double forwardZ = Math.cos(yawRad);

        Vector pushDirection = new Vector(forwardX, 0, forwardZ).multiply(pushSpeed);

        for (int i = 0; i < ticks; i++) {
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (player.isOnline()) {
                    player.setVelocity(player.getVelocity().add(pushDirection));
                }
            }, i);
        }
    }

    // Le avisa a TODOS los jugadores conectados, MENOS al que hizo la
    // acción (él ya la ve reflejada localmente, no hace falta avisarle
    // de sí mismo).
    private void broadcastActionToOthers(Player sender, String action) {
        byte[] data = construirMensajeBroadcast(sender.getUniqueId().toString(), action);

        for (Player otherPlayer : getServer().getOnlinePlayers()) {
            if (!otherPlayer.getUniqueId().equals(sender.getUniqueId())) {
                otherPlayer.sendPluginMessage(this, "enzoland5:player_action_broadcast", data);
            }
        }
    }

    private void sendImpactFeedback(Player target, String impactType) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        escribirStringDeMinecraft(out, impactType);
        target.sendPluginMessage(this, "enzoland5:impact_feedback", out.toByteArray());
    }

    private void applyDash(Player player, int sideMultiplier) {
        double yawRad = Math.toRadians(player.getLocation().getYaw());
        double rightX = Math.cos(yawRad);
        double rightZ = Math.sin(yawRad);

        Vector pushDirection = new Vector(rightX * sideMultiplier, 0, rightZ * sideMultiplier)
                .normalize()
                .multiply(DASH_SPEED);

        UUID playerId = player.getUniqueId();
        long currentTick = Bukkit.getCurrentTick();

        dashInvulnerableUntilTick.put(playerId, currentTick + DASH_INVULN_TICKS);

        for (int i = 0; i < DASH_MOVEMENT_TICKS; i++) {
            final int delay = i;
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (player.isOnline()) {
                    player.setVelocity(pushDirection);
                }
            }, delay);
        }
    }

    private void applyParry(Player player) {
        UUID playerId = player.getUniqueId();
        long currentTick = Bukkit.getCurrentTick();

        parryWindowUntilTick.put(playerId, currentTick + PARRY_WINDOW_TICKS);
        parryMovementLockUntilTick.put(playerId, currentTick + PARRY_MOVEMENT_LOCK_TICKS);
    }

    @EventHandler
    public void onEntityDamage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player player)) {
            return;
        }

        Long invulnerableUntil = dashInvulnerableUntilTick.get(player.getUniqueId());
        if (invulnerableUntil != null && Bukkit.getCurrentTick() < invulnerableUntil) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onEntityDamageByEntity(EntityDamageByEntityEvent event) {
        if (event.getEntity() instanceof Player player) {
            Long parryUntil = parryWindowUntilTick.get(player.getUniqueId());
            if (parryUntil != null && Bukkit.getCurrentTick() < parryUntil) {
                event.setCancelled(true);

                Entity damager = event.getDamager();
                if (damager instanceof LivingEntity livingDamager) {
                    livingDamager.addPotionEffect(new PotionEffect(
                            PotionEffectType.SLOWNESS, STAGGER_DURATION_TICKS, 8));
                }
                player.getWorld().playSound(player.getLocation(), Sound.BLOCK_BELL_USE, 2.5f, 0.8f);
                sendImpactFeedback(player, "parry");
                return;
            }
        }

        // El daño real del combo de ataque ahora se aplica directo en
        // applyDirectAttackDamage(), usando el raycast propio del cliente
        // en vez de la deteccion de golpe vanilla — cancelamos el golpe
        // automatico de Minecraft para no duplicar el daño.
        if (event.getDamager() instanceof Player && !suppressCancelForEntity.contains(event.getEntity().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onPlayerQuit(org.bukkit.event.player.PlayerQuitEvent event) {
        broadcastActionToOthers(event.getPlayer(), "book_close");
    }

    @EventHandler
    public void onPlayerMove(PlayerMoveEvent event) {
        Player player = event.getPlayer();
        Long lockedUntil = parryMovementLockUntilTick.get(player.getUniqueId());

        if (lockedUntil == null || Bukkit.getCurrentTick() >= lockedUntil) {
            return;
        }

        if (event.getFrom().getX() != event.getTo().getX()
                || event.getFrom().getZ() != event.getTo().getZ()) {
            event.setTo(event.getFrom().setDirection(event.getTo().getDirection()));
        }
    }

    // --- Lectura de mensajes que llegan ---
    private String leerStringDeMinecraft(DataInputStream in) throws IOException {
        int length = leerVarInt(in);
        byte[] strBytes = new byte[length];
        in.readFully(strBytes);
        return new String(strBytes, StandardCharsets.UTF_8);
    }

    private int leerVarInt(DataInputStream in) throws IOException {
        int value = 0;
        int position = 0;
        byte currentByte;
        while (true) {
            currentByte = in.readByte();
            value |= (currentByte & 0x7F) << position;
            if ((currentByte & 0x80) == 0) break;
            position += 7;
        }
        return value;
    }

    // --- Escritura de mensajes para mandar (formato inverso al de
    // arriba). El broadcast lleva DOS strings seguidos: el UUID y la acción,
    // en ese orden (tiene que coincidir con el STREAM_CODEC del payload
    // del lado del mod).
    private byte[] construirMensajeBroadcast(String playerUuid, String action) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        escribirStringDeMinecraft(out, playerUuid);
        escribirStringDeMinecraft(out, action);
        return out.toByteArray();
    }

    private void escribirStringDeMinecraft(ByteArrayOutputStream out, String texto) {
        byte[] bytes = texto.getBytes(StandardCharsets.UTF_8);
        escribirVarInt(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    private void escribirVarInt(ByteArrayOutputStream out, int value) {
        while (true) {
            if ((value & ~0x7F) == 0) {
                out.write(value);
                return;
            }
            out.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
    }
}