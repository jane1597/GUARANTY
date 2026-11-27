package com.guaranteeddrops;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.living.LivingDropsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.registries.ForgeRegistries;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.packs.resources.Resource;

import java.io.BufferedReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Mobs always drop their rare drops. */
@Mod(GuaranteedDrops.ID)
public class GuaranteedDrops {
    public static final String ID = "guaranteeddrops";

    private static final ForgeConfigSpec SPEC;
    private static final ForgeConfigSpec.BooleanValue ENABLED;
    private static final ForgeConfigSpec.BooleanValue PLAYER_KILLS_ONLY;
    private static final ForgeConfigSpec.ConfigValue<List<? extends String>> DROPS;
    private static final ForgeConfigSpec.BooleanValue AUTO;
    private static final ForgeConfigSpec.ConfigValue<List<? extends String>> EXCLUDE;
    private static final Map<ResourceLocation, List<Object[]>> CACHE = new HashMap<>();

    static {
        ForgeConfigSpec.Builder b = new ForgeConfigSpec.Builder();
        ENABLED = b.comment("Turn the mod on or off").define("enabled", true);
        PLAYER_KILLS_ONLY = b.comment("Only when a player killed the mob (like normal rare drops)").define("playerKillsOnly", true);
        AUTO = b.comment("Read every mob's own loot table (vanilla AND modded mobs, e.g. NightfallCraft) and always drop the items that are only chance-based (random_chance conditions)")
                .define("autoFromLootTables", true);
        EXCLUDE = b.comment("Mobs that must NOT get automatic guaranteed drops, e.g. minecraft:zombie")
                .defineList("excludeMobs", Arrays.asList(), o -> o instanceof String);
        DROPS = b.comment("mob = item or mob = item*count. The item is added only if the mob did not already drop it.")
                .defineList("drops", Arrays.asList(
                        "minecraft:wither_skeleton = minecraft:wither_skeleton_skull",
                        "minecraft:rabbit = minecraft:rabbit_foot",
                        "minecraft:ghast = minecraft:ghast_tear",
                        "minecraft:blaze = minecraft:blaze_rod",
                        "minecraft:phantom = minecraft:phantom_membrane",
                        "minecraft:guardian = minecraft:prismarine_crystals",
                        "minecraft:magma_cube = minecraft:magma_cream",
                        "minecraft:slime = minecraft:slime_ball",
                        "minecraft:drowned = minecraft:copper_ingot",
                        "minecraft:zombified_piglin = minecraft:gold_ingot"
                ), o -> o instanceof String);
        SPEC = b.build();
    }

