package org.enzoland5.enzoland5Plugin;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.SoundCategory;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.scheduler.BukkitTask;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Dialogos de NPCs: lineas con subtitulos, voz y gesto, que avanzan solas segun la duracion de cada linea.
 * Los dialogos viven en plugins/Enzoland5Plugin/dialogues/*.yml (cada clave de primer nivel es un dialogo).
 *
 * Desde codigo:  plugin.getDialogues().start(player, "id_dialogo", "id_npc", () -> abrirTienda(player));
 */
public class DialogueManager implements Listener {

    private record Line(String speaker, String text, String sound, int durationTicks, String animation) {}
    private record Dialogue(String id, List<Line> lines) {}

    private static class Session {
        final Player player;
        final Dialogue dialogue;
        final String npcId;        // puede ser null (dialogo sin NPC, ej. una voz en off)
        final Runnable onFinish;   // se ejecuta solo si el dialogo termino completo
        int index = 0;
        BukkitTask task;

        Session(Player player, Dialogue dialogue, String npcId, Runnable onFinish) {
            this.player = player; this.dialogue = dialogue; this.npcId = npcId; this.onFinish = onFinish;
        }
    }

    private static final String CHANNEL_LINE = "enzoland5:dialogue_line";
    private static final String PERMISSION = "enzoland5.dialogue.admin";

    private final Enzoland5Plugin plugin;
    private final File folder;
    private final Map<String, Dialogue> dialogues = new LinkedHashMap<>();
    private final Map<UUID, Session> sessions = new HashMap<>();

    public DialogueManager(Enzoland5Plugin plugin) {
        this.plugin = plugin;
        this.folder = new File(plugin.getDataFolder(), "dialogues");
    }

