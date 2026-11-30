package dev.ijustseen.craftautocomplete.ui;

import dev.ijustseen.craftautocomplete.CraftAutocomplete;
import dev.ijustseen.craftautocomplete.index.CraftIndex;
import dev.ijustseen.craftautocomplete.index.IndexedCraft;
import dev.ijustseen.craftautocomplete.index.ItemTraits;
import dev.ijustseen.craftautocomplete.index.Station;
import dev.ijustseen.craftautocomplete.learn.CraftSession;
import dev.ijustseen.craftautocomplete.learn.PlayerWeights;
import dev.ijustseen.craftautocomplete.learn.WorldSense;
import dev.ijustseen.craftautocomplete.rank.Features;
import dev.ijustseen.craftautocomplete.rank.GearKind;
import dev.ijustseen.craftautocomplete.rank.GridMatch;
import dev.ijustseen.craftautocomplete.rank.ScoreBreakdown;
import dev.ijustseen.craftautocomplete.rank.SuggestionRanker;
import dev.ijustseen.craftautocomplete.recent.RecentItems;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractRecipeBookScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.StackedItemContents;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Shows one ghost recipe on a crafting table, the 2x2 inventory grid or a furnace. A recipe the
 * server put in the book is placed with the vanilla packet. A recipe only the local world knows
 * about is placed by moving items into the slots. With items already in the grid it suggests a
 * recipe that contains them; Tab on a finished grid adds one more of every ingredient.
 */
public final class SuggestionController {
    private static final int HIDE_AFTER_PLACE_TICKS = 10;
    private static final int MAIN_INVENTORY_SLOTS = 36;
    /** Two drumsticks down: food then ranks above materials. */
    private static final int HUNGRY_BELOW = 17;
    /** Update strength for plain Tab on the top pick and for undoing it. */
    private static final double WEAK = 0.3d;

    private final RecentItems recentItems;
    private final CraftIndex index;
    private final PlayerWeights weights;
    private LocalPlayer trackedPlayer;
    private Map<Integer, Integer> previousTotals = Map.of();
    private Map<Integer, Integer> currentTotals = Map.of();
    private int lastResultItem = -1;
    private int lastCraftItem = -1;
    private long lastCraftTime;
    private long lastFingerprint = Long.MIN_VALUE;
    private int[] lastGrid = new int[0];
    private long lastSecond = Long.MIN_VALUE;
    private int hideTicks;
    private static final int NO_RECIPE = Integer.MIN_VALUE;

    private int selectedDisplayId = NO_RECIPE;
    private int selectedIndex;
    private double selectedFill;
    private int loggedWinnerId = NO_RECIPE;
    private boolean loggedWinner;
    private boolean acceptHeld;
    private boolean pinned;
    private List<GhostIcon> ghosts = List.of();
    private List<RankedCraft> ranked = List.of();
    private final WorldSense worldSense = new WorldSense();
    private Map<GearKind, Integer> heldQuality = Map.of();
    /** Ranking on the empty grid: the moment the player decides what to make. */
    private List<RankedCraft> openingRanked = List.of();
    /** What {@link #openingRanked} was ranked from, to score a recipe that was not in it after the fact. */
    private List<SuggestionRanker.Candidate> openingCandidates = List.of();
    private SuggestionRanker.Context openingContext;
    /** Recipes of the last refresh; on a full grid this includes the one being crafted. */
    private List<IndexedCraft> latestCrafts = List.of();
    /** Suggestions the player cycled past since the last choice. */
    private final Map<Integer, Features> passed = new LinkedHashMap<>();
    private final CraftSession session = new CraftSession();
    private RankedCraft placed;
    /** Best other suggestion when Tab was pressed: the pair partner for weak updates. */
    private RankedCraft placedAlternative;
    private Station placedStation;
    private int placedOutput = -1;
    private boolean placedWeak;
    private boolean sawPlacedGrid;
    private boolean awaitingCraft;
    /** The furnace menu has reported its contents, and one more refresh has seen that report. */
    private boolean furnaceSawSync;
    private boolean furnaceReady;

