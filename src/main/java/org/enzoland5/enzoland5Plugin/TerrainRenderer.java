package org.enzoland5.enzoland5Plugin;

import org.bukkit.Material;
import org.bukkit.World;

public final class TerrainRenderer {

    private static final int MAX_IMAGE_DIM = 128; // igual que el limite de los mapas vanilla

    private TerrainRenderer() {}

    public static byte[] renderZone(World world, double minX, double minZ, double maxX, double maxZ, int[] outSize) {
        double w = maxX - minX, h = maxZ - minZ;
        double longest = Math.max(w, h);
        double scale = Math.max(1.0, longest / MAX_IMAGE_DIM);

        int imgW = Math.min(MAX_IMAGE_DIM, Math.max(1, (int) Math.round(w / scale)));
        int imgH = Math.min(MAX_IMAGE_DIM, Math.max(1, (int) Math.round(h / scale)));

        byte[] indices = new byte[imgW * imgH];
        int[] heights = new int[imgW * imgH];
        float[][] tints = new float[imgW * imgH][];

        for (int j = 0; j < imgH; j++) {
            for (int i = 0; i < imgW; i++) {
                double wx = minX + (i + 0.5) * scale;
                double wz = minZ + (j + 0.5) * scale;
                var block = world.getHighestBlockAt((int) wx, (int) wz);
                indices[j * imgW + i] = (byte) materialToIndex(block.getType());
                heights[j * imgW + i] = block.getY();
                tints[j * imgW + i] = biomeTint(block.getBiome());
            }
        }

        byte[] out = new byte[imgW * imgH];
        for (int j = 0; j < imgH; j++) {
            for (int i = 0; i < imgW; i++) {
                int pos = j * imgW + i;
                int shade = 1; // normal
                if (i > 0) {
                    int prevHeight = heights[pos - 1];
                    int height = heights[pos];
                    if (height > prevHeight) shade = 2;      // mas alto que el vecino de al lado -> mas claro
                    else if (height < prevHeight) shade = 0; // mas bajo -> mas oscuro
                }
                out[pos] = (byte) ((shade << 4) | (indices[pos] & 0x0F));
            }
        }

        byte[] tintR = new byte[imgW * imgH];
        byte[] tintG = new byte[imgW * imgH];
        byte[] tintB = new byte[imgW * imgH];
        for (int p = 0; p < tints.length; p++) {
            tintR[p] = (byte) Math.round(Math.max(0, Math.min(2.0, tints[p][0])) * 100);
            tintG[p] = (byte) Math.round(Math.max(0, Math.min(2.0, tints[p][1])) * 100);
            tintB[p] = (byte) Math.round(Math.max(0, Math.min(2.0, tints[p][2])) * 100);
        }

        outSize[0] = imgW;
        outSize[1] = imgH;

        byte[] combined = new byte[out.length + tintR.length + tintG.length + tintB.length];
        System.arraycopy(out, 0, combined, 0, out.length);
        System.arraycopy(tintR, 0, combined, out.length, tintR.length);
        System.arraycopy(tintG, 0, combined, out.length * 2, tintG.length);
        System.arraycopy(tintB, 0, combined, out.length * 3, tintB.length);
        return combined;
    }

    // Coincide con el orden de PALETTE en ZoneTerrainClient.java (cliente) - no cambiar uno sin el otro.
    public static int materialToIndex(Material m) {
        String n = m.name();
        if (m == Material.WATER) return 5;
        if (m == Material.LAVA) return 11;
        if (m == Material.ICE || m == Material.PACKED_ICE || m == Material.BLUE_ICE) return 10;
        if (m == Material.GRASS_BLOCK) return 1;
        if (n.contains("DIRT") || n.contains("PODZOL") || n.contains("MYCELIUM")) return 2;
        if (n.contains("SAND")) return 4;
        if (n.contains("SNOW")) return 6;
        if (n.contains("LEAVES")) return 7;
        if (n.contains("LOG") || n.contains("WOOD") || n.contains("PLANKS") || n.contains("STEM") || n.contains("HYPHAE")) return 8;
        if (m == Material.GRAVEL) return 9;
        if (n.contains("NETHERRACK")) return 12;
        if (n.contains("END_STONE")) return 13;
        if (n.contains("TERRACOTTA")) return 14;
        if (m == Material.FARMLAND) return 15;
        if (n.contains("STONE") || n.contains("ANDESITE") || n.contains("DIORITE") || n.contains("GRANITE")
                || n.contains("DEEPSLATE") || n.contains("COBBLESTONE") || n.contains("BASALT")) return 3;
        return 0; // gris generico, cualquier cosa no contemplada
    }

    // Devuelve un multiplicador de tinte {rFactor, gFactor, bFactor} segun el bioma.
    // Solo afecta pasto/hojas/agua, que son los elementos que mas cambian de color por bioma en el juego real.
    public static float[] biomeTint(org.bukkit.block.Biome biome) {
        String n = biome.getKey().getKey().toUpperCase(java.util.Locale.ROOT);
        if (n.contains("SWAMP")) return new float[]{0.75f, 0.85f, 0.75f};      // pantano: verde apagado, grisaceo
        if (n.contains("DESERT") || n.contains("BADLANDS")) return new float[]{1.15f, 1.0f, 0.75f}; // desertico: amarillento
        if (n.contains("JUNGLE")) return new float[]{0.65f, 1.05f, 0.65f};     // jungla: verde intenso y oscuro
        if (n.contains("SAVANNA")) return new float[]{1.1f, 1.0f, 0.65f};      // sabana: amarillo-verdoso
        if (n.contains("SNOW") || n.contains("FROZEN") || n.contains("ICE") || n.contains("TUNDRA")) return new float[]{0.9f, 0.95f, 1.1f}; // frio: azulado
        if (n.contains("MUSHROOM")) return new float[]{0.8f, 0.6f, 0.9f};      // bioma de hongos: violaceo
        if (n.contains("DARK_FOREST")) return new float[]{0.6f, 0.75f, 0.6f};  // bosque oscuro: verde apagado y oscuro
        if (n.contains("MANGROVE")) return new float[]{0.7f, 0.9f, 0.7f};      // manglar: verde algo apagado
        return new float[]{1f, 1f, 1f}; // bioma comun (llanura, bosque normal, etc) -> sin cambio
    }
}