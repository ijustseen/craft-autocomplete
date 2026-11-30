package dev.ijustseen.craftautocomplete.rank;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Orders an already bounded set of craftable recipes by {@link CraftModel} score.
 * Retrieval and {@code canCraft} stay outside: this only describes and orders.
 */
public final class SuggestionRanker {
    public static final double RECENCY_WINDOW_MS = 60_000d;
    public static final double RECENCY_TAU_MS = 20_000d;
    public static final long REPEAT_WINDOW_MS = 10_000L;
    /** A death counts as recent for this long, fading linearly. */
    public static final double DEATH_WINDOW_MS = 300_000d;
    public static final int HOSTILES_FOR_FULL_SIGNAL = 3;
    /** Ingredients this fresh make even a building block worth showing. */
    public static final double FRESH_ENOUGH = 0.5d;
    /** A family the player has chosen this often is worth showing without any rule. */
    public static final double LIKED_FAMILY = 0.5d;
    /** Below this many crafts' worth of ingredients there is no surplus. */
    public static final double BULK_FROM_CRAFTS = 4d;
    /** Surplus is full at {@code BULK_FROM_CRAFTS * 2^BULK_DOUBLINGS} crafts: 32. */
    public static final double BULK_DOUBLINGS = 3d;

    public record Candidate(RecipeFacts facts, GridMatch match, int sourceIndex) {
        public Candidate(RecipeFacts facts, GridMatch match) {
            this(facts, match, -1);
        }

        Candidate at(int index) {
            return new Candidate(facts, match, index);
        }
    }

    /**
     * @param bestQuality highest durability owned per gear kind
     * @param smeltNeed the player holds an item that smelts into a gear material
     * @param hungry the hunger bar has dropped enough that food should come before materials
     * @param carriedItem item on the cursor, -1 when empty; it is what the player is about to place
     * @param partial the grid already holds items the player placed
     * @param station crafting, furnace, blast_furnace or smoker
     */
    public record Context(
            Map<Integer, Integer> inventory,
            Map<Integer, Long> recentTimes,
            Map<GearKind, Integer> bestQuality,
            boolean smeltNeed,
            boolean hungry,
            int carriedItem,
            int lastCraftItem,
            long lastCraftTime,
            long nowMillis,
            boolean partial,
            String station,
            WorldSignals world,
            CraftModel model
    ) {}

    /**
     * @param shown false for filler hidden behind useful suggestions; it is still scored so a
     *              manual craft of it can be learned
     */
    public record Scored(int index, ScoreBreakdown score, boolean shown) {}

    private SuggestionRanker() {}

    public static List<Scored> rank(List<Candidate> candidates, Context context) {
        candidates = usingCarried(candidates, context.carriedItem());
        CraftModel model = context.model() == null ? CraftModel.priorsOnly() : context.model();
        int size = candidates.size();
        Map<GearKind, Integer> bestUpgrade = new EnumMap<>(GearKind.class);
        for (Candidate candidate : candidates) {
            RecipeFacts facts = candidate.facts();
            if (isUpgrade(facts, context)) {
                bestUpgrade.merge(facts.gearKind(), facts.quality(), Math::max);
            }
        }
        Features[] features = new Features[size];
        boolean[] useful = new boolean[size];
        boolean anyUseful = false;
        for (int index = 0; index < size; index++) {
            features[index] = new Features();
            useful[index] = describe(candidates.get(index), context, model, bestUpgrade, features[index]);
            anyUseful |= useful[index];
        }
        List<Scored> scored = new ArrayList<>(size);
        for (int index = 0; index < size; index++) {
            boolean shown = true;
            if (context.partial()) {
                // A finished grid wins unless it is filler and the placed items also start something useful.
                GridMatch match = candidates.get(index).match();
                if (match != null && match.exact() && (useful[index] || !anyUseful)) {
                    features[index].add("r:complete", 1d);
                }
            } else if (anyUseful && !useful[index]) {
                shown = false;
            }
            scored.add(new Scored(index, new ScoreBreakdown(model.score(features[index]), features[index]), shown));
        }
        List<Candidate> ordered = candidates;
        scored.sort(Comparator
                .comparingDouble((Scored entry) -> entry.score().total()).reversed()
                .thenComparingInt(entry -> ordered.get(entry.index()).facts().displayId()));
        List<Scored> remapped = new ArrayList<>(scored.size());
        for (Scored entry : scored) {
            remapped.add(new Scored(ordered.get(entry.index()).sourceIndex, entry.score(), entry.shown()));
        }
        return remapped;
    }

