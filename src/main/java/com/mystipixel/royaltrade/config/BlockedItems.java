package com.mystipixel.royaltrade.config;

import com.mystipixel.royalcommon.items.UntradeableKeys;
import com.mystipixel.royaltrade.util.ItemContents;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * Items that may never be offered in a trade. Entries are a material name ({@code DRAGON_EGG}) or an
 * eco-item id ({@code ecoitems:soulbound_blade}), matched on the persistent-data identity tag so no
 * eco dependency is needed. Items carrying an {@link UntradeableKeys untradeable tag} are refused as
 * well. Containers are searched too.
 */
public final class BlockedItems {

    private final Set<Material> materials;
    private final List<String[]> ecoIds;   // {namespace, id}, both lower-case
    private final UntradeableKeys untradeable;

    private BlockedItems(Set<Material> materials, List<String[]> ecoIds, UntradeableKeys untradeable) {
        this.materials = materials;
        this.ecoIds = ecoIds;
        this.untradeable = untradeable;
    }

    public static BlockedItems parse(List<String> entries, Logger logger) {
        return parse(entries, List.of(), logger);
    }

    public static BlockedItems parse(List<String> entries, List<String> untradeableKeys, Logger logger) {
        Set<Material> materials = EnumSet.noneOf(Material.class);
        List<String[]> ecoIds = new ArrayList<>();
        for (String raw : entries) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String entry = raw.trim();
            if (entry.contains(":") && !entry.toLowerCase(Locale.ROOT).startsWith("minecraft:")) {
                String[] parts = entry.toLowerCase(Locale.ROOT).split(":", 2);
                // checked here once, or every click on an item with meta would throw
                if (NamespacedKey.fromString(parts[0] + ":item") == null || parts[1].isEmpty()) {
                    logger.warning("blocked-items entry '" + entry + "' is not a valid namespaced item id"
                            + " (lower-case letters, digits, '.', '_' and '-' before the colon); ignoring it.");
                    continue;
                }
                ecoIds.add(new String[]{parts[0], parts[1]});
                continue;
            }
            Material material = Material.matchMaterial(entry);
            if (material != null) {
                materials.add(material);
            } else {
                logger.warning("blocked-items entry '" + entry + "' is neither a material nor a"
                        + " namespaced item id; ignoring it.");
            }
        }
        return new BlockedItems(materials, List.copyOf(ecoIds), UntradeableKeys.parse(untradeableKeys, logger));
    }

    /** Why a stack may not be offered. */
    public enum Match {
        NONE,
        ITEM,
        /** It carries an untradeable tag, e.g. a RoyalJoin hotbar item. */
        UNTRADEABLE,
        /** Something inside it is, e.g. a shulker box or bundle carrying a blocked item. */
        CONTENTS
    }

    // bundles can sit in shulker boxes and nest, so one level is not enough; the cap bounds the work
    private static final int MAX_DEPTH = 8;

    /** Whether this stack, or anything packed inside it, may not be offered. */
    public Match check(ItemStack stack) {
        if (materials.isEmpty() && ecoIds.isEmpty() && untradeable.isEmpty()) {
            return Match.NONE;
        }
        if (untradeable.matches(stack)) {
            return Match.UNTRADEABLE;
        }
        if (matchesItself(stack)) {
            return Match.ITEM;
        }
        Predicate<ItemStack> blocked = inner -> untradeable.matches(inner) || matchesItself(inner);
        return contains(stack, blocked, 0) ? Match.CONTENTS : Match.NONE;
    }


    static boolean contains(ItemStack stack, Predicate<ItemStack> blocked, int depth) {
        if (depth >= MAX_DEPTH || stack == null || !stack.hasItemMeta()) {
            return false;
        }
        for (ItemStack inner : ItemContents.of(stack.getItemMeta())) {
            if (inner != null && (blocked.test(inner) || contains(inner, blocked, depth + 1))) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesItself(ItemStack stack) {
        if (materials.isEmpty() && ecoIds.isEmpty()) {
            return false;
        }
        if (stack == null || stack.getType().isAir()) {
            return false;
        }
        if (materials.contains(stack.getType())) {
            return true;
        }
        if (ecoIds.isEmpty() || !stack.hasItemMeta()) {
            return false;
        }
        PersistentDataContainer container = stack.getItemMeta().getPersistentDataContainer();
        for (String[] wanted : ecoIds) {
            String value = container.get(new NamespacedKey(wanted[0], "item"), PersistentDataType.STRING);
            if (value == null && wanted[0].equals("ecoitems")) {
                // Legacy EcoWeapons tag, as RoyalBank's requirement matching also tolerates.
                value = container.get(new NamespacedKey("ecoweapons", "weapon"), PersistentDataType.STRING);
            }
            if (value == null) {
                continue;
            }
            String normalized = value.toLowerCase(Locale.ROOT);
            if (normalized.equals(wanted[1]) || normalized.equals(wanted[0] + ":" + wanted[1])) {
                return true;
            }
        }
        return false;
    }
}