    public SuggestionController(RecentItems recentItems, CraftIndex index, PlayerWeights weights) {
        this.recentItems = recentItems;
        this.index = index;
        this.weights = weights;
        worldSense.register();
    }

    public void onScreenInit(AbstractRecipeBookScreen<?> screen) {
        selectedDisplayId = NO_RECIPE;
        selectedIndex = 0;
        pinned = false;
        acceptHeld = false;
        // Opening a second station without closing the first still ends the first session.
        endSession();
        hideTicks = 0;
        lastFingerprint = Long.MIN_VALUE;
        lastGrid = new int[0];
        loggedWinnerId = NO_RECIPE;
        loggedWinner = false;
        ghosts = List.of();
        ranked = List.of();
        furnaceSawSync = false;
        furnaceReady = false;
        // Drawn after the GUI texture. Vanilla ghost slots paint a red fill; these do not.
        ScreenEvents.afterForeground(screen).register((current, graphics, mouseX, mouseY, tickProgress) ->
                drawSuggestion(StationView.of(current), graphics, mouseX, mouseY));
        ScreenKeyboardEvents.allowKeyPress(screen).register(this::onKeyPress);
        ScreenKeyboardEvents.afterKeyRelease(screen).register(this::onKeyRelease);
        Minecraft client = Minecraft.getInstance();
        StationView view = StationView.of(screen);
        if (client.player != null && view != null) {
            currentTotals = totals(client.player, view);
            refresh(client, view, currentTotals, System.currentTimeMillis(), true);
        }
    }

    public void onEndTick(Minecraft client) {
        LocalPlayer player = client.player;
        long now = System.currentTimeMillis();
        if (player == null) {
            if (trackedPlayer != null) {
                recentItems.clear();
                trackedPlayer = null;
                previousTotals = Map.of();
                lastResultItem = -1;
                lastCraftItem = -1;
                lastCraftTime = 0L;
                endSession();
            }
            return;
        }
        if (player != trackedPlayer) {
            recentItems.clear();
            trackedPlayer = player;
            previousTotals = Map.of();
            lastResultItem = -1;
            lastCraftItem = -1;
            lastCraftTime = 0L;
            lastFingerprint = Long.MIN_VALUE;
            endSession();
        }
        StationView view = StationView.of(client.gui.screen());
        // Grid and fuel items count as held, so moving them to and from the inventory is not a pickup.
        Map<Integer, Integer> totals = totals(player, view);
        if (!totals.equals(previousTotals)) {
            heldQuality = bestQuality(totals);
        }
        worldSense.tick(player, heldQuality, now);
        if (view != null) {
            currentTotals = totals;
            noteResultTaken(view, totals, now);
            if (hideTicks > 0) {
                hideTicks--;
            }
        } else {
            if (awaitingCraft) {
                finishAbandonedCraft(totals);
            }
            endSession();
            lastResultItem = -1;
        }
        recentItems.observe(totals, now);
        previousTotals = totals;
        if (view != null) {
            refresh(client, view, totals, now, false);
        }
    }

    private boolean onKeyPress(Screen screen, KeyEvent event) {
        StationView view = StationView.of(screen);
        if (view == null || editing(screen) || ranked.isEmpty() || view.coveredByRecipeBook()) {
            return true;
        }
        if (CraftKeys.ACCEPT.matches(event)) {
            if (acceptHeld) {
                return false;
            }
            acceptHeld = true;
            place(view, event.hasShiftDown());
            return false;
        }
        if (CraftKeys.PREVIOUS.matches(event)) {
            cycle(view, -1);
            return false;
        }
        if (CraftKeys.NEXT.matches(event)) {
            cycle(view, 1);
            return false;
        }
        return true;
    }

    private void onKeyRelease(Screen screen, KeyEvent event) {
        if (CraftKeys.ACCEPT.matches(event)) {
            acceptHeld = false;
        }
    }

