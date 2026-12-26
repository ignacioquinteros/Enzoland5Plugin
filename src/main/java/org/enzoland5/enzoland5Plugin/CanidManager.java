package org.enzoland5.enzoland5Plugin;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Husk;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Vector;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Canid: lobos humanoides. Por debajo son un Husk sin su comportamiento vanilla (se usa solo su
 * buscador de caminos); el mod dibuja el modelo encima y aca se decide que hace.
 */
public class CanidManager implements Listener {

    private static final String CHANNEL = "enzoland5:canids";
    private static final double HEALTH = 40;          // provisorio: los niveles todavia son solo visuales
    private static final double SIGHT = 18;
    private static final double MAX_POSTURE = 100;
    private static final double POSTURE_PER_HIT = 22;
    private static final double STUNNED_DAMAGE = 1.5; // dano extra mientras esta aturdido
    private static final int STUN_TICKS = 60;

    /** Duracion total y momentos (en ticks) de cada ataque; coinciden con las animaciones. */
    private enum Attack {
        CLAW("attack_claw", 20, 5.0, true, 9, 14),
        POUNCE("attack_pounce", 25, 8.0, true, 16),
        FRENZY("attack_frenzy", 30, 10.0, false, 17);

        final String animation;
        final int duration;
        final double damage;
        final boolean parryable;
        final int[] hits;

        Attack(String animation, int duration, double damage, boolean parryable, int... hits) {
            this.animation = animation;
            this.duration = duration;
            this.damage = damage;
            this.parryable = parryable;
            this.hits = hits;
        }
    }

    private static class Canid {
        Husk body;
        int level;
        Attack attack;
        int tick;                 // avance del ataque o del aturdimiento
        boolean stunned, landed;
        int cooldown = 20;
        double posture;
        String animation = "idle";
    }

    private final Enzoland5Plugin plugin;
    private final CombatManager combat;
    private final NamespacedKey key;
    private final Map<UUID, Canid> canids = new LinkedHashMap<>();
    private final Random random = new Random();
    private int ticks;

    public CanidManager(Enzoland5Plugin plugin, CombatManager combat) {
        this.plugin = plugin;
        this.combat = combat;
        this.key = new NamespacedKey(plugin, "canid");
    }