    public void register() {
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL_LINE);
        plugin.getServer().getCommandMap().register("enzoland5", new DialogueCommand());
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        reload();
    }

    // ------------------------------------------------------------ carga
    public void reload() {
        dialogues.clear();
        folder.mkdirs();
        File[] files = folder.listFiles((dir, name) -> name.endsWith(".yml"));
        if (files == null || files.length == 0) {
            writeExample();
            files = folder.listFiles((dir, name) -> name.endsWith(".yml"));
        }
        if (files == null) return;
        Arrays.sort(files);
        for (File f : files) loadFile(f);
        plugin.getLogger().info("Dialogos cargados: " + dialogues.size());
    }

    private void loadFile(File f) {
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(f);
        for (String id : yml.getKeys(false)) {
            List<Line> lines = new ArrayList<>();
            int n = 0;
            for (Map<?, ?> m : yml.getMapList(id + ".lines")) {
                n++;
                Object textObj = m.get("text");
                if (textObj == null || textObj.toString().isBlank()) {
                    plugin.getLogger().warning("Dialogo '" + id + "' (" + f.getName() + "), linea " + n + ": falta 'text', se ignora.");
                    continue;
                }
                String text = textObj.toString();
                String speaker = m.get("speaker") != null ? m.get("speaker").toString() : null;
                String sound = m.get("sound") != null ? m.get("sound").toString() : null;
                String animation = m.get("animation") != null ? m.get("animation").toString() : null;
                int ticks = (m.get("duration") instanceof Number num)
                        ? Math.max(10, (int) Math.round(num.doubleValue() * 20))
                        : estimateTicks(text);
                lines.add(new Line(speaker, text, sound, ticks, animation));
            }
            if (lines.isEmpty()) {
                plugin.getLogger().warning("Dialogo '" + id + "' (" + f.getName() + ") no tiene lineas validas, se ignora.");
                continue;
            }
            if (dialogues.containsKey(id)) plugin.getLogger().warning("Dialogo repetido '" + id + "': gana el de " + f.getName());
            dialogues.put(id, new Dialogue(id, lines));
        }
    }

    /** Si una linea no trae 'duration', se calcula segun el largo del texto (aprox. 14 letras por segundo + 1 s). */
    private int estimateTicks(String text) {
        double seconds = Math.max(2.0, text.length() / 14.0 + 1.0);
        return (int) Math.round(seconds * 20);
    }

    private void writeExample() {
        String example = """
                # Cada clave de primer nivel es un dialogo (su id). Podes tener varios por archivo.
                #   speaker:   quien habla (opcional; si falta, usa el nombre interno del NPC)
                #   text:      el subtitulo (obligatorio)
                #   sound:     sonido de voz de sounds.json del mod (opcional), ej. enzoland-5-mod:dialog.herrero_saludo_1
                #   duration:  segundos que dura la linea; poné la duracion del audio mas una pausa (si falta, se calcula por el largo del texto)
                #   animation: animacion del NPC exportada de Blockbench (opcional); conviene que su nombre empiece con "npc_"
                ejemplo_herrero:
                  lines:
                    - speaker: "Herrero"
                      text: "Bienvenido, viajero. Mis herramientas son las mejores de toda la region."
                      duration: 4.5
                    - text: "Si necesitas algo, solo dime."
                """;
        try {
            java.nio.file.Files.writeString(new File(folder, "ejemplo.yml").toPath(), example, StandardCharsets.UTF_8);
        } catch (IOException e) {
            plugin.getLogger().warning("No se pudo crear dialogues/ejemplo.yml: " + e.getMessage());
        }
    }

    public boolean has(String id) { return dialogues.containsKey(id); }
    public Set<String> ids() { return dialogues.keySet(); }
    public boolean isInDialogue(Player player) { return sessions.containsKey(player.getUniqueId()); }

    // ------------------------------------------------------------ reproduccion
    /**
     * Empieza un dialogo para un jugador. npcId puede ser null. onFinish se ejecuta solo si el dialogo llega al final
     * (si se corta con /dialogue stop, o el jugador se desconecta o muere, no se ejecuta).
     * Devuelve false si el dialogo no existe.
     */
    public boolean start(Player player, String dialogueId, String npcId, Runnable onFinish) {
        Dialogue dialogue = dialogues.get(dialogueId);
        if (dialogue == null) return false;

        Session previous = sessions.get(player.getUniqueId());
        if (previous != null) finish(previous, false);

        Session session = new Session(player, dialogue, npcId, onFinish);
        sessions.put(player.getUniqueId(), session);

        if (npcId != null) plugin.getNpcs().get(npcId).ifPresent(h -> h.lookAt(player.getLocation()));
        playNextLine(session);
        return true;
    }

    public void stop(Player player) {
        Session s = sessions.get(player.getUniqueId());
        if (s != null) finish(s, false);
    }

    private void playNextLine(Session session) {
        if (sessions.get(session.player.getUniqueId()) != session) return; // lo reemplazaron o lo cortaron
        if (!session.player.isOnline()) { finish(session, false); return; }
        if (session.index >= session.dialogue.lines().size()) { finish(session, true); return; }

        Line line = session.dialogue.lines().get(session.index++);
        Optional<NpcManager.NpcHandle> npc = session.npcId != null ? plugin.getNpcs().get(session.npcId) : Optional.empty();

        String speaker = line.speaker() != null ? line.speaker() : npc.map(NpcManager.NpcHandle::name).orElse("");
        sendLine(session.player, speaker, line.text(), line.durationTicks());

        if (line.sound() != null) {
            Location at = npc.map(NpcManager.NpcHandle::entity).map(e -> e.getLocation()).orElse(session.player.getLocation());
            session.player.playSound(at, line.sound(), SoundCategory.VOICE, 1.0f, 1.0f);
        }
        if (line.animation() != null) {
            npc.map(NpcManager.NpcHandle::entity).ifPresent(e -> plugin.broadcastNpcAnimation(e.getUniqueId(), line.animation()));
        }

        session.task = Bukkit.getScheduler().runTaskLater(plugin, () -> playNextLine(session), line.durationTicks());
    }

    private void finish(Session session, boolean completed) {
        if (session.task != null) session.task.cancel();
        sessions.remove(session.player.getUniqueId(), session);

        if (session.player.isOnline()) sendLine(session.player, "", "", 0); // texto vacio = ocultar subtitulos
        if (session.npcId != null) plugin.getNpcs().get(session.npcId).ifPresent(NpcManager.NpcHandle::resetFacing);

        if (completed && session.onFinish != null) session.onFinish.run();
    }

    // ------------------------------------------------------------ red
    private void sendLine(Player player, String speaker, String text, int durationTicks) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeString(out, speaker);
        writeString(out, text);
        writeVarInt(out, durationTicks);
        player.sendPluginMessage(plugin, CHANNEL_LINE, out.toByteArray());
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

    // ------------------------------------------------------------ eventos
    /** Durante el dialogo el jugador no se desplaza (puede girar la camara). */
    @EventHandler
    public void onMove(PlayerMoveEvent event) {
        if (!sessions.containsKey(event.getPlayer().getUniqueId())) return;
        Location from = event.getFrom(), to = event.getTo();
        if (to == null) return;
        if (from.getX() != to.getX() || from.getZ() != to.getZ()) {
            Location locked = to.clone();
            locked.setX(from.getX());
            locked.setZ(from.getZ());
            event.setTo(locked);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) { stop(event.getPlayer()); }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) { stop(event.getEntity()); }

    // ------------------------------------------------------------ comando
    private class DialogueCommand extends Command {

        DialogueCommand() {
            super("dialogue");
            setDescription("Reproduce y administra dialogos de NPCs");
            setUsage("/dialogue play <jugador> <id> [npcId]  |  /dialogue stop <jugador>  |  /dialogue list  |  /dialogue reload");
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
                sender.sendMessage(Component.text(dialogues.isEmpty() ? "No hay dialogos cargados."
                        : "Dialogos: " + String.join(", ", dialogues.keySet()), NamedTextColor.GRAY));
                return true;
            }

            if (args[0].equalsIgnoreCase("reload")) {
                reload();
                sender.sendMessage(Component.text("Dialogos recargados (" + dialogues.size() + ").", NamedTextColor.GREEN));
                return true;
            }

            if (args[0].equalsIgnoreCase("stop")) {
                if (args.length != 2) {
                    sender.sendMessage(Component.text("Uso: /dialogue stop <jugador>", NamedTextColor.RED));
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[1]);
                if (target == null) {
                    sender.sendMessage(Component.text("Jugador no conectado: " + args[1], NamedTextColor.RED));
                    return true;
                }
                stop(target);
                sender.sendMessage(Component.text("Dialogo cortado.", NamedTextColor.GREEN));
                return true;
            }

            if (args[0].equalsIgnoreCase("play")) {
                if (args.length < 3 || args.length > 4) {
                    sender.sendMessage(Component.text("Uso: /dialogue play <jugador> <id> [npcId]", NamedTextColor.RED));
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[1]);
                if (target == null) {
                    sender.sendMessage(Component.text("Jugador no conectado: " + args[1], NamedTextColor.RED));
                    return true;
                }
                boolean ok = start(target, args[2], args.length == 4 ? args[3] : null, null);
                sender.sendMessage(ok
                        ? Component.text("Dialogo " + args[2] + " iniciado para " + target.getName() + ".", NamedTextColor.GREEN)
                        : Component.text("No existe ese dialogo: " + args[2] + " (usa /dialogue list)", NamedTextColor.RED));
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
            if (args.length == 1) options.addAll(List.of("play", "stop", "list", "reload"));
            else if (args.length == 2 && (args[0].equalsIgnoreCase("play") || args[0].equalsIgnoreCase("stop")))
                for (Player p : Bukkit.getOnlinePlayers()) options.add(p.getName());
            else if (args.length == 3 && args[0].equalsIgnoreCase("play")) options.addAll(dialogues.keySet());
            options.removeIf(o -> !o.toLowerCase().startsWith(last));
            return options;
        }
    }
}