    private void place(StationView view, boolean useMaxItems) {
        Minecraft client = Minecraft.getInstance();
        if (client.gameMode == null || ranked.isEmpty()) {
            return;
        }
        RankedCraft selected = ranked.get(selectedIndex);
        IndexedCraft craft = selected.craft();
        AbstractContainerMenu menu = view.menu();
        int itemsToSmelt = view.fuel() == null ? 0 : itemsAfterPlace(view, craft, useMaxItems);
        // The server places only from the inventory, so the cursor stack has to go there first.
        stashCarried(client, menu);
        if (craft.entry() != null) {
            client.gameMode.handlePlaceRecipe(menu.containerId, craft.entry().id(), useMaxItems);
        } else {
            HandPlace.place(client, view, craft.facts(), useMaxItems);
        }
        if (view.fuel() != null && !view.fuel().hasItem()) {
            Slot fuelSource = FurnaceFuel.choose(menu, craft.facts().ingredients()[0]);
            if (fuelSource != null) {
                FurnaceFuel.fill(client, menu, view.fuel(), fuelSource, itemsToSmelt);
            }
        }
        // Keep this recipe selected once it lands in the grid, so the next Tab adds to it.
        selectedDisplayId = craft.facts().displayId();
        pinned = true;
        hideTicks = HIDE_AFTER_PLACE_TICKS;
        learnFromTab(view, selected);
    }

    /**
     * Tab after cycling is a clear choice over everything passed. Plain Tab on the top pick is
     * weak because players press it without reading; it only counts once the result is taken.
     */
    private void learnFromTab(StationView view, RankedCraft selected) {
        boolean cycledHere = !passed.isEmpty();
        preferOverPassed(selected);
        placed = selected;
        placedAlternative = null;
        for (RankedCraft other : ranked) {
            if (other != selected) {
                placedAlternative = other;
                break;
            }
        }
        placedStation = view.station();
        placedOutput = selected.craft().facts().outputItem();
        placedWeak = !cycledHere;
        sawPlacedGrid = false;
        if (view.fuel() != null) {
            // Smelting finishes long after the screen closes, so a furnace Tab counts right away.
            acceptPlaced();
            return;
        }
        awaitingCraft = true;
    }

    /** How many items the furnace input will hold once the server has placed the recipe. */
    private int itemsAfterPlace(StationView view, IndexedCraft craft, boolean useMaxItems) {
        ItemStack existing = view.inputs().getFirst().getItem();
        if (!useMaxItems) {
            return existing.getCount() + 1;
        }
        int owned = 0;
        for (int itemId : craft.facts().ingredients()[0]) {
            owned += currentTotals.getOrDefault(itemId, 0);
        }
        int maxStack = existing.isEmpty() ? 64 : existing.getMaxStackSize();
        return Math.min(maxStack, owned);
    }

    /** Clicks the cursor stack into matching inventory stacks first, then into an empty slot. */
    private static void stashCarried(Minecraft client, AbstractContainerMenu menu) {
        for (int guard = 0; guard < menu.slots.size() && !menu.getCarried().isEmpty(); guard++) {
            Slot target = stashTarget(menu, menu.getCarried());
            if (target == null) {
                return;
            }
            client.gameMode.handleContainerInput(menu.containerId, target.index, 0, ContainerInput.PICKUP, client.player);
        }
    }

    private static Slot stashTarget(AbstractContainerMenu menu, ItemStack carried) {
        Slot empty = null;
        for (Slot slot : menu.slots) {
            if (!(slot.container instanceof Inventory)
                    || slot.getContainerSlot() >= MAIN_INVENTORY_SLOTS
                    || !slot.mayPlace(carried)) {
                continue;
            }
            ItemStack held = slot.getItem();
            if (held.isEmpty()) {
                if (empty == null) {
                    empty = slot;
                }
            } else if (ItemStack.isSameItemSameComponents(held, carried) && held.getCount() < slot.getMaxStackSize(held)) {
                return slot;
            }
        }
        return empty;
    }

