package dev.ijustseen.craftautocomplete.learn;

import dev.ijustseen.craftautocomplete.index.ItemTraits;
import dev.ijustseen.craftautocomplete.rank.GearKind;
import dev.ijustseen.craftautocomplete.rank.WorldSignals;
import net.fabricmc.fabric.api.event.client.player.ClientPlayerBlockBreakEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Reads {@link WorldSignals} from the client world. Death is tracked every tick; everything else
 * is read only when a suggestion is computed.
 */
public final class WorldSense {
    private static final double HOSTILE_RADIUS = 16d;
    private static final int DARK_BELOW = 8;
    private static final float LOW_HEALTH_BELOW = 8f;
    /** Share of durability used up before the held tool counts as nearly broken. */
    private static final double WORN_AT = 0.85d;
    /** Blocks of rock or soil above the eyes before the player counts as underground. */
    private static final int UNDERGROUND_DEPTH = 6;
    private static final double MINED_MEMORY_MS = 60_000d;

    private final Set<GearKind> aliveKinds = EnumSet.noneOf(GearKind.class);
    private final Set<GearKind> kindsAtDeath = EnumSet.noneOf(GearKind.class);
    private long deathAt;
    private boolean dead;
    private String minedWith = "";
    private long minedAt;

    public void register() {
        ClientPlayerBlockBreakEvents.AFTER.register((level, player, pos, state) -> onBlockBroken(state));
    }

    private void onBlockBroken(BlockState state) {
        String tool = toolFor(state);
        if (!tool.isEmpty()) {
            minedWith = tool;
            minedAt = System.currentTimeMillis();
        }
    }

    private static String toolFor(BlockState state) {
        if (state.is(BlockTags.MINEABLE_WITH_PICKAXE)) {
            return "pickaxe";
        }
        if (state.is(BlockTags.MINEABLE_WITH_AXE)) {
            return "axe";
        }
        if (state.is(BlockTags.MINEABLE_WITH_SHOVEL)) {
            return "shovel";
        }
        if (state.is(BlockTags.MINEABLE_WITH_HOE)) {
            return "hoe";
        }
        return "";
    }

    /** Call every client tick with the gear the player currently holds. */
    public void tick(LocalPlayer player, Map<GearKind, Integer> bestQuality, long now) {
        if (player == null) {
            return;
        }
        boolean dying = player.isDeadOrDying();
        if (dying && !dead) {
            deathAt = now;
            kindsAtDeath.clear();
            kindsAtDeath.addAll(aliveKinds);
        }
        dead = dying;
        if (!dying) {
            aliveKinds.clear();
            for (Map.Entry<GearKind, Integer> entry : bestQuality.entrySet()) {
                if (entry.getValue() > 0) {
                    aliveKinds.add(entry.getKey());
                }
            }
        }
    }

    public WorldSignals read(Minecraft client, Map<GearKind, Integer> bestQuality, long now) {
        LocalPlayer player = client.player;
        ClientLevel level = client.level;
        if (player == null || level == null) {
            return WorldSignals.NONE;
        }
        long sinceDeath = deathAt == 0L ? Long.MAX_VALUE : now - deathAt;
        Set<GearKind> lost = EnumSet.noneOf(GearKind.class);
        for (GearKind kind : kindsAtDeath) {
            if (bestQuality.getOrDefault(kind, 0) == 0) {
                lost.add(kind);
            }
        }
        int hostiles = level.getEntitiesOfClass(
                LivingEntity.class,
                player.getBoundingBox().inflate(HOSTILE_RADIUS),
                entity -> entity instanceof Enemy && entity.isAlive()
        ).size();
        BlockPos eyes = BlockPos.containing(player.getX(), player.getEyeY(), player.getZ());
        // Sea level misses caves inside mountains; the surface column above the player does not.
        int surface = level.getHeight(Heightmap.Types.WORLD_SURFACE, eyes.getX(), eyes.getZ());
        boolean underground = eyes.getY() < surface - UNDERGROUND_DEPTH && !level.canSeeSky(eyes);
        GearKind wornKind = null;
        int wornQuality = 0;
        ItemStack held = player.getMainHandItem();
        if (held.isDamageableItem() && held.getMaxDamage() > 0
                && held.getDamageValue() >= held.getMaxDamage() * WORN_AT) {
            wornKind = ItemTraits.gearKind(held.getItem());
            wornQuality = held.getMaxDamage();
        }
        return new WorldSignals(
                sinceDeath,
                Set.copyOf(lost),
                hostiles,
                level.isDarkOutside(),
                level.getMaxLocalRawBrightness(eyes) < DARK_BELOW,
                underground,
                wornKind,
                wornQuality,
                player.getHealth() < LOW_HEALTH_BELOW,
                level.dimension().identifier().toString(),
                minedWith,
                minedFade(now)
        );
    }

    private double minedFade(long now) {
        if (minedWith.isEmpty() || now - minedAt >= MINED_MEMORY_MS) {
            return 0d;
        }
        return 1d - (now - minedAt) / MINED_MEMORY_MS;
    }
}
