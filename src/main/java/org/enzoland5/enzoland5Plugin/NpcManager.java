package org.enzoland5.enzoland5Plugin;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitRunnable;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * NPCs propios de Enzoland 5. Cada NPC es una entidad Mannequin (humanoide, con skin) que el cliente
 * anima con PAL igual que a un jugador.
 *
 * - Tipos: HERRERO, NIVELES, CAMPESINO e HISTORIA (ver NpcType).
 * - Los NPCs de historia (y cualquier otro) se manejan desde codigo con NpcHandle:
 *       plugin.getNpcs().getStoryNpc("rey").ifPresent(h -> h.teleport(loc).setInteractable(true));
 * - La creacion de la entidad esta aislada en spawnEntity()/applySettings(): si algun dia hay que cambiar
 *   de tecnologia (jugador falso, modelo propio), solo se toca eso.
 */
public class NpcManager implements Listener {

    /** Tipos de NPC. interactableByDefault = si al crearlo ya viene con la opcion de interactuar (tecla F). */
    public enum NpcType {
        HERRERO(true),      // tienda
        NIVELES(true),      // administra puntos de nivel y estadisticas
        CAMPESINO(false),   // ambiental: ruta propia, quizas algun dialogo suelto al pasar cerca
        HISTORIA(false);    // lo maneja el codigo de misiones (interactuable lo decide la mision)

        private final boolean interactableByDefault;

        NpcType(boolean interactableByDefault) { this.interactableByDefault = interactableByDefault; }

        public boolean interactableByDefault() { return interactableByDefault; }

        public static NpcType parse(String text) {
            try { return valueOf(text.toUpperCase(Locale.ROOT)); }
            catch (IllegalArgumentException e) { return null; }
        }
    }

    private static class Npc {
        String id, name, world;
        NpcType type = NpcType.CAMPESINO;
        boolean interactable;
        double x, y, z;
        float yaw;
        String skin;              // textura del resource pack/mod, ej. "enzoland-5-mod:npc/herrero"
        String model = "slim";    // "slim" (Alex, brazos finos) o "wide" (Steve)
        String dialogue;          // id del dialogo que se reproduce al interactuar (null = ninguno)
        transient UUID entityUuid;
    }

    private static final String PERMISSION = "enzoland5.npc.admin";
    private static final String CHANNEL_LIST = "enzoland5:npc_list";
    private static final double INTERACT_VALIDATE_RANGE = 4.0; // un poco mas que el radio del cliente, para tolerar latencia

    private final Enzoland5Plugin plugin;
    private final File file;
    private final Map<String, Npc> npcs = new LinkedHashMap<>();
    private final NamespacedKey idKey;

