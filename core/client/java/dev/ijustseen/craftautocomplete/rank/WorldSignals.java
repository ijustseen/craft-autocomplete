package dev.ijustseen.craftautocomplete.rank;

import java.util.Set;

/**
 * What the world around the player looks like when the station opens. Read once per suggestion,
 * not per frame.
 *
 * @param sinceDeathMs time since the player last died, {@link Long#MAX_VALUE} when unknown
 * @param lostKinds gear kinds the player held before that death and no longer holds
 * @param hostiles hostile mobs within a short radius
 * @param night the sky is dark outside
 * @param dark the block light where the player stands is low
 * @param underground below sea level with no view of the sky
 * @param wornKind kind of the tool or weapon in the main hand when it is nearly broken, else null
 * @param wornQuality durability of that item when new, so a replacement is the same tier or better
 * @param lowHealth under four hearts
 * @param dimension dimension id, such as {@code minecraft:the_nether}
 * @param minedWith tool the last broken block wants: pickaxe, axe, shovel or hoe; empty when none
 * @param minedFade 1 right after that block broke, falling to 0 over a minute
 */
public record WorldSignals(
        long sinceDeathMs,
        Set<GearKind> lostKinds,
        int hostiles,
        boolean night,
        boolean dark,
        boolean underground,
        GearKind wornKind,
        int wornQuality,
        boolean lowHealth,
        String dimension,
        String minedWith,
        double minedFade
) {
    public static final WorldSignals NONE = new WorldSignals(
            Long.MAX_VALUE, Set.of(), 0, false, false, false, null, 0, false, "", "", 0d);
}
