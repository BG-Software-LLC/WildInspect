package com.bgsoftware.wildinspect.utils;

import org.bukkit.Material;

import java.util.EnumSet;

public final class ItemUtils {

    private static final EnumSet<Material> CONTAINERS = EnumSet.noneOf(Material.class);

    static {
        addContainers("DISPENSER", "CHEST", "FURNACE", "BURNING_FURNACE", "TRAPPED_CHEST", "HOPPER", "DROPPER",
                "BREWING_STAND", "BARREL", "BLAST_FURNACE", "SMOKER", "LECTERN", "JUKEBOX", "CHISELED_BOOKSHELF",
                "DECORATED_POT", "CRAFTER");

        for (Material type : Material.values()) {
            String name = type.name();
            if (name.endsWith("SHULKER_BOX") || name.endsWith("COPPER_CHEST") || name.endsWith("_SHELF"))
                CONTAINERS.add(type);
        }
    }

    public static boolean isContainer(Material type) {
        return CONTAINERS.contains(type);
    }

    private static void addContainers(String... names) {
        for (String name : names) {
            Material type = Material.getMaterial(name);
            // Not all types exist in all versions.
            if (type != null)
                CONTAINERS.add(type);
        }
    }

}
