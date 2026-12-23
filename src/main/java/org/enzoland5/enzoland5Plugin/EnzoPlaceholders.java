package org.enzoland5.enzoland5Plugin;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Scoreboard;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class EnzoPlaceholders extends PlaceholderExpansion {

    private record Entry(String name, int value) {}

    // Copia que se actualiza en el hilo principal y se puede leer desde cualquiera
    private volatile List<Entry> top = List.of();

    // Animaciones
    private static final int GLOW_TICKS = 64;
    private static final int REFILL_DELAY = 12;   // primero aparece el tramo nuevo
    private static final int REFILL_TICKS = 40;   // después se llena en 2 segundos
    private final Map<UUID, Double> refillStep = new ConcurrentHashMap<>();
    private volatile int tick = 0;
    private final Map<UUID, Double> lastMaxHealth = new ConcurrentHashMap<>();
    private final Map<UUID, Double> lastMaxMana = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> healthGlowStart = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> manaGlowStart = new ConcurrentHashMap<>();

    public EnzoPlaceholders(JavaPlugin plugin) {
        Bukkit.getScheduler().runTaskTimer(plugin, this::refresh, 1L, 20L);
        Bukkit.getScheduler().runTaskTimer(plugin, this::animate, 1L, 1L);
    }

    // Cuando exista el sistema de maná, devolvé acá el máximo real del jugador
    private double maxMana(Player player) {
        return 50;
    }

    private void animate() {
        tick++;
        for (Player player : Bukkit.getOnlinePlayers()) {
            AttributeInstance health = player.getAttribute(Attribute.MAX_HEALTH);
            if (health != null) {
                UUID id = player.getUniqueId();
                if (checkIncrease(id, health.getValue(), lastMaxHealth, healthGlowStart)) {
                    refillStep.put(id, Math.max(0, health.getValue() - player.getHealth()) / REFILL_TICKS);
                }
                refill(player, health.getValue());
            }
            checkIncrease(player.getUniqueId(), maxMana(player), lastMaxMana, manaGlowStart);
        }
    }

    private boolean checkIncrease(UUID id, double value, Map<UUID, Double> last, Map<UUID, Integer> glow) {
        Double previous = last.put(id, value);
        if (previous == null || value <= previous) return false;
        glow.put(id, tick);
        return true;
    }

    // Sube la vida de a poco; el daño que reciba mientras tanto se sigue restando
    private void refill(Player player, double max) {
        UUID id = player.getUniqueId();
        Double step = refillStep.get(id);
        if (step == null) return;
        int elapsed = tick - healthGlowStart.getOrDefault(id, 0);
        if (elapsed < REFILL_DELAY) return;
        if (player.isDead() || elapsed >= REFILL_DELAY + REFILL_TICKS) {
            refillStep.remove(id);
            if (!player.isDead() && elapsed == REFILL_DELAY + REFILL_TICKS) {
                player.setHealth(Math.min(max, player.getHealth() + step));
            }
            return;
        }
        player.setHealth(Math.min(max, player.getHealth() + step));
    }

    private String glowFrame(OfflinePlayer player, Map<UUID, Integer> glow) {
        if (player == null) return "0";
        Integer start = glow.get(player.getUniqueId());
        if (start == null || tick - start >= GLOW_TICKS) return "0";
        return String.valueOf(1 + Math.min(15, (tick - start) / 4));
    }

    private void refresh() {
        Scoreboard board = Bukkit.getScoreboardManager().getMainScoreboard();
        Objective objective = board.getObjective("Resiliencia");
        List<Entry> list = new ArrayList<>();
        if (objective != null) {
            for (String name : board.getEntries()) {
                var score = objective.getScore(name);
                if (score.isScoreSet()) list.add(new Entry(name, score.getScore()));
            }
        }
        list.sort(Comparator.comparingInt(Entry::value).reversed());
        top = List.copyOf(list.subList(0, Math.min(10, list.size())));
    }

    @Override public String getIdentifier() { return "enzoland"; }
    @Override public String getAuthor() { return "Enzoland"; }
    @Override public String getVersion() { return "1.0"; }
    @Override public boolean persist() { return true; }

    @Override
    public String onRequest(OfflinePlayer player, String params) {
        if (params.equals("frame")) return String.valueOf((int) ((System.nanoTime() / 50_000_000L) % 24));
        if (params.equals("glow_hp")) return glowFrame(player, healthGlowStart);
        if (params.equals("glow_mana")) return glowFrame(player, manaGlowStart);

        List<Entry> current = top;
        if (params.equals("res_title")) return current.isEmpty() ? "" : "Resiliencia";
        if (params.equals("res_count")) return String.valueOf(current.size());
        // Valores de prueba hasta que exista el sistema de maná
        if (params.equals("mana") || params.equals("max_mana")) return "50";

        boolean isName = params.startsWith("res_name_");
        if (isName || params.startsWith("res_value_")) {
            int index;
            try {
                index = Integer.parseInt(params.substring(params.lastIndexOf('_') + 1)) - 1;
            } catch (NumberFormatException e) {
                return null;
            }
            if (index < 0 || index >= current.size()) return "";
            Entry entry = current.get(index);
            return isName ? entry.name() : String.valueOf(entry.value());
        }
        return null;
    }
}