    public void register() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL);
        plugin.getServer().getCommandMap().register("enzoland5", new CanidCommand());
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    private void spawn(Location at, int level) {
        Husk husk = at.getWorld().spawn(at, Husk.class, h -> {
            h.setPersistent(false);
            h.setSilent(true);
            h.setAdult();
            h.setCanPickupItems(false);
            h.getPersistentDataContainer().set(key, PersistentDataType.INTEGER, level);
            EntityEquipment equipment = h.getEquipment();
            if (equipment != null) equipment.clear();
            AttributeInstance health = h.getAttribute(Attribute.MAX_HEALTH);
            if (health != null) {
                health.setBaseValue(HEALTH);
                h.setHealth(HEALTH);
            }
        });
        Bukkit.getMobGoals().removeAllGoals(husk); // nada de comportamiento de zombie
        Canid canid = new Canid();
        canid.body = husk;
        canid.level = level;
        canids.put(husk.getUniqueId(), canid);
        husk.getWorld().playSound(at, Sound.ENTITY_WOLF_GROWL, 1.5f, 0.6f);
        broadcast();
    }

    // ------------------------------------------------------------ inteligencia
    private void tick() {
        ticks++;
        boolean changed = canids.values().removeIf(c -> !c.body.isValid() || c.body.isDead());
        for (Canid canid : canids.values()) {
            String before = canid.animation;
            think(canid);
            changed |= !before.equals(canid.animation);
        }
        if (changed || ticks % 10 == 0) broadcast();
    }

    private Player target(Canid canid) {
        Player best = null;
        double distance = SIGHT * SIGHT;
        for (Player p : canid.body.getWorld().getPlayers()) {
            if (p.getGameMode() == GameMode.CREATIVE || p.getGameMode() == GameMode.SPECTATOR || p.isDead()) continue;
            double d = p.getLocation().distanceSquared(canid.body.getLocation());
            if (d < distance && canid.body.hasLineOfSight(p)) {
                best = p;
                distance = d;
            }
        }
        return best;
    }

    private void think(Canid canid) {
        Husk body = canid.body;
        canid.posture = Math.max(0, canid.posture - 0.25);
        if (canid.stunned) {
            body.getPathfinder().stopPathfinding();
            if (ticks % 4 == 0) {
                body.getWorld().spawnParticle(Particle.CRIT, body.getLocation().add(0, 1.9, 0), 3, 0.3, 0.1, 0.3, 0);
            }
            if (++canid.tick >= STUN_TICKS) {
                canid.stunned = false;
                canid.posture = 0;
                canid.cooldown = 10;
                canid.animation = "idle";
            }
            return;
        }

        Player target = target(canid);
        if (canid.attack != null) {
            attackTick(canid, target);
            return;
        }
        if (target == null) {
            canid.animation = "idle";
            body.getPathfinder().stopPathfinding();
            return;
        }

        double distance = target.getLocation().distance(body.getLocation());
        if (canid.cooldown > 0) canid.cooldown--;
        if (canid.cooldown == 0) {
            Attack attack = null;
            if (distance <= 2.8) attack = random.nextInt(4) == 0 ? Attack.FRENZY : Attack.CLAW;
            else if (distance >= 4 && distance <= 8 && body.isOnGround()) attack = Attack.POUNCE;
            if (attack != null) {
                start(canid, attack, target);
                return;
            }
        }
        if (distance > 2.2) {
            boolean running = distance > 6;
            body.getPathfinder().moveTo(target, running ? 1.6 : 1.15);
            canid.animation = running ? "run" : "walk";
        } else {
            body.getPathfinder().stopPathfinding();
            face(body, target);
            canid.animation = "idle";
        }
    }

    private void face(Husk body, Player target) {
        Vector to = target.getLocation().toVector().subtract(body.getLocation().toVector());
        float yaw = (float) Math.toDegrees(Math.atan2(-to.getX(), to.getZ()));
        body.setRotation(yaw, 0);
        body.setBodyYaw(yaw);
    }

    /** El aviso: destello dorado = se puede hacer parry; rojo = hay que esquivar. */
    private void start(Canid canid, Attack attack, Player target) {
        canid.attack = attack;
        canid.tick = 0;
        canid.landed = false;
        canid.animation = attack.animation;
        canid.body.getPathfinder().stopPathfinding();
        face(canid.body, target);

        Color color = attack.parryable ? Color.fromRGB(0xFFD23F) : Color.fromRGB(0xFF1E1E);
        Location head = canid.body.getLocation().add(0, 2.35, 0);
        canid.body.getWorld().spawnParticle(Particle.DUST, head, 25, 0.18, 0.18, 0.18, 0,
                new Particle.DustOptions(color, 1.8f));
        canid.body.getWorld().playSound(head,
                attack.parryable ? Sound.BLOCK_NOTE_BLOCK_CHIME : Sound.ENTITY_WOLF_GROWL,
                2f, attack.parryable ? 1.6f : 0.5f);
    }

    private void attackTick(Canid canid, Player target) {
        Husk body = canid.body;
        Attack attack = canid.attack;
        canid.tick++;

        if (attack == Attack.POUNCE && canid.tick == 9 && target != null) {
            face(body, target);
            Vector leap = target.getLocation().toVector().subtract(body.getLocation().toVector()).setY(0);
            double distance = leap.length();
            if (distance > 0.1) body.setVelocity(leap.normalize().multiply(Math.min(1.25, distance * 0.17)).setY(0.45));
        }
        // El salto pega al tocar al jugador en el aire o al caer
        if (attack == Attack.POUNCE && canid.tick > 9 && canid.tick <= attack.hits[0] && !canid.landed) {
            canid.landed = strike(canid, attack, 2.0);
        }
        if (attack != Attack.POUNCE) {
            for (int hit : attack.hits) {
                if (canid.tick == hit && !canid.stunned) {
                    strike(canid, attack, attack == Attack.FRENZY ? 3.4 : 3.0);
                }
            }
        }
        if (canid.attack != null && canid.tick >= attack.duration) {
            canid.attack = null;
            canid.cooldown = 14 + random.nextInt(16);
            canid.animation = "idle";
        }
    }

    /** Golpea a los jugadores que esten adelante. Devuelve true si alcanzo a alguien. */
    private boolean strike(Canid canid, Attack attack, double range) {
        Husk body = canid.body;
        Vector facing = body.getLocation().getDirection().setY(0).normalize();
        boolean reached = false;
        body.getWorld().playSound(body.getLocation(), Sound.ENTITY_PLAYER_ATTACK_SWEEP, 1.2f, 0.7f);
        for (Player p : body.getWorld().getPlayers()) {
            if (p.getGameMode() == GameMode.CREATIVE || p.getGameMode() == GameMode.SPECTATOR) continue;
            Vector to = p.getLocation().toVector().subtract(body.getLocation().toVector());
            if (to.lengthSquared() > range * range) continue;
            Vector flat = to.clone().setY(0);
            if (flat.lengthSquared() > 0.5 && flat.normalize().dot(facing) < 0.3) continue;
            reached = true;

            if (attack.parryable) {
                boolean parried = combat.isParrying(p);
                p.damage(attack.damage, body); // el parry y el escudo actuan sobre este dano
                if (parried) {
                    stun(canid);
                    return true;
                }
            } else {
                p.damage(attack.damage);       // sin atacante: ni parry ni escudo, solo el dash
                p.setVelocity(facing.clone().multiply(0.6).setY(0.35));
            }
        }
        return reached;
    }

    private void stun(Canid canid) {
        canid.attack = null;
        canid.stunned = true;
        canid.tick = 0;
        canid.animation = "stun";
        canid.body.setVelocity(new Vector(0, 0, 0));
        canid.body.getWorld().playSound(canid.body.getLocation(), Sound.ITEM_SHIELD_BREAK, 1f, 0.8f);
        broadcast();
    }

    // ------------------------------------------------------------ eventos
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHurt(EntityDamageEvent event) {
        Canid canid = canids.get(event.getEntity().getUniqueId());
        if (canid == null) return;
        boolean byPlayer = event instanceof EntityDamageByEntityEvent;
        if (canid.stunned) {
            event.setDamage(event.getDamage() * STUNNED_DAMAGE);
        } else if (byPlayer) {
            canid.posture += POSTURE_PER_HIT; // postura rota = aturdido
            if (canid.posture >= MAX_POSTURE) stun(canid);
        }
        canid.body.getWorld().playSound(canid.body.getLocation(), Sound.ENTITY_WOLF_HURT, 1f, 0.6f);
    }

    /** Sin carne podrida ni otro botin de zombie. */
    @EventHandler(ignoreCancelled = true)
    public void onDeath(EntityDeathEvent event) {
        if (canids.containsKey(event.getEntity().getUniqueId())) {
            event.getDrops().clear();
            event.getEntity().getWorld().playSound(event.getEntity().getLocation(), Sound.ENTITY_WOLF_DEATH, 1.2f, 0.6f);
        }
    }

    // ------------------------------------------------------------ red y comandos
    private void broadcast() {
        StringBuilder data = new StringBuilder();
        canids.forEach((id, c) -> data.append(id).append(',').append(c.level).append(',').append(c.animation).append(';'));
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

    private class CanidCommand extends Command {
        CanidCommand() {
            super("canid");
            setUsage("/canid <1|2|3> | quitar");
            setPermission("enzoland5.canid.admin"); // solo operadores
        }

        @Override
        public boolean execute(CommandSender sender, String label, String[] args) {
            if (!testPermission(sender) || !(sender instanceof Player player)) return true;
            if (args.length == 1 && args[0].matches("[1-3]")) {
                var block = player.getTargetBlockExact(30);
                Location at = block == null ? player.getLocation() : block.getLocation().add(0.5, 1, 0.5);
                spawn(at, Integer.parseInt(args[0]));
            } else if (args.length == 1 && args[0].equalsIgnoreCase("quitar")) {
                canids.values().forEach(c -> c.body.remove());
                canids.clear();
                broadcast();
                player.sendMessage(Component.text("Canid eliminados.", NamedTextColor.GREEN));
            } else {
                player.sendMessage(Component.text("Uso: " + getUsage(), NamedTextColor.RED));
            }
            return true;
        }

        @Override
        public List<String> tabComplete(CommandSender sender, String alias, String[] args) {
            return args.length == 1 ? List.of("1", "2", "3", "quitar") : List.of();
        }
    }
}