    private void cycle(StationView view, int direction) {
        if (ranked.size() < 2) {
            return;
        }
        RankedCraft leaving = ranked.get(selectedIndex);
        passed.putIfAbsent(leaving.craft().facts().displayId(), leaving.score().features());
        selectedIndex = Math.floorMod(selectedIndex + direction, ranked.size());
        selectedDisplayId = ranked.get(selectedIndex).craft().facts().displayId();
        pinned = true;
        ghosts = layout(view, ranked.get(selectedIndex));
    }

    private void refresh(Minecraft client, StationView view, Map<Integer, Integer> totals, long now, boolean force) {
        if (client.level == null) {
            return;
        }
        index.rebuildIfNeeded(client.player.getRecipeBook(), client.level);
        if (awaitingCraft && placedStation != view.station()) {
            undoTab();
        }
        int[] grid = gridItems(view);
        if (awaitingCraft && !allEmpty(grid)) {
            sawPlacedGrid = true;
        } else if (awaitingCraft && sawPlacedGrid) {
            undoTab();
        }
        int carried = itemId(view.menu().getCarried());
        int fuel = view.fuel() == null ? -1 : itemId(view.fuel().getItem());
        furnaceReady = settleFurnace(view);
        long fingerprint = ((fingerprint(totals) * 31L + Arrays.hashCode(grid)) * 31L + carried) * 31L + fuel;
        fingerprint = fingerprint * 31L + (furnaceReady ? 1 : 0);
        fingerprint = fingerprint * 31L + (smelting(view) ? 1 : 0);
        long second = now / 1000L;
        if (!Arrays.equals(grid, lastGrid) && hideTicks == 0) {
            // The player changed the grid by hand: follow the new best guess, not an old pick.
            pinned = false;
        }
        lastGrid = grid;
        if (fingerprint != lastFingerprint) {
            // The server answered the last Tab, so the ghost can show what is still missing.
            hideTicks = 0;
        }
        boolean changed = force || fingerprint != lastFingerprint || second != lastSecond;
        lastFingerprint = fingerprint;
        lastSecond = second;
        if (changed) {
            recompute(client, view, totals, grid, now);
        }
    }

    private void recompute(Minecraft client, StationView view, Map<Integer, Integer> totals, int[] grid, long now) {
        if (!furnaceReady || smelting(view)) {
            clearSuggestion(view);
            return;
        }
        AbstractContainerMenu menu = view.menu();
        StackedItemContents contents = new StackedItemContents();
        client.player.getInventory().fillStackedContents(contents);
        view.menu().fillCraftSlotsStackedContents(contents);
        ItemStack carriedStack = menu.getCarried();
        if (!carriedStack.isEmpty()) {
            contents.accountStack(carriedStack);
        }
        int carried = itemId(carriedStack);
        int[] placed = Arrays.stream(grid).filter(id -> id >= 0).distinct().toArray();
        boolean partial = placed.length > 0;
        List<IndexedCraft> pool = partial
                ? index.containing(view.station(), placed)
                : index.craftable(view.station(), contents, recentItems.newestFirst(now), carried, totals);
        List<IndexedCraft> crafts = new ArrayList<>();
        List<SuggestionRanker.Candidate> candidates = new ArrayList<>();
        for (IndexedCraft craft : pool) {
            GridMatch match = GridMatch.of(craft.facts(), grid, view.gridWidth(), view.gridHeight());
            if (match == null || (partial && !craft.canCraft(contents))) {
                continue;
            }
            crafts.add(craft);
            candidates.add(new SuggestionRanker.Candidate(craft.facts(), match));
        }
        Map<GearKind, Integer> quality = bestQuality(totals);
        SuggestionRanker.Context context = new SuggestionRanker.Context(
                totals,
                recentItems.timestamps(now),
                quality,
                index.needsSmelting(totals),
                client.player.getFoodData().getFoodLevel() < HUNGRY_BELOW,
                carried,
                lastCraftItem,
                lastCraftTime,
                now,
                partial,
                view.station().name().toLowerCase(Locale.ROOT),
                worldSense.read(client, quality, now),
                weights.model()
        );
        List<RankedCraft> next = new ArrayList<>();
        List<RankedCraft> all = new ArrayList<>();
        for (SuggestionRanker.Scored scored : SuggestionRanker.rank(candidates, context)) {
            RankedCraft craft = new RankedCraft(crafts.get(scored.index()), candidates.get(scored.index()).match(), scored.score());
            all.add(craft);
            if (scored.shown()) {
                next.add(craft);
            }
        }
        int followId = selectedDisplayId;
        double followFill = selectedFill;
        ranked = next;
        latestCrafts = crafts;
        if (!partial) {
            openingCandidates = candidates;
            openingContext = context;
            // Shown ones first, so index 0 is the suggestion the player actually saw.
            List<RankedCraft> opening = new ArrayList<>(next);
            for (RankedCraft craft : all) {
                if (!next.contains(craft)) {
                    opening.add(craft);
                }
            }
            openingRanked = opening;
        }
        int keptId = pinned ? followId : followThroughComplete(partial, followId, followFill);
        selectedIndex = 0;
        selectedDisplayId = ranked.isEmpty() ? NO_RECIPE : ranked.get(0).craft().facts().displayId();
        if (keptId != NO_RECIPE) {
            for (int position = 0; position < ranked.size(); position++) {
                if (ranked.get(position).craft().facts().displayId() == keptId) {
                    selectedIndex = position;
                    selectedDisplayId = keptId;
                    break;
                }
            }
            if (selectedDisplayId != keptId) {
                pinned = false;
            }
        }
        selectedFill = fillOf(selectedIndex);
        ghosts = ranked.isEmpty() ? List.of() : layout(view, ranked.get(selectedIndex));
        logWinner(view, ranked.isEmpty() ? null : ranked.get(0));
    }

