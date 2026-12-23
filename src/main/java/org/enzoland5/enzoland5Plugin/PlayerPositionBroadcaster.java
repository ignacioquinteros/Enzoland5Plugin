package org.enzoland5.enzoland5Plugin;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitRunnable;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** Le avisa a todos los clientes donde esta parado cada jugador conectado, para el mapa. */
public class PlayerPositionBroadcaster {

    private static final String CHANNEL = "enzoland5:player_positions";

    private final Enzoland5Plugin plugin;

    public PlayerPositionBroadcaster(Enzoland5Plugin plugin) {
        this.plugin = plugin;
    }

    public void register() {
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL);
        new BukkitRunnable() {
            @Override public void run() { broadcast(); }
        }.runTaskTimer(plugin, 20L, 20L); // una vez por segundo
    }

    private void broadcast() {
        if (Bukkit.getOnlinePlayers().isEmpty()) return;

        StringBuilder sb = new StringBuilder();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (sb.length() > 0) sb.append(';');
            sb.append(p.getUniqueId()).append(':').append(p.getName()).append(':')
                    .append(p.getWorld().getName()).append(':')
                    .append(p.getLocation().getX()).append(':').append(p.getLocation().getZ());
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeString(out, sb.toString());
        byte[] data = out.toByteArray();
        for (Player p : Bukkit.getOnlinePlayers()) p.sendPluginMessage(plugin, CHANNEL, data);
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
}