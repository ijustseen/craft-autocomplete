package dev.ijustseen.craftautocomplete.rank;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * One-layer model: a recipe's score is the sum of weight times value over its active features.
 * Weights start at hand-set priors and the player's choices add a learned offset on top.
 *
 * <p>Feature names: {@code r:...} is a rule about the recipe (missing gear, repeat craft, ...),
 * {@code f:<family>} is a plain preference for a family, {@code <signal>*<family>} is a world
 * signal paired with a family, such as {@code hostile*gear:sword}.
 */
public final class CraftModel {
    /**
     * Step of one pairwise update before the sigmoid factor. One choice closes well under one
     * point of score, so a single accident never flips the order; two or three do.
     */
    public static final double LEARNING_RATE = 0.15d;
    /**
     * Rules are shared by every family: a player who prefers torches over a pickaxe must not
     * teach the model that swords matter less. Rules stay at their priors.
     */
    public static final double RULE_RATE = 0d;
    /**
     * World signals paired with a family learn at half speed: a choice made for a reason the
     * model cannot see should not be pinned on the rain or a zombie nearby.
     */
    public static final double SIGNAL_RATE = 0.5d;
    /**
     * How far a learned offset may move a weight from its prior. Below the gap between the
     * gear rules and filler, so habits reorder suggestions but never bury a missing pickaxe.
     */
    public static final double MAX_OFFSET = 4d;
    /**
     * Share of a touched offset removed by a full-size update. Scaled by the step, so a pair the
     * model already orders correctly neither teaches nor erodes anything: confirming a habit
     * must not wear it away, while contrary choices still pull old habits down.
     */
    public static final double DECAY = 0.05d;
    /** Offsets this small are dropped from the stored file. */
    public static final double PRUNE_BELOW = 0.01d;

    static final Map<String, Double> PRIORS = priors();

    private final Map<String, Double> learned;

    public CraftModel(Map<String, Double> learned) {
        this.learned = learned;
    }

    public static CraftModel priorsOnly() {
        return new CraftModel(new HashMap<>());
    }

    public double weight(String feature) {
        return PRIORS.getOrDefault(feature, 0d) + learned.getOrDefault(feature, 0d);
    }

    public double score(Features features) {
        double total = 0d;
        for (int index = 0; index < features.size(); index++) {
            total += weight(features.name(index)) * features.value(index);
        }
        return total;
    }

    /**
     * Pairwise logistic step: the player preferred {@code winner} over {@code loser}. A pair the
     * model already orders correctly by a wide margin barely moves anything.
     *
     * @param strength 1 for a clear choice, lower for a weak one such as plain Tab on the top pick
     * @return whether any weight changed
     */
    public boolean learnPair(Features winner, Features loser, double strength) {
        double margin = score(winner) - score(loser);
        double step = LEARNING_RATE * strength * (1d / (1d + Math.exp(margin)));
        if (step < 1e-6) {
            return false;
        }
        Map<String, Double> difference = new HashMap<>();
        for (int index = 0; index < winner.size(); index++) {
            difference.merge(winner.name(index), winner.value(index), Double::sum);
        }
        for (int index = 0; index < loser.size(); index++) {
            difference.merge(loser.name(index), -loser.value(index), Double::sum);
        }
        boolean changed = false;
        for (Map.Entry<String, Double> entry : difference.entrySet()) {
            double delta = entry.getValue();
            if (Math.abs(delta) < 1e-9) {
                continue;
            }
            String name = entry.getKey();
            double rate = rate(name);
            if (rate == 0d) {
                continue;
            }
            double next = learned.getOrDefault(name, 0d) * (1d - DECAY * step / LEARNING_RATE) + step * rate * delta;
            next = Math.max(-MAX_OFFSET, Math.min(MAX_OFFSET, next));
            learned.put(name, next);
            changed = true;
        }
        return changed;
    }

    private static double rate(String name) {
        if (name.startsWith("r:")) {
            return RULE_RATE;
        }
        if (name.startsWith("f:") || name.startsWith("at:") || name.startsWith("dim:")) {
            return 1d;
        }
        return SIGNAL_RATE;
    }

    public Map<String, Double> learned() {
        return learned;
    }

    /** Drops offsets too small to matter and clamps files written with a wider range. */
    public void prune() {
        learned.replaceAll((name, value) -> Math.max(-MAX_OFFSET, Math.min(MAX_OFFSET, value)));
        learned.values().removeIf(value -> Math.abs(value) < PRUNE_BELOW);
    }

    /** The largest contributions to a score, for the log. */
    public String explain(Features features, int limit) {
        List<int[]> order = new ArrayList<>();
        for (int index = 0; index < features.size(); index++) {
            order.add(new int[] {index});
        }
        order.sort((left, right) -> Double.compare(
                Math.abs(weight(features.name(right[0])) * features.value(right[0])),
                Math.abs(weight(features.name(left[0])) * features.value(left[0]))));
        StringBuilder text = new StringBuilder();
        for (int position = 0; position < Math.min(limit, order.size()); position++) {
            int index = order.get(position)[0];
            if (!text.isEmpty()) {
                text.append(' ');
            }
            text.append(features.name(index))
                    .append('=')
                    .append(String.format(java.util.Locale.ROOT, "%.2f", weight(features.name(index)) * features.value(index)));
        }
        return text.toString();
    }

    private static Map<String, Double> priors() {
        Map<String, Double> priors = new HashMap<>();
        // Rules carried over from the old ladder; one rung is about one point.
        priors.put("r:complete", 9d);
        priors.put("r:repeat", 8d);
        priors.put("r:smelter", 7d);
        priors.put("r:off_book_new", 6d);
        priors.put("r:gear_upgrade", 5d);
        priors.put("r:gear_priority", 0.1d);
        priors.put("r:essential_new", 4d);
        priors.put("r:hungry_food", 2.5d);
        priors.put("r:material", 2d);
        priors.put("r:food", 1d);
        priors.put("r:recency", 0.6d);
        priors.put("r:fill", 0.8d);
        priors.put("r:owned", -0.5d);
        priors.put("r:compression", -1.5d);
        priors.put("r:filler", 0.3d);
        priors.put("r:bulk", 2d);
        // World signals that hold for every player.
        priors.put("r:lost_on_death", 3d);
        priors.put("r:worn_replacement", 4.5d);
        priors.put("died*gear:pickaxe", 1d);
        priors.put("died*gear:sword", 1d);
        priors.put("died*gear:axe", 0.5d);
        priors.put("hostile*gear:sword", 2d);
        priors.put("hostile*gear:shield", 1.5d);
        for (String armor : new String[] {"helmet", "chestplate", "leggings", "boots"}) {
            priors.put("hostile*gear:" + armor, 0.8d);
            priors.put("low_health*gear:" + armor, 0.5d);
        }
        priors.put("night*bed", 3d);
        priors.put("night*item:minecraft:torch", 1d);
        priors.put("dark*item:minecraft:torch", 2d);
        priors.put("underground*item:minecraft:torch", 1.5d);
        priors.put("underground*gear:pickaxe", 0.8d);
        priors.put("low_health*food", 2d);
        // The block broken last says which tool the player is busy with.
        priors.put("mined_pickaxe*gear:pickaxe", 1d);
        priors.put("mined_axe*gear:axe", 1d);
        priors.put("mined_shovel*gear:shovel", 1d);
        priors.put("mined_hoe*gear:hoe", 0.5d);
        return Map.copyOf(priors);
    }
}
