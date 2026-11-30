package dev.ijustseen.craftautocomplete.learn;

import dev.ijustseen.craftautocomplete.rank.Features;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Choices made while one station screen is open, turned into training pairs when it closes.
 *
 * <p>Taking 64 bricks one click at a time is one choice, not 64: pairs are keyed by recipe, so
 * repeats only keep the strongest version. A recipe passed over and then crafted later in the
 * same session was not rejected, only postponed (chest first, pickaxe five seconds later), so
 * pairs against it are dropped. Several different crafts in one visit damp each other by the
 * square root of their number: a chest, torches and a pickaxe are three real decisions, yet
 * they were made in one sitting and should not count as three separate visits.
 */
public final class CraftSession {
    private final Map<String, Pair> pairs = new LinkedHashMap<>();
    private final Map<Integer, Outcome> crafted = new HashMap<>();
    private int undone;

    /** How a recipe ended up crafted, counted in the export to judge how often the model was right. */
    public enum Outcome {
        TAB_ACCEPTED,
        MANUAL_AS_SUGGESTED,
        MANUAL_OVERRIDE
    }

    public void prefer(int winnerId, Features winner, int loserId, Features loser, double strength) {
        if (winner == null || loser == null || winnerId == loserId) {
            return;
        }
        pairs.merge(winnerId + ">" + loserId, new Pair(winnerId, winner, loserId, loser, strength),
                (old, fresh) -> fresh.strength >= old.strength ? fresh : old);
    }

    public void crafted(int recipeId, Outcome outcome) {
        crafted.putIfAbsent(recipeId, outcome);
    }

    /** Tab placed a recipe and the player took it back out. */
    public void undone() {
        undone++;
    }

    public boolean isEmpty() {
        return pairs.isEmpty();
    }

    public void flush(PlayerWeights weights) {
        double share = 1d / Math.sqrt(Math.max(1, crafted.size()));
        for (Outcome outcome : crafted.values()) {
            weights.count(outcome);
        }
        weights.countUndone(undone);
        for (Pair pair : pairs.values()) {
            if (crafted.containsKey(pair.loserId)) {
                continue;
            }
            weights.prefer(pair.winner, pair.loser, pair.strength * share);
        }
        pairs.clear();
        crafted.clear();
        undone = 0;
        weights.saveIfDirty();
    }

    private record Pair(int winnerId, Features winner, int loserId, Features loser, double strength) {}
}