    /**
     * Five iron ingots on the way to a chestplate already spell a helmet. While the player keeps
     * filling the grid toward the recipe they were following, a complete smaller recipe must not
     * take over the ghost for a moment.
     *
     * @return the recipe to keep selected, or {@link #NO_RECIPE} to take the new top
     */
    private int followThroughComplete(boolean partial, int followId, double followFill) {
        if (!partial || followId == NO_RECIPE || ranked.isEmpty()) {
            return NO_RECIPE;
        }
        RankedCraft top = ranked.get(0);
        if (top.craft().facts().displayId() == followId || !top.score().features().has("r:complete")) {
            return NO_RECIPE;
        }
        for (RankedCraft craft : ranked) {
            if (craft.craft().facts().displayId() == followId) {
                double fill = craft.match().fill();
                return fill > 0d && fill >= followFill ? followId : NO_RECIPE;
            }
        }
        return NO_RECIPE;
    }

    private double fillOf(int position) {
        if (position < 0 || position >= ranked.size()) {
            return 0d;
        }
        return ranked.get(position).match().fill();
    }

    private List<GhostIcon> layout(StationView view, RankedCraft craft) {
        Minecraft client = Minecraft.getInstance();
        if (client.level == null) {
            return List.of();
        }
        List<GhostIcon> icons = new ArrayList<>();
        Slot resultSlot = view.result();
        if (showResultGhost(view)) {
            ItemStack result = resultStack(craft.craft(), client);
            if (!result.isEmpty()) {
                icons.add(new GhostIcon(resultSlot.x, resultSlot.y, result, true));
            }
        }
        List<Slot> inputs = view.inputs();
        int[][] missing = craft.match().missing();
        for (int slot = 0; slot < missing.length && slot < inputs.size(); slot++) {
            if (missing[slot] == null) {
                continue;
            }
            Slot input = inputs.get(slot);
            icons.add(new GhostIcon(input.x, input.y, shownStack(missing[slot]), false));
        }
        Slot fuel = view.fuel();
        if (fuel != null && !fuel.hasItem()) {
            Slot source = FurnaceFuel.choose(view.menu(), craft.craft().facts().ingredients()[0]);
            if (source != null) {
                icons.add(new GhostIcon(fuel.x, fuel.y, source.getItem().copyWithCount(1), false));
            }
        }
        return icons;
    }

