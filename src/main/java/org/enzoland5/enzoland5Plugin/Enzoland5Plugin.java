package org.enzoland5.enzoland5Plugin;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.PluginMessageListener;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

public class Enzoland5Plugin extends JavaPlugin implements PluginMessageListener, Listener {

    private CombatManager combat;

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

    private NpcWork npcWork;

    private CartManager carts;

    NpcWork getNpcWork() { return npcWork; }

    @Override
    public void onEnable() {
        getServer().getMessenger().registerIncomingPluginChannel(this, "enzoland5:test", this);
        getServer().getMessenger().registerIncomingPluginChannel(this, "enzoland5:player_action", this);
        // Este es para ENVIAR mensajes a los clientes (broadcast de acciones).
        getServer().getMessenger().registerOutgoingPluginChannel(this, "enzoland5:player_action_broadcast");
        getServer().getPluginManager().registerEvents(this, this);
        combat = new CombatManager(this);
        combat.register();
        getServer().getPluginManager().registerEvents(new FixedLoadoutListener(this), this);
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
        new RangedSkills(this).register();
        npcWork = new NpcWork(this);
        npcWork.register();
        carts = new CartManager(this);
        carts.register();
        new CanidManager(this, combat).register();
        if (getServer().getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            new EnzoPlaceholders(this).register();
            getLogger().info("Placeholders de Enzoland registrados.");
        }
        getLogger().info("Canales de red y eventos registrados.");
    }

    @Override
    public void onDisable() {
        if (routes != null) routes.shutdown(); if (carts != null) carts.shutdown();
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

        combat.handleAction(player, action, targetUuid);
    }

    // Le avisa a TODOS los jugadores conectados, MENOS al que hizo la
    // acción (él ya la ve reflejada localmente, no hace falta avisarle
    // de sí mismo).
    void broadcastActionToOthers(Player sender, String action) {
        byte[] data = construirMensajeBroadcast(sender.getUniqueId().toString(), action);

        for (Player otherPlayer : getServer().getOnlinePlayers()) {
            if (!otherPlayer.getUniqueId().equals(sender.getUniqueId())) {
                otherPlayer.sendPluginMessage(this, "enzoland5:player_action_broadcast", data);
            }
        }
    }

    @EventHandler
    public void onPlayerQuit(org.bukkit.event.player.PlayerQuitEvent event) {
        broadcastActionToOthers(event.getPlayer(), "book_close");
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