    /**
     * Fills the features of one recipe.
     *
     * @return whether a rule other than filler applies, so the recipe is worth showing
     */
    private static boolean describe(
            Candidate candidate,
            Context context,
            CraftModel model,
            Map<GearKind, Integer> bestUpgrade,
            Features out
    ) {
        RecipeFacts facts = candidate.facts();
        WorldSignals world = context.world() == null ? WorldSignals.NONE : context.world();
        int owned = context.inventory().getOrDefault(facts.outputItem(), 0);
        boolean repeat = isRepeat(facts, context);
        boolean gear = facts.gearKind() != null;
        boolean useful = false;
        boolean wanted = !gear && owned == 0;

        if (repeat) {
            out.add("r:repeat", 1d);
            useful = true;
        }
        if (facts.smelter() && owned == 0 && context.smeltNeed()) {
            out.add("r:smelter", 1d);
            useful = true;
        }
        if (facts.offBook() && owned == 0 && !facts.bulkCompression()) {
            out.add("r:off_book_new", 1d);
            useful = true;
        }
        if (gear && isUpgrade(facts, context) && facts.quality() == bestUpgrade.get(facts.gearKind())) {
            out.add("r:gear_upgrade", 1d);
            out.add("r:gear_priority", facts.gearKind().priority());
            useful = true;
            wanted = true;
        }
        if (gear && facts.gearKind() == world.wornKind() && facts.quality() >= world.wornQuality()) {
            out.add("r:worn_replacement", 1d);
            useful = true;
            wanted = true;
        }
        double deathFade = deathFade(world);
        if (gear && deathFade > 0d && world.lostKinds().contains(facts.gearKind()) && isUpgrade(facts, context)) {
            out.add("r:lost_on_death", deathFade);
            useful = true;
            wanted = true;
        }
        if (facts.essential() && owned == 0) {
            out.add("r:essential_new", 1d);
            useful = true;
        }
        if (facts.food()) {
            out.add("r:food", 1d);
            if (context.hungry()) {
                out.add("r:hungry_food", 1d);
            }
            useful = true;
        }
        if (facts.feedsUseful() > 0 && !facts.bulkCompression() && owned < facts.outputMaxStack()) {
            out.add("r:material", 1d);
            useful = true;
        }
        // Four stacks of cobble say the player came back from digging and will build, not tool up.
        double bulk = facts.bulkCompression() ? 0d : bulk(facts, context.inventory());
        if (bulk > 0d && !gear) {
            out.add("r:bulk", bulk);
            useful = true;
        }
        double recency = recency(facts, context);
        out.add("r:recency", recency);
        out.add("r:fill", candidate.match() == null ? 0d : candidate.match().fill());
        if (owned > 0 && !repeat) {
            out.add("r:owned", 1d);
        }
        if (facts.bulkCompression()
                && facts.bulkItem() >= 0
                && context.inventory().getOrDefault(facts.bulkItem(), 0) < facts.bulkPenaltyBelow()) {
            out.add("r:compression", 1d);
        }
        String family = facts.family();
        // Stairs from cobble just mined, or a family this player keeps making, is not filler.
        if (recency > FRESH_ENOUGH || model.weight("f:" + family) > LIKED_FAMILY) {
            useful = true;
        }
        if (!useful && owned == 0) {
            out.add("r:filler", 1d);
        }

        out.add("f:" + family, 1d);
        out.add("at:" + context.station() + "*" + family, 1d);
        if (!world.dimension().isEmpty()) {
            out.add("dim:" + world.dimension() + "*" + family, 1d);
        }
        if (context.hungry()) {
            out.add("hungry*" + family, 1d);
        }
        out.add("bulk*" + family, bulk);
        if (wanted) {
            out.add("died*" + family, deathFade);
            out.add("hostile*" + family, Math.min(1d, world.hostiles() / (double) HOSTILES_FOR_FULL_SIGNAL));
            out.add("night*" + family, world.night() ? 1d : 0d);
            out.add("dark*" + family, world.dark() ? 1d : 0d);
            out.add("underground*" + family, world.underground() ? 1d : 0d);
            out.add("low_health*" + family, world.lowHealth() ? 1d : 0d);
            if (!world.minedWith().isEmpty()) {
                out.add("mined_" + world.minedWith() + "*" + family, world.minedFade());
            }
        }
        return useful;
    }