    private static ItemStack resultStack(IndexedCraft craft, Minecraft client) {
        if (craft.entry() == null) {
            return new ItemStack(BuiltInRegistries.ITEM.byId(craft.facts().outputItem()));
        }
        return craft.entry().display().result().resolveForFirstStack(SlotDisplayContext.fromLevel(client.level));
    }

    /** Prefer the variant the player holds, so a tag does not show an item they lack. */
    private ItemStack shownStack(int[] acceptedItems) {
        int shown = acceptedItems[0];
        for (int itemId : acceptedItems) {
            if (currentTotals.getOrDefault(itemId, 0) > 0) {
                shown = itemId;
                break;
            }
        }
        return new ItemStack(BuiltInRegistries.ITEM.byId(shown));
    }

    private void drawSuggestion(StationView view, GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        if (view == null || ranked.isEmpty() || hideTicks > 0 || view.coveredByRecipeBook()) {
            return;
        }
        AbstractRecipeBookScreen<?> screen = view.screen();
        Minecraft client = Minecraft.getInstance();
        GhostFade.beginFrame();
        for (GhostIcon icon : ghosts) {
            if (icon.result() && !showResultGhost(view)) {
                continue;
            }
            int x = screen.leftPos + icon.x();
            int y = screen.topPos + icon.y();
            GhostFade.captureNext();
            graphics.fakeItem(icon.stack(), x, y);
            GhostFade.cancelCapture();
            if (!icon.result()) {
                continue;
            }
            graphics.itemDecorations(screen.getFont(), icon.stack(), x, y);
            if (mouseX < x || mouseY < y || mouseX >= x + 16 || mouseY >= y + 16) {
                continue;
            }
            graphics.setComponentTooltipForNextFrame(
                    screen.getFont(),
                    Screen.getTooltipFromItem(client, icon.stack()),
                    mouseX,
                    mouseY
            );
        }
        TabHint.draw(view, graphics);
    }

    private void noteResultTaken(StationView view, Map<Integer, Integer> totals, long now) {
        boolean grew = lastResultItem >= 0 && count(totals, lastResultItem) > count(previousTotals, lastResultItem);
        if (grew) {
            lastCraftItem = lastResultItem;
            lastCraftTime = now;
            if (awaitingCraft && lastResultItem == placedOutput) {
                acceptPlaced();
                awaitingCraft = false;
            } else if (!awaitingCraft && view.fuel() == null) {
                learnFromManualCraft(lastResultItem);
            } else {
                awaitingCraft = false;
            }
        }
        lastResultItem = itemId(view.result().getItem());
    }

    /** The recipe Tab placed was crafted. Weak unless the player cycled to it first. */
    private void acceptPlaced() {
        session.crafted(idOf(placed), CraftSession.Outcome.TAB_ACCEPTED);
        if (placedWeak && placedAlternative != null) {
            session.prefer(idOf(placed), placed.score().features(),
                    idOf(placedAlternative), placedAlternative.score().features(), WEAK);
        }
    }

    /**
     * The player built something by hand. Judged against the ranking on the empty grid, which is
     * what they saw when deciding: a different item is a clear choice over our top pick.
     */
    private void learnFromManualCraft(int outputItem) {
        if (openingRanked.isEmpty()) {
            return;
        }
        RankedCraft made = null;
        for (RankedCraft craft : openingRanked) {
            if (craft.craft().facts().outputItem() == outputItem) {
                made = craft;
                break;
            }
        }
        if (made == null) {
            made = scoreAtOpening(outputItem);
        }
        if (made == null) {
            return;
        }
        RankedCraft top = openingRanked.get(0);
        session.crafted(idOf(made), made == top
                ? CraftSession.Outcome.MANUAL_AS_SUGGESTED
                : CraftSession.Outcome.MANUAL_OVERRIDE);
        if (made == top) {
            if (openingRanked.size() > 1) {
                RankedCraft second = openingRanked.get(1);
                session.prefer(idOf(made), made.score().features(), idOf(second), second.score().features(), WEAK);
            }
        } else {
            session.prefer(idOf(made), made.score().features(), idOf(top), top.score().features(), 1d);
        }
        preferOverPassed(made);
    }

