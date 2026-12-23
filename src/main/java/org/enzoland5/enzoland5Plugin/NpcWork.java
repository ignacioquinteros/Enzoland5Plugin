package org.enzoland5.enzoland5Plugin;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Mannequin;
import org.bukkit.inventory.ItemStack;

import java.util.HashMap;
import java.util.Map;

/** NPCs trabajando (por ahora el herrero). Reenvia la animacion para quienes entren despues. */
public class NpcWork {
    private final Enzoland5Plugin plugin;
    private final Map<String, String> working = new HashMap<>(); // id de NPC -> animacion

    public NpcWork(Enzoland5Plugin plugin) {
        this.plugin = plugin;
    }

    public void register() {
        Bukkit.getScheduler().runTaskTimer(plugin,
                () -> working.forEach((id, anim) -> send(id, "loop:" + anim)), 100L, 60L);
    }

    public void start(String npcId, Mannequin npc, String anim) {
        working.put(npcId, anim);
        npc.getEquipment().setItemInMainHand(new ItemStack(Material.MACE));
        send(npcId, "loop:" + anim);
    }

    public void stop(String npcId, Mannequin npc) {
        working.remove(npcId);
        npc.getEquipment().setItemInMainHand(null);
        plugin.broadcastNpcAnimation(npc.getUniqueId(), "loop:stop");
    }

    private void send(String npcId, String action) {
        plugin.getNpcs().get(npcId).ifPresent(handle -> {
            if (handle.entity() != null) plugin.broadcastNpcAnimation(handle.entity().getUniqueId(), action);
        });
    }
}