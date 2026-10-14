package io.github.dcc5480.dragonbackup.platform;

/** Where a player stands: the block they are in and its dimension, as chunk commands name it. */
public final class Position {
    public final int x;
    public final int y;
    public final int z;
    /** "minecraft:overworld", "minecraft:the_nether", "twilightforest:twilight_forest", or before 1.13 "overworld", "the_nether", "the_end", "DIM7". */
    public final String dimension;

    public Position(int x, int y, int z, String dimension) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.dimension = dimension;
    }

    /** A dimension number of Minecraft 1.12 and older (Forge) as chunk commands name it. */
    public static String dimensionWord(int id) {
        return id == 0 ? "overworld" : id == -1 ? "the_nether" : id == 1 ? "the_end" : "DIM" + id;
    }

    /** A dimension's registry key printed by Minecraft 1.16+ ("ResourceKey[minecraft:dimension / minecraft:overworld]") as its id. */
    public static String fromKey(Object key) {
        String text = String.valueOf(key);
        int slash = text.lastIndexOf(" / ");
        return slash < 0 ? text : text.substring(slash + 3).replace("]", "").trim();
    }

    /** The dimension for messages: vanilla ones without "minecraft:". */
    public String dimensionName() {
        return dimension.startsWith("minecraft:") ? dimension.substring("minecraft:".length()) : dimension;
    }
}