    /**
     * The recipe crafted by hand was not among the opening candidates: the pool is capped, and
     * ingredients may have come from a chest after the grid was last empty. It is scored now
     * against the opening state, beside the opening candidates, so the pair compares like with like.
     */
    private RankedCraft scoreAtOpening(int outputItem) {
        if (openingContext == null) {
            return null;
        }
        for (IndexedCraft craft : latestCrafts) {
            if (craft.facts().outputItem() != outputItem) {
                continue;
            }
            List<SuggestionRanker.Candidate> pool = new ArrayList<>(openingCandidates);
            pool.add(new SuggestionRanker.Candidate(craft.facts(), null));
            int late = pool.size() - 1;
            for (SuggestionRanker.Scored scored : SuggestionRanker.rank(pool, openingContext)) {
                if (scored.index() == late) {
                    return new RankedCraft(craft, null, scored.score());
                }
            }
            return null;
        }
        return null;
    }

    private void preferOverPassed(RankedCraft chosen) {
        for (Map.Entry<Integer, Features> entry : passed.entrySet()) {
            session.prefer(idOf(chosen), chosen.score().features(), entry.getKey(), entry.getValue(), 1d);
        }
        passed.clear();
    }

    /** Tab put a recipe in the grid and the player took it back out instead of crafting. */
    private void undoTab() {
        if (placed != null && placedAlternative != null) {
            session.prefer(idOf(placedAlternative), placedAlternative.score().features(),
                    idOf(placed), placed.score().features(), WEAK);
        }
        if (placed != null) {
            session.undone();
        }
        awaitingCraft = false;
        sawPlacedGrid = false;
    }

    /** The screen closed before the result was taken. A grown output still counts as a craft. */
    private void finishAbandonedCraft(Map<Integer, Integer> totals) {
        boolean tookResult = placedOutput >= 0 && count(totals, placedOutput) > count(previousTotals, placedOutput);
        if (tookResult) {
            acceptPlaced();
            awaitingCraft = false;
        } else {
            undoTab();
        }
    }

    /** Turns this station visit into training pairs and saves once, off the render thread. */
    private void endSession() {
        awaitingCraft = false;
        passed.clear();
        openingRanked = List.of();
        openingCandidates = List.of();
        openingContext = null;
        latestCrafts = List.of();
        session.flush(weights);
    }

    private static int idOf(RankedCraft craft) {
        return craft.craft().facts().displayId();
    }

    private static boolean allEmpty(int[] grid) {
        for (int id : grid) {
            if (id >= 0) {
                return false;
            }
        }
        return true;
    }

    private void logWinner(StationView view, RankedCraft winner) {
        int id = winner == null ? NO_RECIPE : winner.craft().facts().displayId();
        if (loggedWinner && id == loggedWinnerId) {
            return;
        }
        loggedWinner = true;
        loggedWinnerId = id;
        if (winner == null) {
            CraftAutocomplete.LOGGER.info("suggestion {} none", view.station());
            return;
        }
        ScoreBreakdown score = winner.score();
        Item item = BuiltInRegistries.ITEM.byId(winner.craft().facts().outputItem());
        CraftAutocomplete.LOGGER.info(
                "suggestion {} {} id={} score={} of={} because {}",
                view.station(),
                BuiltInRegistries.ITEM.getKey(item),
                id,
                format(score.total()),
                ranked.size(),
                weights.model().explain(score.features(), 4)
        );
    }

    private static Map<GearKind, Integer> bestQuality(Map<Integer, Integer> totals) {
        Map<GearKind, Integer> best = new EnumMap<>(GearKind.class);
        for (Map.Entry<Integer, Integer> entry : totals.entrySet()) {
            if (entry.getValue() <= 0) {
                continue;
            }
            Item item = BuiltInRegistries.ITEM.byId(entry.getKey());
            GearKind kind = ItemTraits.gearKind(item);
            if (kind != null) {
                best.merge(kind, ItemTraits.quality(item), Math::max);
            }
        }
        return best;
    }

