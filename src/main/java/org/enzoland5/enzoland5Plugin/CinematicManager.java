package org.enzoland5.enzoland5Plugin;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.scheduler.BukkitTask;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Reproduce cinematicas para grupos de jugadores. Las cinematicas son JSON en plugins/Enzoland5Plugin/cinematics/.
 * El servidor le manda el JSON a cada cliente (en partes), despues una orden de "play" con una cuenta atras para
 * que todos arranquen juntos, y mientras dura la escena los espectadores no reciben dano.
 *
 * Desde codigo:  plugin.getCinematics().play(jugadores, "intro", () -> siguienteMision());
 */
public class CinematicManager implements Listener {

    private static class Group {
        final String id;
        final List<Player> viewers;
        final Runnable onFinish;
        BukkitTask finishTask;

        Group(String id, List<Player> viewers, Runnable onFinish) {
            this.id = id; this.viewers = viewers; this.onFinish = onFinish;
        }
    }

    private static final String CHANNEL_DATA = "enzoland5:cinematic_data";
    private static final String CHANNEL_CONTROL = "enzoland5:cinematic_control";
    private static final String PERMISSION = "enzoland5.cinematic.admin";
    private static final int CHUNK_CHARS = 8000;        // seguro bajo el limite de ~32 KB aunque haya tildes
    private static final int START_DELAY_TICKS = 40;    // 2 s para que todos reciban los datos y arranquen a la vez
    private static final Pattern DURATION = Pattern.compile("\"duration\"\\s*:\\s*([0-9]+(?:\\.[0-9]+)?)");

    private final Enzoland5Plugin plugin;
    private final File folder;
    private final Map<UUID, Group> watching = new HashMap<>();

    public CinematicManager(Enzoland5Plugin plugin) {
        this.plugin = plugin;
        this.folder = new File(plugin.getDataFolder(), "cinematics");
    }

