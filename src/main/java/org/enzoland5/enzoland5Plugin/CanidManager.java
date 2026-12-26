package org.enzoland5.enzoland5Plugin;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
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
    private static final double HEALTH = 60;          // provisorio: los niveles todavia son solo visuales
    private static final double SIGHT = 18;
    private static final double MAX_POSTURE = 100;
    private static final double POSTURE_PER_HIT = 16;
    private static final double POSTURE_PER_PARRY = 45;
    private static final double STUNNED_DAMAGE = 1.5; // dano extra mientras esta aturdido
    private static final int STUN_TICKS = 60;

    /** Que respuesta pide cada ataque (igual que los aros de God of War Ragnarok). */
    private enum Ring { NONE, GOLD, RED, BLUE }

    /** Duracion y momentos de impacto en ticks; coinciden con las animaciones y con ParryHud. */
    private enum Attack {
        CLAW("attack_claw", 26, 4.0, Ring.NONE, 10, 17),   // se bloquea o se hace parry
        LUNGE("attack_lunge", 27, 7.0, Ring.GOLD, 16),     // solo parry; bloquear rompe la guardia
        HEAVY("attack_heavy", 34, 10.0, Ring.RED, 20),     // solo esquive
        HOWL("attack_howl", 36, 9.0, Ring.BLUE, 24);       // dos toques de R lo interrumpen

        final String animation;
        final int duration;
        final double damage;
        final Ring ring;
        final int[] hits;

        Attack(String animation, int duration, double damage, Ring ring, int... hits) {
            this.animation = animation;
            this.duration = duration;
            this.damage = damage;
            this.ring = ring;
            this.hits = hits;
        }
    }

    private enum State { WATCH, ATTACK, REACT, STUN } // REACT = esquivando o rebotado por un parry

    private static class Canid {
        Husk body;
        int level;
        State state = State.WATCH;
        Attack attack;
        int tick;              // avance del estado actual
        int cooldown = 40;     // espera antes de atacar
        int dodgeCooldown;
        int side = 1;          // hacia donde esta rodeando
        int sideTicks;
        double radius = 4.5;   // distancia a la que rodea
        double posture;
        Vector lunge = new Vector();
        UUID target;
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
        canid.tick++;
        canid.posture = Math.max(0, canid.posture - 0.2);
        if (canid.dodgeCooldown > 0) canid.dodgeCooldown--;

        if (canid.state == State.STUN) {
            if (ticks % 4 == 0) {
                body.getWorld().spawnParticle(Particle.CRIT, body.getLocation().add(0, 1.9, 0), 3, 0.3, 0.1, 0.3, 0);
            }
            if (canid.tick >= STUN_TICKS) {
                canid.posture = 0;
                watch(canid, 20);
            }
            return;
        }
        if (canid.state == State.REACT) {
            if (canid.tick >= 16) watch(canid, 12);
            return;
        }

        Player target = target(canid);
        if (canid.state == State.ATTACK) {
            attackTick(canid, target);
            return;
        }
        if (target == null) {
            canid.target = null;
            canid.animation = "idle";
            body.getPathfinder().stopPathfinding();
            return;
        }
        canid.target = target.getUniqueId();
        stalk(canid, target);
    }

    private void watch(Canid canid, int wait) {
        canid.state = State.WATCH;
        canid.attack = null;
        canid.tick = 0;
        canid.cooldown = Math.max(canid.cooldown, wait);
        canid.animation = "idle";
    }

    /** Se acerca, te rodea despacio, a veces se planta a mirarte, y de a uno eligen cuando atacar. */
    private void stalk(Canid canid, Player target) {
        Husk body = canid.body;
        Vector to = target.getLocation().toVector().subtract(body.getLocation().toVector()).setY(0);
        double distance = to.length();
        if (canid.cooldown > 0) canid.cooldown--;

        if (distance > 9) {
            body.getPathfinder().moveTo(target, distance > 13 ? 1.5 : 0.8);
            canid.animation = distance > 13 ? "run" : "walk";
            return;
        }
        body.getPathfinder().stopPathfinding();
        face(body, target);

        boolean busy = canids.values().stream() // otro ya lo esta atacando: esperan su turno
                .anyMatch(o -> o != canid && o.state == State.ATTACK && target.getUniqueId().equals(o.target));
        if (canid.cooldown == 0 && !busy && body.isOnGround()) {
            Attack attack = choose(distance);
            if (attack != null) {
                start(canid, attack, target);
                return;
            }
            canid.radius = 2.4; // quiere atacar y esta lejos: se acerca
        }

        if (--canid.sideTicks <= 0) {
            canid.sideTicks = 25 + random.nextInt(45);
            int roll = random.nextInt(10);
            canid.side = roll < 4 ? 1 : roll < 8 ? -1 : 0; // 0 = quieto, observando
            canid.radius = 3.5 + random.nextDouble() * 2.5;
        }
        Vector forward = distance < 0.01 ? new Vector(0, 0, 1) : to.clone().multiply(1 / distance);
        Vector right = new Vector(-forward.getZ(), 0, forward.getX());
        double approach = Math.max(-0.07, Math.min(0.09, (distance - canid.radius) * 0.08));
        Vector velocity = right.multiply(0.075 * canid.side).add(forward.multiply(approach));
        body.setVelocity(velocity.setY(body.getVelocity().getY()));

        if (canid.side != 0) canid.animation = canid.side > 0 ? "strafe_right" : "strafe_left";
        else canid.animation = Math.abs(approach) > 0.035 ? "walk" : "idle";
    }

    private Attack choose(double distance) {
        int roll = random.nextInt(100);
        if (distance <= 3.2) return roll < 60 ? Attack.CLAW : roll < 85 ? Attack.HEAVY : Attack.HOWL;
        if (distance <= 8) return roll < 45 ? Attack.LUNGE : roll < 60 ? Attack.HOWL : null;
        return null;
    }

    private void face(Husk body, Player target) {
        Vector to = target.getLocation().toVector().subtract(body.getLocation().toVector());
        float yaw = (float) Math.toDegrees(Math.atan2(-to.getX(), to.getZ()));
        body.setRotation(yaw, 0);
        body.setBodyYaw(yaw);
    }

    private void start(Canid canid, Attack attack, Player target) {
        canid.state = State.ATTACK;
        canid.attack = attack;
        canid.tick = 0;
        canid.lunge = new Vector();
        canid.animation = attack.animation;
        face(canid.body, target);
        Location at = canid.body.getLocation();
        switch (attack.ring) {
            case GOLD -> at.getWorld().playSound(at, Sound.BLOCK_BELL_USE, 1.2f, 1.6f);
            case RED -> at.getWorld().playSound(at, Sound.ENTITY_WARDEN_ATTACK_IMPACT, 1.4f, 0.6f);
            case BLUE -> at.getWorld().playSound(at, Sound.ENTITY_WOLF_GROWL, 2f, 0.5f);
            default -> at.getWorld().playSound(at, Sound.ENTITY_WOLF_GROWL, 1f, 0.9f);
        }
    }

    private void attackTick(Canid canid, Player target) {
        Husk body = canid.body;
        Attack attack = canid.attack;

        int next = -1;
        for (int hit : attack.hits) {
            if (hit >= canid.tick) {
                next = hit;
                break;
            }
        }
        // Te persigue hasta 3 ticks antes del golpe: caminar para atras no alcanza, hay que
        // esquivar al costado (cuando ya fijo la direccion) o hacer parry
        if (next >= 0 && target != null) {
            if (next - canid.tick > 3) {
                face(body, target);
                Vector to = target.getLocation().toVector().subtract(body.getLocation().toVector()).setY(0);
                double gap = to.length() - 1.6;
                canid.lunge = gap > 0.05
                        ? to.normalize().multiply(Math.min(0.65, gap / Math.max(1, next - canid.tick - 3)))
                        : new Vector();
            }
            body.setVelocity(canid.lunge.clone().setY(body.getVelocity().getY()));
        }
        if (attack == Attack.LUNGE && canid.tick == 11) body.setVelocity(canid.lunge.clone().setY(0.42));

        // El aullido se corta apenas alguien cercano toca R dos veces
        if (attack.ring == Ring.BLUE && canid.tick <= attack.hits[0]) {
            for (Player p : body.getWorld().getPlayers()) {
                if (p.getLocation().distanceSquared(body.getLocation()) < 36 && combat.doubleTapped(p)) {
                    parried(canid, p, true);
                    return;
                }
            }
        }
        for (int hit : attack.hits) {
            if (canid.tick == hit && canid.state == State.ATTACK) strike(canid, attack);
        }
        if (canid.state == State.ATTACK && canid.tick >= attack.duration) {
            canid.cooldown = 30 + random.nextInt(50); // despues de atacar vuelve a medirte
            canid.sideTicks = 0;
            watch(canid, 0);
        }
    }

    private void strike(Canid canid, Attack attack) {
        Husk body = canid.body;
        Vector facing = body.getLocation().getDirection().setY(0).normalize();
        body.getWorld().playSound(body.getLocation(), Sound.ENTITY_PLAYER_ATTACK_SWEEP, 1.2f, 0.7f);
        for (Player p : body.getWorld().getPlayers()) {
            if (p.getGameMode() == GameMode.CREATIVE || p.getGameMode() == GameMode.SPECTATOR) continue;
            Vector to = p.getLocation().toVector().subtract(body.getLocation().toVector());
            if (to.lengthSquared() > 3.2 * 3.2) continue;
            Vector flat = to.clone().setY(0);
            if (flat.lengthSquared() > 0.5 && flat.normalize().dot(facing) < 0.35) continue;

            boolean front = p.getLocation().getDirection().setY(0).dot(facing) < 0;
            boolean blocking = combat.isBlocking(p) && front;
            boolean parry = front && combat.tappedWithin(p, 7);

            if ((attack.ring == Ring.NONE || attack.ring == Ring.GOLD) && parry) {
                parried(canid, p, false);
                return;
            }
            if (attack.ring == Ring.NONE && blocking) {
                p.getWorld().playSound(p.getLocation(), Sound.ITEM_SHIELD_BLOCK, 1f, 1f);
                p.setVelocity(facing.clone().multiply(0.35).setY(0.1));
                continue;
            }
            if (blocking && attack.ring == Ring.GOLD) combat.breakGuard(p);
            double before = p.getHealth();
            p.damage(attack.damage); // sin atacante: lo unico que lo evita es el dash
            if (p.getHealth() < before) p.setVelocity(facing.clone().multiply(0.6).setY(0.3));
        }
    }

    /** Parry logrado (o aullido interrumpido): destello, rebote y dano de postura. */
    private void parried(Canid canid, Player player, boolean interrupt) {
        Location spot = player.getEyeLocation().add(player.getLocation().getDirection().multiply(0.8));
        player.getWorld().spawnParticle(Particle.END_ROD, spot, 25, 0.1, 0.1, 0.1, 0.25);
        player.getWorld().spawnParticle(Particle.CRIT, spot, 30, 0.2, 0.2, 0.2, 0.6);
        player.getWorld().playSound(spot, Sound.BLOCK_ANVIL_LAND, 0.7f, 1.8f);
        player.getWorld().playSound(spot, Sound.ITEM_SHIELD_BLOCK, 1.3f, 0.8f);

        canid.posture += interrupt ? MAX_POSTURE : POSTURE_PER_PARRY;
        Vector away = canid.body.getLocation().toVector().subtract(player.getLocation().toVector()).setY(0);
        if (away.lengthSquared() > 0.01) canid.body.setVelocity(away.normalize().multiply(0.45).setY(0.2));
        if (canid.posture >= MAX_POSTURE) {
            stun(canid);
        } else {
            canid.state = State.REACT;
            canid.tick = 0;
            canid.cooldown = 30;
            canid.animation = "recoil";
            broadcast();
        }
    }

    private void stun(Canid canid) {
        canid.state = State.STUN;
        canid.tick = 0;
        canid.animation = "stun";
        canid.body.getPathfinder().stopPathfinding();
        canid.body.getWorld().playSound(canid.body.getLocation(), Sound.ITEM_SHIELD_BREAK, 1f, 0.8f);
        broadcast();
    }

    /** Salto hacia atras o al costado para sacarse de encima un golpe. */
    private void dodge(Canid canid, Player from) {
        canid.state = State.REACT;
        canid.tick = 0;
        canid.dodgeCooldown = 60;
        canid.cooldown = 15; // suele contraatacar enseguida
        canid.animation = "dodge";
        canid.body.getPathfinder().stopPathfinding();
        Vector away = canid.body.getLocation().toVector().subtract(from.getLocation().toVector()).setY(0).normalize();
        Vector side = new Vector(-away.getZ(), 0, away.getX()).multiply(random.nextBoolean() ? 0.55 : -0.55);
        canid.body.setVelocity(away.multiply(0.45).add(side).setY(0.3));
        broadcast();
    }

    // ------------------------------------------------------------ eventos
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHurt(EntityDamageEvent event) {
        Canid canid = canids.get(event.getEntity().getUniqueId());
        if (canid == null) return;
        Player attacker = event instanceof EntityDamageByEntityEvent hit && hit.getDamager() instanceof Player p ? p : null;
        if (canid.state == State.STUN) {
            event.setDamage(event.getDamage() * STUNNED_DAMAGE);
        } else if (attacker != null) {
            if (canid.state == State.WATCH && canid.dodgeCooldown == 0 && random.nextInt(100) < 35) {
                event.setCancelled(true); // lo esquiva
                dodge(canid, attacker);
                return;
            }
            canid.posture += POSTURE_PER_HIT;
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