    private static boolean editing(Screen screen) {
        GuiEventListener focused = screen.getFocused();
        for (int guard = 0; focused != null && guard < 8; guard++) {
            if (focused instanceof EditBox box && box.isFocused() && box.visible) {
                return true;
            }
            if (!(focused instanceof ContainerEventHandler handler)) {
                return false;
            }
            GuiEventListener inner = handler.getFocused();
            if (inner == null || inner == focused) {
                return false;
            }
            focused = inner;
        }
        return false;
    }

    private void clearSuggestion(StationView view) {
        ranked = List.of();
        selectedIndex = 0;
        selectedDisplayId = NO_RECIPE;
        pinned = false;
        ghosts = List.of();
        logWinner(view, null);
    }

    /**
     * The screen opens before the furnace packet arrives, so the first look is an empty cold
     * furnace. Wait until the contents have been seen twice: the packet is in, including the
     * burn timer that follows it.
     */
    private boolean settleFurnace(StationView view) {
        if (!(view.menu() instanceof AbstractFurnaceMenu menu)) {
            return true;
        }
        if (menu.getStateId() == 0) {
            furnaceSawSync = false;
            return false;
        }
        if (!furnaceSawSync) {
            furnaceSawSync = true;
            return false;
        }
        return true;
    }

    /** A lit furnace that still holds an ingredient is already cooking, so it gets no suggestion. */
    private static boolean smelting(StationView view) {
        if (!(view.menu() instanceof AbstractFurnaceMenu furnace) || !view.inputs().getFirst().hasItem()) {
            return false;
        }
        return furnace.isLit() || furnace.getBurnProgress() > 0f;
    }

    /**
     * The result ghost is only for an empty crafting grid. Once ingredients are placed, vanilla
     * draws its own result in that slot, and a second translucent item sits on top of it.
     */
    private static boolean showResultGhost(StationView view) {
        if (view.result().hasItem()) {
            return false;
        }
        if (view.fuel() != null) {
            return true;
        }
        for (Slot input : view.inputs()) {
            if (input.hasItem()) {
                return false;
            }
        }
        return true;
    }

    private static int itemId(ItemStack stack) {
        return stack.isEmpty() ? -1 : BuiltInRegistries.ITEM.getId(stack.getItem());
    }

    private static int[] gridItems(StationView view) {
        List<Slot> slots = view.inputs();
        int[] grid = new int[slots.size()];
        for (int slot = 0; slot < grid.length; slot++) {
            grid[slot] = itemId(slots.get(slot).getItem());
        }
        return grid;
    }

    private static Map<Integer, Integer> totals(LocalPlayer player, StationView view) {
        Map<Integer, Integer> totals = new HashMap<>();
        int airId = BuiltInRegistries.ITEM.getId(Items.AIR);
        Inventory inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            add(totals, inventory.getItem(slot), airId);
        }
        add(totals, player.containerMenu.getCarried(), airId);
        if (view != null) {
            for (Slot slot : view.heldSlots()) {
                add(totals, slot.getItem(), airId);
            }
        }
        return totals;
    }

    private static void add(Map<Integer, Integer> totals, ItemStack stack, int airId) {
        if (stack.isEmpty()) {
            return;
        }
        int id = BuiltInRegistries.ITEM.getId(stack.getItem());
        if (id == airId) {
            return;
        }
        totals.merge(id, stack.getCount(), Integer::sum);
    }

    private static int count(Map<Integer, Integer> totals, int itemId) {
        return totals.getOrDefault(itemId, 0);
    }

    private static long fingerprint(Map<Integer, Integer> totals) {
        int[] keys = totals.keySet().stream().mapToInt(Integer::intValue).sorted().toArray();
        long hash = 1L;
        for (int key : keys) {
            hash = hash * 31L + key;
            hash = hash * 31L + totals.get(key);
        }
        return hash;
    }

    private static String format(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private record RankedCraft(IndexedCraft craft, GridMatch match, ScoreBreakdown score) {}

    private record GhostIcon(int x, int y, ItemStack stack, boolean result) {}
}