    public void register() {
        folder.mkdirs();
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL_DATA);
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL_CONTROL);
        plugin.getServer().getCommandMap().register("enzoland5", new CinematicCommand());
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    public boolean isWatching(Player player) { return watching.containsKey(player.getUniqueId()); }

    public List<String> ids() {
        List<String> ids = new ArrayList<>();
        File[] files = folder.listFiles((dir, name) -> name.endsWith(".json"));
        if (files != null) for (File f : files) ids.add(f.getName().substring(0, f.getName().length() - 5));
        Collections.sort(ids);
        return ids;
    }

    // ------------------------------------------------------------ reproduccion
    /**
     * Reproduce una cinematica para los jugadores indicados (los que ya estan viendo otra se ignoran).
     * El orden de los puestos (slot 1, 2, 3...) de los actores tipo "player" es alfabetico por nombre.
     * onFinish se ejecuta al terminar la escena (no se ejecuta si se corta con stop). Devuelve false si no se pudo.
     */
    public boolean play(Collection<Player> players, String id, Runnable onFinish) {
        return play(players, id, onFinish, null);
    }

    /** Igual que play, pero con originOverride la escena se coloca en esa ubicacion y direccion, sin editar el JSON. */
    public boolean play(Collection<Player> players, String id, Runnable onFinish, Location originOverride) {
        File file = new File(folder, id + ".json");
        if (!file.exists()) return false;

        String json;
        try {
            json = Files.readString(file.toPath(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            plugin.getLogger().warning("No se pudo leer la cinematica " + id + ": " + e.getMessage());
            return false;
        }

        if (originOverride != null) {
            json = json.replaceFirst("\"origin\"\\s*:\\s*\\[[^\\]]*\\]",
                    String.format(Locale.ROOT, "\"origin\": [%.2f, %.2f, %.2f]",
                            originOverride.getX(), originOverride.getY(), originOverride.getZ()));
            json = json.replaceFirst("\"origin_yaw\"\\s*:\\s*-?[0-9.]+",
                    String.format(Locale.ROOT, "\"origin_yaw\": %.1f", originOverride.getYaw()));
        }

        List<Player> viewers = players.stream()
                .filter(p -> p.isOnline() && !watching.containsKey(p.getUniqueId()))
                .sorted(Comparator.comparing(Player::getName))
                .collect(Collectors.toCollection(ArrayList::new));
        if (viewers.isEmpty()) return false;

        Group group = new Group(id, viewers, onFinish);
        String viewersCsv = viewers.stream().map(p -> p.getUniqueId().toString()).collect(Collectors.joining(","));
        for (Player p : viewers) {
            sendData(p, id, json);
            sendControl(p, "play", id, START_DELAY_TICKS, viewersCsv);
            watching.put(p.getUniqueId(), group);
        }

        long totalTicks = START_DELAY_TICKS + (long) Math.ceil(readDuration(json) * 20) + 20;
        group.finishTask = Bukkit.getScheduler().runTaskLater(plugin, () -> finish(group, true), totalTicks);
        return true;
    }

    /** Corta la cinematica de un jugador (y de todo su grupo). */
    public void stop(Player player) {
        Group group = watching.get(player.getUniqueId());
        if (group == null) return;
        for (Player p : group.viewers) {
            if (p.isOnline()) sendControl(p, "stop", group.id, 0, "");
        }
        finish(group, false);
    }

    public void stopAll() {
        for (Group g : new HashSet<>(watching.values())) {
            for (Player p : g.viewers) {
                if (p.isOnline()) sendControl(p, "stop", g.id, 0, "");
            }
            finish(g, false);
        }
    }

    private void finish(Group group, boolean completed) {
        if (group.finishTask != null) group.finishTask.cancel();
        for (Player p : group.viewers) watching.remove(p.getUniqueId(), group);
        if (completed && group.onFinish != null) group.onFinish.run();
    }

    private double readDuration(String json) {
        Matcher m = DURATION.matcher(json);
        return m.find() ? Double.parseDouble(m.group(1)) : 10.0;
    }

    // ------------------------------------------------------------ eventos
    /** Durante la escena nadie recibe dano (sin tocar "invulnerable", que se guardaria con el jugador). */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDamage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player p && watching.containsKey(p.getUniqueId())) event.setCancelled(true);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        watching.remove(event.getPlayer().getUniqueId());
    }

    // ------------------------------------------------------------ red
    private void sendData(Player player, String id, String json) {
        int total = (json.length() + CHUNK_CHARS - 1) / CHUNK_CHARS;
        for (int i = 0; i < total; i++) {
            String chunk = json.substring(i * CHUNK_CHARS, Math.min(json.length(), (i + 1) * CHUNK_CHARS));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            writeString(out, id);
            writeVarInt(out, i);
            writeVarInt(out, total);
            writeString(out, chunk);
            player.sendPluginMessage(plugin, CHANNEL_DATA, out.toByteArray());
        }
    }

    private void sendControl(Player player, String action, String id, int delayTicks, String viewers) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeString(out, action);
        writeString(out, id);
        writeVarInt(out, delayTicks);
        writeString(out, viewers);
        player.sendPluginMessage(plugin, CHANNEL_CONTROL, out.toByteArray());
    }

    private void writeVarInt(ByteArrayOutputStream out, int value) {
        while (true) {
            if ((value & ~0x7F) == 0) { out.write(value); return; }
            out.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
    }

    private void writeString(ByteArrayOutputStream out, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        writeVarInt(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    // ------------------------------------------------------------ comando
    private class CinematicCommand extends Command {

        CinematicCommand() {
            super("cinematic");
            setDescription("Reproduce cinematicas para grupos de jugadores");
            setUsage("/cinematic play <id> [jugador...|all|here]  |  /cinematic stop [jugador]  |  /cinematic list");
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
                List<String> ids = ids();
                sender.sendMessage(Component.text(ids.isEmpty() ? "No hay cinematicas en plugins/Enzoland5Plugin/cinematics/."
                        : "Cinematicas: " + String.join(", ", ids), NamedTextColor.GRAY));
                return true;
            }

            if (args[0].equalsIgnoreCase("stop")) {
                if (args.length >= 2) {
                    Player target = Bukkit.getPlayerExact(args[1]);
                    if (target == null) {
                        sender.sendMessage(Component.text("Jugador no conectado: " + args[1], NamedTextColor.RED));
                        return true;
                    }
                    stop(target);
                } else {
                    stopAll();
                }
                sender.sendMessage(Component.text("Cinematica cortada.", NamedTextColor.GREEN));
                return true;
            }

            if (args[0].equalsIgnoreCase("play")) {
                if (args.length < 2) {
                    sender.sendMessage(Component.text("Uso: /cinematic play <id> [jugador...|all]", NamedTextColor.RED));
                    return true;
                }
                List<Player> targets = new ArrayList<>();
                Location here = null;
                if (args.length >= 3 && args[2].equalsIgnoreCase("here")) {
                    if (!(sender instanceof Player me)) {
                        sender.sendMessage(Component.text("\"here\" solo se puede usar desde el juego.", NamedTextColor.RED));
                        return true;
                    }
                    here = me.getLocation(); // la escena se arma desde donde estas parado, mirando hacia donde mirás
                    targets.addAll(Bukkit.getOnlinePlayers());
                } else if (args.length == 2 || args[2].equalsIgnoreCase("all")) {
                    targets.addAll(Bukkit.getOnlinePlayers());
                } else {
                    for (int i = 2; i < args.length; i++) {
                        Player p = Bukkit.getPlayerExact(args[i]);
                        if (p == null) {
                            sender.sendMessage(Component.text("Jugador no conectado: " + args[i], NamedTextColor.RED));
                            return true;
                        }
                        targets.add(p);
                    }
                }
                boolean ok = play(targets, args[1], null, here);
                sender.sendMessage(ok
                        ? Component.text("Cinematica " + args[1] + " iniciada para " + targets.size() + " jugador(es).", NamedTextColor.GREEN)
                        : Component.text("No se pudo iniciar: revisa que exista " + args[1] + ".json y que los jugadores no esten ya en una escena.", NamedTextColor.RED));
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
            if (args.length == 1) options.addAll(List.of("play", "stop", "list"));
            else if (args.length == 2 && args[0].equalsIgnoreCase("play")) options.addAll(ids());
            else if (args.length >= 3 && args[0].equalsIgnoreCase("play")) {
                options.add("all");
                options.add("here");
                for (Player p : Bukkit.getOnlinePlayers()) options.add(p.getName());
            } else if (args.length == 2 && args[0].equalsIgnoreCase("stop")) {
                for (Player p : Bukkit.getOnlinePlayers()) options.add(p.getName());
            }
            options.removeIf(o -> !o.toLowerCase().startsWith(last));
            return options;
        }
    }
}