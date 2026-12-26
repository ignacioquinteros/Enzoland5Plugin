package org.enzoland5.enzoland5Plugin;

import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.NamespacedKey;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Combate del lado del servidor: dash, parry, combo de ataque y sus reglas de dano. */
public class CombatManager implements Listener {

    private static final int DASH_MOVEMENT_TICKS = 5;
    private static final int DASH_INVULN_TICKS = 10;
    private static final double DASH_SPEED = 0.4;
    private static final long DASH_COOLDOWN_MS = 1500;

    private static final int PARRY_WINDOW_TICKS = 5;
    private static final int PARRY_MOVEMENT_LOCK_TICKS = 13;
    private static final long PARRY_COOLDOWN_MS = 800;
    private static final int STAGGER_DURATION_TICKS = 20;

    // --- Combo de ataque (valores placeholder, pendiente de calibrar) ---
    private static final Map<String, Double> ATTACK_DAMAGE = Map.ofEntries(
            Map.entry("attack_sword_1", 4.0), Map.entry("attack_sword_2", 4.0), Map.entry("attack_sword_3", 7.0),
            Map.entry("attack_axe_1", 5.0), Map.entry("attack_axe_2", 5.0), Map.entry("attack_axe_3", 9.0),
            Map.entry("attack_spear_1", 4.0), Map.entry("attack_spear_2", 4.0), Map.entry("attack_spear_3", 8.0),
            Map.entry("attack_mace_1", 6.0), Map.entry("attack_mace_2", 6.0), Map.entry("attack_mace_3", 11.0)
    );

    // Escudo en alto (mantener R): solo cubre de frente
    private static final double SHIELD_DAMAGE_FACTOR = 0.3;  // pasa el 30% del dano
    private static final double SHIELD_SPEED_PENALTY = -0.35;
    private final java.util.Set<UUID> shielding = new java.util.HashSet<>();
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

    private final Enzoland5Plugin plugin;

    public CombatManager(Enzoland5Plugin plugin) {
        this.plugin = plugin;
    }

    public void register() {
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, "enzoland5:impact_feedback");
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    /** Acciones de combate que manda el cliente. */
    public void handleAction(Player player, String action, String targetUuid) {
        if (action.equals("parry_tap")) { // cada pulsacion de R, tenga o no cooldown la animacion
            long[] taps = parryTaps.computeIfAbsent(player.getUniqueId(), k -> new long[]{-100, -100});
            taps[0] = taps[1];
            taps[1] = Bukkit.getCurrentTick();
            return;
        }
        if (action.equals("shield_down")) { // se procesa siempre, aunque este en el aire o en un dialogo
            lowerShield(player);
            return;
        }
        DialogueManager dialogues = plugin.getDialogues();
        CinematicManager cinematics = plugin.getCinematics();
        if ((dialogues != null && dialogues.isInDialogue(player))
                || (cinematics != null && cinematics.isWatching(player))) {
            return; // durante un dialogo o una cinematica no hay dash, parry ni ataques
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

            lowerShield(player);
            lastDashTimestamp.put(playerId, now);
            applyDash(player, action.equals("dash_left") ? 1 : -1);
            plugin.broadcastActionToOthers(player, action);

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
            plugin.broadcastActionToOthers(player, action);

        } else if (action.equals("shield_up")) {
            if (!player.isSneaking() && shielding.add(player.getUniqueId())) {
                shieldSpeed(player, true);
                plugin.broadcastActionToOthers(player, action);
            }

        } else if (action.startsWith("attack_")) {
            if (player.isSneaking() || shielding.contains(player.getUniqueId())) {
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
        plugin.broadcastActionToOthers(player, action);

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

        Entity targetEntity = plugin.getServer().getEntity(targetUuid);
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
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (player.isOnline()) {
                    player.setVelocity(player.getVelocity().add(pushDirection));
                }
            }, i);
        }
    }

    private void sendImpactFeedback(Player target, String impactType) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        escribirStringDeMinecraft(out, impactType);
        target.sendPluginMessage(plugin, "enzoland5:impact_feedback", out.toByteArray());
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
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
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

    private final Map<UUID, long[]> parryTaps = new HashMap<>(); // {anteultimo, ultimo} toque de R

    /** Toco R hace como mucho esta cantidad de ticks. */
    boolean tappedWithin(Player player, int ticks) {
        long[] taps = parryTaps.get(player.getUniqueId());
        return taps != null && Bukkit.getCurrentTick() - taps[1] <= ticks;
    }

    /** Dos toques seguidos de R (interrumpe los ataques de doble aro azul). */
    boolean doubleTapped(Player player) {
        long[] taps = parryTaps.get(player.getUniqueId());
        return taps != null && taps[1] - taps[0] <= 9 && Bukkit.getCurrentTick() - taps[0] <= 14;
    }

    boolean isBlocking(Player player) {
        return shielding.contains(player.getUniqueId());
    }

    void breakGuard(Player player) {
        lowerShield(player);
        player.getWorld().playSound(player.getLocation(), Sound.ITEM_SHIELD_BREAK, 1f, 1f);
    }

    /** Lo usan los enemigos para saber si su golpe fue bloqueado con parry. */
    boolean isParrying(Player player) {
        Long until = parryWindowUntilTick.get(player.getUniqueId());
        return until != null && Bukkit.getCurrentTick() < until;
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

        if (event.getEntity() instanceof Player defender && shielding.contains(defender.getUniqueId())) {
            Vector toAttacker = event.getDamager().getLocation().toVector()
                    .subtract(defender.getLocation().toVector()).setY(0);
            Vector facing = defender.getLocation().getDirection().setY(0);
            if (toAttacker.dot(facing) > 0) {
                event.setDamage(event.getDamage() * SHIELD_DAMAGE_FACTOR);
                defender.getWorld().playSound(defender.getLocation(), Sound.ITEM_SHIELD_BLOCK, 1f, 1f);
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

    private void lowerShield(Player player) {
        if (!shielding.remove(player.getUniqueId())) return;
        shieldSpeed(player, false);
        plugin.broadcastActionToOthers(player, "shield_down");
    }

    /** Modificador transitorio: no se guarda, asi nadie queda lento si se desconecta. */
    private void shieldSpeed(Player player, boolean slow) {
        AttributeInstance speed = player.getAttribute(Attribute.MOVEMENT_SPEED);
        if (speed == null) return;
        NamespacedKey key = new NamespacedKey(plugin, "shield_slow");
        speed.removeModifier(key);
        if (slow) {
            speed.addTransientModifier(new AttributeModifier(key, SHIELD_SPEED_PENALTY,
                    AttributeModifier.Operation.MULTIPLY_SCALAR_1));
        }
    }

    @EventHandler
    public void onShieldQuit(PlayerQuitEvent event) {
        lowerShield(event.getPlayer());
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

    private void escribirStringDeMinecraft(ByteArrayOutputStream out, String texto) {
        byte[] bytes = texto.getBytes(StandardCharsets.UTF_8);
        int value = bytes.length;
        while ((value & ~0x7F) != 0) {
            out.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write(value);
        out.write(bytes, 0, bytes.length);
    }
}