    public GuaranteedDrops() {
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, SPEC);
        MinecraftForge.EVENT_BUS.register(this);
    }

    @SubscribeEvent
    public void onDrops(LivingDropsEvent e) {
        if (!ENABLED.get()) return;
        LivingEntity mob = e.getEntity();
        if (mob.level().isClientSide) return;
        if (PLAYER_KILLS_ONLY.get() && !(e.getSource().getEntity() instanceof net.minecraft.world.entity.player.Player)) return;
        ResourceLocation id = ForgeRegistries.ENTITY_TYPES.getKey(mob.getType());
        if (id == null) return;
        if (AUTO.get() && !EXCLUDE.get().contains(id.toString())) auto(e, mob, id);
        for (String line : DROPS.get()) {
            try {
                String[] kv = line.split("=", 2);
                if (kv.length != 2 || !new ResourceLocation(kv[0].trim()).equals(id)) continue;
                String it = kv[1].trim();
                int count = 1;
                int star = it.indexOf('*');
                if (star > 0) {
                    count = Integer.parseInt(it.substring(star + 1).trim());
                    it = it.substring(0, star).trim();
                }
                Item item = ForgeRegistries.ITEMS.getValue(new ResourceLocation(it));
                if (item == null || item == net.minecraft.world.item.Items.AIR) continue;
                boolean has = e.getDrops().stream().anyMatch(d -> d.getItem().is(item));
                if (has) continue;
                e.getDrops().add(new ItemEntity(mob.level(), mob.getX(), mob.getY(), mob.getZ(), new ItemStack(item, count)));
            } catch (Exception ignored) {
            }
        }
    }

    // ---- automatic: guarantee the chance-based items of the mob's own loot table ----

    private void auto(LivingDropsEvent e, LivingEntity mob, ResourceLocation id) {
        try {
            ResourceLocation table = mob.getType().getDefaultLootTable();
            if (table == null || table.getPath().equals("empty")) return;
            MinecraftServer server = mob.getServer();
            if (server == null) return;
            List<Object[]> items = CACHE.get(table);
            if (items == null) {
                items = new ArrayList<>();
                read(server, table, false, items, new HashSet<>(), 0);
                CACHE.put(table, items);
            }
            for (Object[] it : items) {
                Item item = (Item) it[0];
                int count = (Integer) it[1];
                boolean has = e.getDrops().stream().anyMatch(d -> d.getItem().is(item));
                if (has) continue;
                e.getDrops().add(new ItemEntity(mob.level(), mob.getX(), mob.getY(), mob.getZ(), new ItemStack(item, count)));
            }
        } catch (Throwable t) {
            // never break a kill because of a strange loot table
        }
    }

    private static void read(MinecraftServer server, ResourceLocation table, boolean force, List<Object[]> out, Set<ResourceLocation> seen, int depth) {
        if (depth > 6 || !seen.add(table)) return;
        ResourceLocation file = new ResourceLocation(table.getNamespace(), "loot_tables/" + table.getPath() + ".json");
        Optional<Resource> res = server.getResourceManager().getResource(file);
        if (res.isEmpty()) return;
        try (BufferedReader r = res.get().openAsReader()) {
            JsonObject root = JsonParser.parseReader(r).getAsJsonObject();
            if (!root.has("pools")) return;
            for (JsonElement pe : root.getAsJsonArray("pools")) {
                JsonObject pool = pe.getAsJsonObject();
                boolean rare = force || chance(pool);
                if (!pool.has("entries")) continue;
                for (JsonElement ee : pool.getAsJsonArray("entries")) walk(server, ee.getAsJsonObject(), rare, out, seen, depth);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void walk(MinecraftServer server, JsonObject en, boolean rare, List<Object[]> out, Set<ResourceLocation> seen, int depth) {
        rare |= chance(en);
        String type = en.has("type") ? en.get("type").getAsString() : "";
        int colon = type.indexOf(':');
        if (colon >= 0) type = type.substring(colon + 1);
        switch (type) {
            case "item" -> {
                if (!rare || !en.has("name")) return;
                Item item = ForgeRegistries.ITEMS.getValue(new ResourceLocation(en.get("name").getAsString()));
                if (item == null || item == net.minecraft.world.item.Items.AIR) return;
                for (Object[] o : out) if (o[0] == item) return;
                out.add(new Object[]{item, count(en)});
            }
            case "loot_table" -> {
                if (en.has("name")) read(server, new ResourceLocation(en.get("name").getAsString()), rare, out, new HashSet<>(seen), depth + 1);
            }
            case "alternatives" -> {
                // only one child can drop (e.g. raw OR cooked meat): use the first one
                if (en.has("children") && en.getAsJsonArray("children").size() > 0)
                    walk(server, en.getAsJsonArray("children").get(0).getAsJsonObject(), rare, out, seen, depth);
            }
            case "group", "sequence" -> {
                if (en.has("children"))
                    for (JsonElement c : en.getAsJsonArray("children")) walk(server, c.getAsJsonObject(), rare, out, seen, depth);
            }
            default -> {
            }
        }
    }

    /** the pool or entry only drops by chance (random_chance, random_chance_with_looting, ...) */
    private static boolean chance(JsonObject o) {
        if (!o.has("conditions")) return false;
        for (JsonElement c : o.getAsJsonArray("conditions")) {
            if (c.isJsonObject() && c.getAsJsonObject().has("condition")
                    && c.getAsJsonObject().get("condition").getAsString().contains("random_chance")) return true;
        }
        return false;
    }

    private static int count(JsonObject en) {
        try {
            if (en.has("functions")) {
                for (JsonElement f : en.getAsJsonArray("functions")) {
                    JsonObject fo = f.getAsJsonObject();
                    if (fo.has("function") && fo.get("function").getAsString().contains("set_count") && fo.has("count")) {
                        JsonElement c = fo.get("count");
                        if (c.isJsonPrimitive()) return Math.max(1, c.getAsInt());
                        if (c.isJsonObject() && c.getAsJsonObject().has("min")) return Math.max(1, (int) c.getAsJsonObject().get("min").getAsFloat());
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return 1;
    }
}