    public NpcManager(Enzoland5Plugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "npcs.yml");
        this.idKey = new NamespacedKey(plugin, "npc_id");
        load();
    }

    public void register() {
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL_LIST);
        plugin.getServer().getCommandMap().register("enzoland5", new NpcCommand());
        plugin.getServer().getPluginManager().registerEvents(this, plugin);

        ensureAllSpawned();
        // Mundos extra (por ejemplo los de Multiverse) pueden cargar despues del plugin: reintentar una vez.
        Bukkit.getScheduler().runTaskLater(plugin, this::ensureAllSpawned, 100L);

        // Red de seguridad: si por cualquier motivo una entidad desaparece, se vuelve a crear
        // (solo si su chunk esta cargado, para no forzar la carga de chunks cada vez).
        new BukkitRunnable() {
            @Override public void run() {
                for (Npc npc : npcs.values()) {
                    if (liveEntity(npc) != null) continue;
                    World world = Bukkit.getWorld(npc.world);
                    if (world == null) continue;
                    if (!world.isChunkLoaded((int) Math.floor(npc.x) >> 4, (int) Math.floor(npc.z) >> 4)) continue;
                    spawnEntity(npc);
                }
            }
        }.runTaskTimer(plugin, 600L, 600L);
    }

    private void ensureAllSpawned() {
        for (Npc npc : npcs.values()) {
            if (liveEntity(npc) == null) spawnEntity(npc);
        }
    }

    // ------------------------------------------------------------ proteccion: los NPCs no se pueden danar ni matar
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDamage(EntityDamageEvent event) {
        // invulnerable no alcanza: un jugador en creativo igual lo mata, y el combate propio le pega a cualquier LivingEntity.
        if (isNpc(event.getEntity())) event.setCancelled(true);
    }

    /** True si la entidad es uno de los NPCs de este manager. */
    public boolean isNpc(Entity entity) {
        return entity instanceof Mannequin m
                && m.getPersistentDataContainer().has(idKey, PersistentDataType.STRING);
    }

    // ------------------------------------------------------------ API para otros sistemas (misiones, tienda, niveles...)
    /** Acceso controlado a un NPC: permite leerlo y modificarlo sin tocar sus datos internos. */
    public class NpcHandle {
        private final Npc npc;

        private NpcHandle(Npc npc) { this.npc = npc; }

        public String id() { return npc.id; }
        public NpcType type() { return npc.type; }
        public String name() { return npc.name; }
        public boolean isInteractable() { return npc.interactable; }
        public String skin() { return npc.skin; }

        /** Ubicacion guardada del NPC (null si su mundo no esta cargado). */
        public Location location() {
            World w = Bukkit.getWorld(npc.world);
            return w == null ? null : new Location(w, npc.x, npc.y, npc.z, npc.yaw, 0f);
        }

        /** La entidad real, o null si no esta cargada ahora mismo. */
        public Mannequin entity() { return liveEntity(npc); }

        public String dialogue() { return npc.dialogue; }

        /** Dialogo que se reproduce al interactuar con este NPC (null para quitarlo). */
        public NpcHandle setDialogue(String dialogueId) {
            npc.dialogue = dialogueId;
            save();
            return this;
        }

        /** Gira al NPC para que mire hacia un punto (solo en horizontal). */
        public NpcHandle lookAt(Location target) {
            Mannequin live = liveEntity(npc);
            if (live == null || target == null) return this;
            Location here = live.getLocation();
            double dx = target.getX() - here.getX();
            double dz = target.getZ() - here.getZ();
            if (dx * dx + dz * dz < 0.0001) return this;
            live.setRotation((float) Math.toDegrees(Math.atan2(-dx, dz)), 0f);
            return this;
        }

        /** Vuelve a la orientacion guardada del NPC (la de cuando se creo o se movio). */
        public NpcHandle resetFacing() {
            Mannequin live = liveEntity(npc);
            if (live != null) live.setRotation(npc.yaw, 0f);
            return this;
        }

        public NpcHandle setName(String name) {
            npc.name = name;
            save();
            return this;
        }

        public NpcHandle setInteractable(boolean value) {
            npc.interactable = value;
            save();
            broadcastList();
            return this;
        }

        public NpcHandle setSkin(String texture, String model) {
            npc.skin = texture;
            npc.model = model;
            Mannequin live = liveEntity(npc);
            if (live != null) applySkin(live, npc);
            save();
            return this;
        }

        public NpcHandle teleport(Location loc) {
            moveNpc(npc, loc);
            return this;
        }

        /** Elimina el NPC del mundo y de npcs.yml. */
        public void remove() { NpcManager.this.remove(npc.id); }
    }

    public Optional<NpcHandle> get(String id) {
        Npc npc = npcs.get(id);
        return npc == null ? Optional.empty() : Optional.of(new NpcHandle(npc));
    }

    /** NPC de historia por id (vacio si no existe o si no es de tipo HISTORIA). */
    public Optional<NpcHandle> getStoryNpc(String id) {
        return get(id).filter(h -> h.type() == NpcType.HISTORIA);
    }

    public List<NpcHandle> byType(NpcType type) {
        List<NpcHandle> result = new ArrayList<>();
        for (Npc npc : npcs.values()) if (npc.type == type) result.add(new NpcHandle(npc));
        return result;
    }

    public List<NpcHandle> storyNpcs() { return byType(NpcType.HISTORIA); }

    /** Crea un NPC (o devuelve el que ya existe con ese id sin modificarlo). */
    public NpcHandle spawn(String id, NpcType type, String name, Location loc) {
        if (!isValidId(id)) throw new IllegalArgumentException("Id de NPC invalido: " + id);
        Npc existing = npcs.get(id);
        if (existing != null) return new NpcHandle(existing);
        return new NpcHandle(createNpc(id, type, name, loc));
    }

    // ------------------------------------------------------------ sincronizacion con el cliente
    private static boolean isValidId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]+");
    }

    /** Formato: uuidEntidad:idNpc:tipo:interactuable(0/1), separados por ';'. El cliente lo usa para el prompt de F y las animaciones. */
    private String buildListData() {
        StringBuilder sb = new StringBuilder();
        for (Npc npc : npcs.values()) {
            if (npc.entityUuid == null) continue;
            if (sb.length() > 0) sb.append(';');
            sb.append(npc.entityUuid).append(':').append(npc.id).append(':')
                    .append(npc.type.name().toLowerCase(Locale.ROOT)).append(':')
                    .append(npc.interactable ? 1 : 0);
        }
        return sb.toString();
    }

    private void sendList(Player player) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeString(out, buildListData());
        player.sendPluginMessage(plugin, CHANNEL_LIST, out.toByteArray());
    }

    private void broadcastList() {
        for (Player p : Bukkit.getOnlinePlayers()) sendList(p);
    }

    /** Lo llama Enzoland5Plugin cuando el cliente avisa que ya esta dentro del mundo. */
    public void onClientReady(Player player) {
        sendList(player);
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

    // ------------------------------------------------------------ interaccion (tecla F)
    /** Que pasa cuando un jugador interactua con un NPC. Se registra por tipo (tienda, niveles, dialogos...). */
    public interface InteractionHandler {
        void onInteract(Player player, NpcHandle npc);
    }

    private final Map<NpcType, InteractionHandler> interactionHandlers = new EnumMap<>(NpcType.class);

    /** Para conectar sistemas sin tocar esta clase: setInteractionHandler(NpcType.HERRERO, (player, npc) -> abrirTienda(player)); */
    public void setInteractionHandler(NpcType type, InteractionHandler handler) {
        interactionHandlers.put(type, handler);
    }

    /** El cliente manda el id del NPC; aca se valida todo de nuevo (nunca se confia en el cliente). */
    public void handleInteract(Player player, String npcId) {
        Npc npc = npcs.get(npcId);
        if (npc == null || !npc.interactable) return;
        Mannequin live = liveEntity(npc);
        if (live == null || !live.getWorld().equals(player.getWorld())) return;
        if (live.getLocation().distanceSquared(player.getLocation()) > INTERACT_VALIDATE_RANGE * INTERACT_VALIDATE_RANGE) return;

        DialogueManager dialogues = plugin.getDialogues();
        if (dialogues != null && dialogues.isInDialogue(player)) return; // ya esta hablando con alguien

        // Lo que pasa despues del dialogo (o directamente, si el NPC no tiene dialogo): tienda, niveles, etc.
        Runnable after = () -> {
            InteractionHandler handler = interactionHandlers.get(npc.type);
            if (handler != null) {
                handler.onInteract(player, new NpcHandle(npc));
                return;
            }
            // Mientras no haya tienda ni menu de niveles, un mensaje de prueba.
            String text = switch (npc.type) {
                case HERRERO -> "(la tienda todavia no esta implementada)";
                case NIVELES -> "(el menu de niveles todavia no esta implementado)";
                default -> "(este NPC todavia no tiene nada para ofrecer)";
            };
            player.sendMessage(Component.text("[" + npc.name + "] " + text, NamedTextColor.GRAY));
        };

        if (npc.dialogue != null && dialogues != null && dialogues.has(npc.dialogue)) {
            dialogues.start(player, npc.dialogue, npc.id, after);
        } else {
            after.run();
        }
    }

    // ------------------------------------------------------------ entidad
    private void spawnEntity(Npc npc) {
        World world = Bukkit.getWorld(npc.world);
        if (world == null) return;
        Location loc = new Location(world, npc.x, npc.y, npc.z, npc.yaw, 0f);
        world.getChunkAt(loc); // fuerza a cargar el chunk para poder ver entidades que ya haya ahi

        // Reutiliza la que ya exista de una ejecucion anterior (las entidades persisten en el mundo) y borra duplicadas.
        Mannequin found = null;
        for (Entity e : world.getNearbyEntities(loc, 3, 3, 3)) {
            if (!(e instanceof Mannequin m)) continue;
            String tag = m.getPersistentDataContainer().get(idKey, PersistentDataType.STRING);
            if (!npc.id.equals(tag)) continue;
            if (found == null) found = m;
            else m.remove();
        }

        if (found != null) {
            npc.entityUuid = found.getUniqueId();
            applySettings(found, npc);
            applySkin(found, npc);
            broadcastList();
            return;
        }

        Mannequin mannequin = world.spawn(loc, Mannequin.class, m -> {
            m.getPersistentDataContainer().set(idKey, PersistentDataType.STRING, npc.id);
            applySettings(m, npc);
        });
        npc.entityUuid = mannequin.getUniqueId();
        applySkin(mannequin, npc);
        broadcastList();
    }

    private void applySettings(Mannequin m, Npc npc) {
        m.setInvulnerable(true);
        m.setSilent(true);
        m.setPersistent(true);
        m.setRemoveWhenFarAway(false);
        m.setCanPickupItems(false);

        // El nombre del NPC es solo interno (comandos, dialogos): nunca se muestra sobre la cabeza.
        // No se le pone customName a la entidad, porque Minecraft lo muestra igual al apuntarle aunque no sea visible.
        m.customName(null);
        m.setCustomNameVisible(false);

        m.setImmovable(true);          // no se lo puede empujar
        m.setDescription(null);        // oculta el texto "NPC" que trae por defecto
    }

    /**
     * Skin propia, sin cuentas de Mojang: el Mannequin apunta a una textura del resource pack / mod.
     * "enzoland-5-mod:npc/herrero" = assets/enzoland-5-mod/textures/npc/herrero.png
     * Se aplica con el comando vanilla /data para no depender de la firma exacta de la API de Paper.
     */
    private void applySkin(Mannequin m, Npc npc) {
        if (npc.skin == null || npc.skin.isEmpty()) return;
        String cmd = "data merge entity " + m.getUniqueId()
                + " {profile:{texture:\"" + npc.skin + "\",model:\"" + npc.model + "\"}}";
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd);
    }

    private Mannequin liveEntity(Npc npc) {
        if (npc.entityUuid == null) return null;
        Entity e = Bukkit.getEntity(npc.entityUuid);
        return (e instanceof Mannequin m && m.isValid()) ? m : null;
    }

    // ------------------------------------------------------------ crear / mover / quitar
    private Npc createNpc(String id, NpcType type, String name, Location loc) {
        Npc npc = new Npc();
        npc.id = id;
        npc.type = type;
        npc.interactable = type.interactableByDefault();
        npc.name = name;
        npc.world = loc.getWorld().getName();
        npc.x = loc.getX(); npc.y = loc.getY(); npc.z = loc.getZ();
        npc.yaw = loc.getYaw();
        npcs.put(id, npc);
        spawnEntity(npc);
        save();
        return npc;
    }

    private void moveNpc(Npc npc, Location loc) {
        npc.world = loc.getWorld().getName();
        npc.x = loc.getX(); npc.y = loc.getY(); npc.z = loc.getZ();
        npc.yaw = loc.getYaw();
        Mannequin live = liveEntity(npc);
        if (live != null) live.teleport(loc);
        else spawnEntity(npc);
        save();
    }

    private boolean remove(String id) {
        Npc npc = npcs.remove(id);
        if (npc == null) return false;
        Mannequin live = liveEntity(npc);
        if (live != null) live.remove();
        save();
        broadcastList();
        return true;
    }

    // ------------------------------------------------------------ persistencia
    private void load() {
        if (!file.exists()) return;
        YamlConfiguration data = YamlConfiguration.loadConfiguration(file);
        for (String key : data.getKeys(false)) {
            Npc npc = new Npc();
            npc.id = key;
            npc.name = data.getString(key + ".name", key);
            npc.world = data.getString(key + ".world");
            npc.x = data.getDouble(key + ".x");
            npc.y = data.getDouble(key + ".y");
            npc.z = data.getDouble(key + ".z");
            npc.yaw = (float) data.getDouble(key + ".yaw");
            npc.skin = data.getString(key + ".skin", null);
            npc.model = data.getString(key + ".model", "slim");
            npc.dialogue = data.getString(key + ".dialogue", null);
            NpcType parsed = NpcType.parse(data.getString(key + ".type", "campesino"));
            npc.type = parsed != null ? parsed : NpcType.CAMPESINO;
            npc.interactable = data.getBoolean(key + ".interactable", npc.type.interactableByDefault());
            npcs.put(key, npc);
        }
    }

    private void save() {
        YamlConfiguration data = new YamlConfiguration();
        for (Npc npc : npcs.values()) {
            data.set(npc.id + ".name", npc.name);
            data.set(npc.id + ".type", npc.type.name().toLowerCase(Locale.ROOT));
            data.set(npc.id + ".interactable", npc.interactable);
            data.set(npc.id + ".world", npc.world);
            data.set(npc.id + ".x", npc.x);
            data.set(npc.id + ".y", npc.y);
            data.set(npc.id + ".z", npc.z);
            data.set(npc.id + ".yaw", npc.yaw);
            data.set(npc.id + ".skin", npc.skin);
            data.set(npc.id + ".model", npc.model);
            data.set(npc.id + ".dialogue", npc.dialogue);
        }
        try {
            plugin.getDataFolder().mkdirs();
            data.save(file);
        } catch (IOException e) {
            plugin.getLogger().warning("No se pudo guardar npcs.yml: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------ comando
    private class NpcCommand extends Command {

        NpcCommand() {
            super("npc");
            setDescription("Crea y administra NPCs");
            setUsage("/npc create <id> <tipo> [nombre...]  |  /npc remove <id>  |  /npc type <id> <tipo>  |  /npc interact <id> <true|false>"
                    + "  |  /npc name <id> <nombre...>  |  /npc skin <id> <textura> [slim|wide]  |  /npc dialogue <id> <dialogo|none>  |  /npc move <id>  |  /npc list");
            setPermission(PERMISSION);
        }

        private String validTypes() {
            return String.join(", ", Arrays.stream(NpcType.values()).map(t -> t.name().toLowerCase(Locale.ROOT)).toList());
        }

        @Override
        public boolean execute(CommandSender sender, String label, String[] args) {
            if (!testPermission(sender)) return true;
            if (args.length == 0) {
                sender.sendMessage(Component.text("Uso: " + getUsage(), NamedTextColor.RED));
                return true;
            }

            if (args[0].equalsIgnoreCase("list")) {
                if (npcs.isEmpty()) {
                    sender.sendMessage(Component.text("No hay NPCs.", NamedTextColor.YELLOW));
                } else {
                    for (Npc npc : npcs.values()) {
                        sender.sendMessage(Component.text(npc.id + " [" + npc.type.name().toLowerCase(Locale.ROOT) + "]"
                                + (npc.interactable ? " interactuable" : "") + (npc.dialogue != null ? " dialogo=" + npc.dialogue : "") + " (" + npc.name + ") en " + npc.world + " ("
                                + (int) npc.x + ", " + (int) npc.y + ", " + (int) npc.z + ")"
                                + (liveEntity(npc) == null ? " [sin entidad cargada]" : ""), NamedTextColor.GRAY));
                    }
                }
                return true;
            }

            if (args[0].equalsIgnoreCase("remove")) {
                if (args.length != 2) {
                    sender.sendMessage(Component.text("Uso: /npc remove <id>", NamedTextColor.RED));
                    return true;
                }
                boolean ok = remove(args[1]);
                sender.sendMessage(ok
                        ? Component.text("NPC " + args[1] + " eliminado.", NamedTextColor.GREEN)
                        : Component.text("No existe ese NPC: " + args[1], NamedTextColor.RED));
                return true;
            }

            if (args[0].equalsIgnoreCase("create")) {
                if (args.length < 3) {
                    sender.sendMessage(Component.text("Uso: /npc create <id> <tipo> [nombre...]  (tipos: " + validTypes() + ")", NamedTextColor.RED));
                    return true;
                }
                if (!(sender instanceof Player p)) {
                    sender.sendMessage(Component.text("Este comando lo tiene que ejecutar un jugador.", NamedTextColor.RED));
                    return true;
                }
                String id = args[1];
                if (!isValidId(id)) {
                    sender.sendMessage(Component.text("El id solo puede tener letras, numeros, _ y -.", NamedTextColor.RED));
                    return true;
                }
                if (npcs.containsKey(id)) {
                    sender.sendMessage(Component.text("Ya existe un NPC con ese id: " + id, NamedTextColor.RED));
                    return true;
                }
                NpcType type = NpcType.parse(args[2]);
                if (type == null) {
                    sender.sendMessage(Component.text("Tipo invalido: " + args[2] + " (validos: " + validTypes() + ")", NamedTextColor.RED));
                    return true;
                }
                String name = args.length > 3 ? String.join(" ", Arrays.copyOfRange(args, 3, args.length)) : id;
                createNpc(id, type, name, p.getLocation());
                sender.sendMessage(Component.text("NPC " + id + " creado como " + type.name().toLowerCase(Locale.ROOT) + ".", NamedTextColor.GREEN));
                return true;
            }

            if (args[0].equalsIgnoreCase("type")) {
                if (args.length != 3) {
                    sender.sendMessage(Component.text("Uso: /npc type <id> <tipo>  (tipos: " + validTypes() + ")", NamedTextColor.RED));
                    return true;
                }
                Npc npc = npcs.get(args[1]);
                if (npc == null) {
                    sender.sendMessage(Component.text("No existe ese NPC: " + args[1], NamedTextColor.RED));
                    return true;
                }
                NpcType type = NpcType.parse(args[2]);
                if (type == null) {
                    sender.sendMessage(Component.text("Tipo invalido: " + args[2] + " (validos: " + validTypes() + ")", NamedTextColor.RED));
                    return true;
                }
                npc.type = type;
                npc.interactable = type.interactableByDefault();
                save();
                broadcastList();
                sender.sendMessage(Component.text("NPC " + npc.id + " ahora es " + type.name().toLowerCase(Locale.ROOT)
                        + (npc.interactable ? " (interactuable)" : " (no interactuable)"), NamedTextColor.GREEN));
                return true;
            }

            if (args[0].equalsIgnoreCase("interact")) {
                if (args.length != 3 || !(args[2].equalsIgnoreCase("true") || args[2].equalsIgnoreCase("false"))) {
                    sender.sendMessage(Component.text("Uso: /npc interact <id> <true|false>", NamedTextColor.RED));
                    return true;
                }
                Npc npc = npcs.get(args[1]);
                if (npc == null) {
                    sender.sendMessage(Component.text("No existe ese NPC: " + args[1], NamedTextColor.RED));
                    return true;
                }
                npc.interactable = Boolean.parseBoolean(args[2]);
                save();
                broadcastList();
                sender.sendMessage(Component.text("NPC " + npc.id + (npc.interactable ? " ahora es interactuable." : " ya no es interactuable."), NamedTextColor.GREEN));
                return true;
            }

            if (args[0].equalsIgnoreCase("name")) {
                if (args.length < 3) {
                    sender.sendMessage(Component.text("Uso: /npc name <id> <nombre...>", NamedTextColor.RED));
                    return true;
                }
                Npc npc = npcs.get(args[1]);
                if (npc == null) {
                    sender.sendMessage(Component.text("No existe ese NPC: " + args[1], NamedTextColor.RED));
                    return true;
                }
                npc.name = String.join(" ", Arrays.copyOfRange(args, 2, args.length));
                Mannequin live = liveEntity(npc);
                if (live != null) applySettings(live, npc);
                save();
                sender.sendMessage(Component.text("Nombre interno actualizado (no se muestra sobre la cabeza).", NamedTextColor.GREEN));
                return true;
            }

            if (args[0].equalsIgnoreCase("skin")) {
                if (args.length < 3 || args.length > 4) {
                    sender.sendMessage(Component.text("Uso: /npc skin <id> <textura> [slim|wide]", NamedTextColor.RED));
                    return true;
                }
                Npc npc = npcs.get(args[1]);
                if (npc == null) {
                    sender.sendMessage(Component.text("No existe ese NPC: " + args[1], NamedTextColor.RED));
                    return true;
                }
                // Sin ":" se asume el mod propio: "herrero" -> enzoland-5-mod:npc/herrero (textures/npc/herrero.png)
                String texture = args[2].contains(":") ? args[2] : "enzoland-5-mod:npc/" + args[2];
                String model = args.length == 4 ? args[3].toLowerCase() : "slim";
                if (!model.equals("slim") && !model.equals("wide")) {
                    sender.sendMessage(Component.text("El modelo tiene que ser slim o wide.", NamedTextColor.RED));
                    return true;
                }
                new NpcHandle(npc).setSkin(texture, model);
                sender.sendMessage(Component.text("Skin asignada a " + npc.id + ": " + texture + " (" + model + ")", NamedTextColor.GREEN));
                return true;
            }

            if (args[0].equalsIgnoreCase("dialogue")) {
                if (args.length != 3) {
                    sender.sendMessage(Component.text("Uso: /npc dialogue <id> <dialogo|none>", NamedTextColor.RED));
                    return true;
                }
                Npc npc = npcs.get(args[1]);
                if (npc == null) {
                    sender.sendMessage(Component.text("No existe ese NPC: " + args[1], NamedTextColor.RED));
                    return true;
                }
                String dialogueId = args[2].equalsIgnoreCase("none") ? null : args[2];
                if (dialogueId != null && (plugin.getDialogues() == null || !plugin.getDialogues().has(dialogueId))) {
                    sender.sendMessage(Component.text("No existe ese dialogo: " + dialogueId + " (usa /dialogue list)", NamedTextColor.RED));
                    return true;
                }
                npc.dialogue = dialogueId;
                save();
                sender.sendMessage(Component.text(dialogueId == null
                        ? "NPC " + npc.id + " ya no tiene dialogo."
                        : "NPC " + npc.id + " ahora dice el dialogo " + dialogueId + " al interactuar.", NamedTextColor.GREEN));
                return true;
            }

            if (args[0].equalsIgnoreCase("anim")) {
                if (args.length == 3 && (args[2].equalsIgnoreCase("blacksmith") || args[2].equalsIgnoreCase("parar"))) {
                    Npc worker = npcs.get(args[1]);
                    Mannequin body = worker == null ? null : liveEntity(worker);
                    if (body == null) {
                        sender.sendMessage(Component.text("Ese NPC no existe o no esta cargado", NamedTextColor.RED));
                    } else if (args[2].equalsIgnoreCase("parar")) {
                        plugin.getNpcWork().stop(worker.id, body);
                    } else {
                        plugin.getNpcWork().start(worker.id, body, "blacksmith");
                    }
                    return true;
                }
                List<String> poses = List.of("stand", "walk", "sit", "sit_trone", "spawn");
                if (args.length != 3 || !poses.contains(args[2].toLowerCase(Locale.ROOT))) {
                    sender.sendMessage(Component.text("Uso: /npc anim <id> <" + String.join("|", poses) + ">", NamedTextColor.RED));
                    return true;
                }
                Npc npc = npcs.get(args[1]);
                Mannequin live = npc == null ? null : liveEntity(npc);
                if (live == null) {
                    sender.sendMessage(Component.text("Ese NPC no existe o no esta cargado: " + args[1], NamedTextColor.RED));
                    return true;
                }
                plugin.broadcastNpcAnimation(live.getUniqueId(), "rey:" + args[2].toLowerCase(Locale.ROOT));
                sender.sendMessage(Component.text("Animacion enviada a " + npc.id, NamedTextColor.GREEN));
                return true;
            }

            if (args[0].equalsIgnoreCase("move")) {
                if (args.length != 2) {
                    sender.sendMessage(Component.text("Uso: /npc move <id>", NamedTextColor.RED));
                    return true;
                }
                if (!(sender instanceof Player p)) {
                    sender.sendMessage(Component.text("Este comando lo tiene que ejecutar un jugador.", NamedTextColor.RED));
                    return true;
                }
                Npc npc = npcs.get(args[1]);
                if (npc == null) {
                    sender.sendMessage(Component.text("No existe ese NPC: " + args[1], NamedTextColor.RED));
                    return true;
                }
                moveNpc(npc, p.getLocation());
                sender.sendMessage(Component.text("NPC " + npc.id + " movido a tu posicion.", NamedTextColor.GREEN));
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
            List<String> typeNames = Arrays.stream(NpcType.values()).map(t -> t.name().toLowerCase(Locale.ROOT)).toList();
            if (args.length == 1) {
                options.addAll(List.of("create", "remove", "type", "interact", "name", "skin", "dialogue", "move", "list"));
            } else if (args.length == 2 && List.of("remove", "type", "interact", "name", "skin", "dialogue", "move").contains(args[0].toLowerCase())) {
                options.addAll(npcs.keySet());
            } else if (args.length == 3 && (args[0].equalsIgnoreCase("create") || args[0].equalsIgnoreCase("type"))) {
                options.addAll(typeNames);
            } else if (args.length == 3 && args[0].equalsIgnoreCase("interact")) {
                options.addAll(List.of("true", "false"));
            } else if (args.length == 3 && args[0].equalsIgnoreCase("dialogue")) {
                if (plugin.getDialogues() != null) options.addAll(plugin.getDialogues().ids());
                options.add("none");
            } else if (args.length == 4 && args[0].equalsIgnoreCase("skin")) {
                options.addAll(List.of("slim", "wide"));
            }
            options.removeIf(o -> !o.toLowerCase().startsWith(last));
            return options;
        }
    }
}