    /** 1 right after a death, 0 once {@link #DEATH_WINDOW_MS} has passed or when there was none. */
    private static double deathFade(WorldSignals world) {
        if (world.sinceDeathMs() < 0L || world.sinceDeathMs() >= DEATH_WINDOW_MS) {
            return 0d;
        }
        return 1d - world.sinceDeathMs() / DEATH_WINDOW_MS;
    }

    private static boolean isUpgrade(RecipeFacts facts, Context context) {
        return facts.gearKind() != null
                && facts.quality() > context.bestQuality().getOrDefault(facts.gearKind(), 0);
    }

    /**
     * Keeps only recipes that use the item on the cursor, when there are any.
     * Indexes in the result still point into the caller's list.
     */
    private static List<Candidate> usingCarried(List<Candidate> candidates, int carriedItem) {
        List<Candidate> all = new ArrayList<>(candidates.size());
        List<Candidate> using = new ArrayList<>();
        for (int index = 0; index < candidates.size(); index++) {
            Candidate candidate = candidates.get(index).at(index);
            all.add(candidate);
            if (carriedItem >= 0 && mentions(candidate.facts(), carriedItem)) {
                using.add(candidate);
            }
        }
        return using.isEmpty() ? all : using;
    }

    private static boolean mentions(RecipeFacts facts, int itemId) {
        for (int[] ingredient : facts.ingredients()) {
            if (Arrays.binarySearch(ingredient, itemId) >= 0) {
                return true;
            }
        }
        return false;
    }

    private static double recency(RecipeFacts facts, Context context) {
        if (context.carriedItem() >= 0 && mentions(facts, context.carriedItem())) {
            return 1d;
        }
        double recency = 0d;
        for (int[] ingredient : facts.ingredients()) {
            recency = Math.max(recency, bestRecency(ingredient, context.recentTimes(), context.nowMillis()));
        }
        return recency;
    }

    /**
     * 0 below {@link #BULK_FROM_CRAFTS} crafts' worth of ingredients, rising by a third per
     * doubling, 1 from 32 crafts. Identical cells are one ingredient needed several times.
     */
    static double bulk(RecipeFacts facts, Map<Integer, Integer> inventory) {
        int[][] cells = facts.ingredients();
        if (cells.length == 0) {
            return 0d;
        }
        double crafts = Double.MAX_VALUE;
        boolean[] counted = new boolean[cells.length];
        for (int index = 0; index < cells.length; index++) {
            if (counted[index]) {
                continue;
            }
            int needed = 0;
            for (int other = index; other < cells.length; other++) {
                if (!counted[other] && Arrays.equals(cells[index], cells[other])) {
                    counted[other] = true;
                    needed++;
                }
            }
            long available = 0L;
            for (int itemId : cells[index]) {
                available += inventory.getOrDefault(itemId, 0);
            }
            crafts = Math.min(crafts, available / (double) needed);
        }
        if (crafts <= BULK_FROM_CRAFTS) {
            return 0d;
        }
        return Math.min(1d, Math.log(crafts / BULK_FROM_CRAFTS) / Math.log(2d) / BULK_DOUBLINGS);
    }

    private static boolean isRepeat(RecipeFacts facts, Context context) {
        return context.lastCraftItem() == facts.outputItem()
                && context.lastCraftTime() > 0L
                && context.nowMillis() - context.lastCraftTime() < REPEAT_WINDOW_MS;
    }

    private static double bestRecency(int[] acceptedItems, Map<Integer, Long> recentTimes, long nowMillis) {
        double best = 0d;
        for (int itemId : acceptedItems) {
            Long acquiredAt = recentTimes.get(itemId);
            if (acquiredAt == null) {
                continue;
            }
            double age = nowMillis - acquiredAt;
            if (age < 0d || age > RECENCY_WINDOW_MS) {
                continue;
            }
            best = Math.max(best, Math.exp(-age / RECENCY_TAU_MS));
        }
        return best;
    }
}
