package dev.ijustseen.craftautocomplete.learn;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import dev.ijustseen.craftautocomplete.CraftAutocomplete;
import dev.ijustseen.craftautocomplete.rank.CraftModel;
import dev.ijustseen.craftautocomplete.rank.Features;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The player's learned offsets for {@link CraftModel}, stored next to the mod config so they
 * follow the player across worlds.
 */
public final class PlayerWeights {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final int FORMAT = 2;
    /** Exported offsets smaller than this are noise from a handful of choices. */
    private static final double EXPORT_BELOW = 0.05d;
    /** Disk writes leave the render thread; one writer keeps them in order. */
    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "craft-autocomplete-weights");
        thread.setDaemon(true);
        return thread;
    });

    private final Path file;
    private final Path exportFile;
    private final CraftModel model;
    private final Set<String> announced = new HashSet<>();
    private int updates;
    /** How suggestions ended, by kind; tells a model that hit the mark from one the player fought. */
    private final Map<String, Integer> outcomes = new LinkedHashMap<>();
    private boolean dirty;

    private PlayerWeights(Path directory, Map<String, Double> learned) {
        this.file = directory.resolve("weights.json");
        this.exportFile = directory.resolve("craft-weights-export.json");
        this.model = new CraftModel(learned);
    }

    public static PlayerWeights load(Path configDir) {
        Path directory = configDir.resolve("craft-autocomplete");
        Path file = directory.resolve("weights.json");
        Map<String, Double> learned = new HashMap<>();
        Map<String, Integer> outcomes = new LinkedHashMap<>();
        List<String> announced = List.of();
        int updates = 0;
        if (Files.isRegularFile(file)) {
            try (Reader reader = Files.newBufferedReader(file)) {
                Map<String, Object> raw = GSON.fromJson(reader, new TypeToken<Map<String, Object>>() {}.getType());
                if (raw != null) {
                    announced = strings(raw.get("announced"));
                    if (raw.get("version") instanceof Number version && version.intValue() == FORMAT) {
                        learned.putAll(numbers(raw.get("learned")));
                        if (raw.get("updates") instanceof Number count) {
                            updates = count.intValue();
                        }
                        numbers(raw.get("outcomes")).forEach((name, count) -> outcomes.put(name, count.intValue()));
                    }
                }
            } catch (IOException | RuntimeException exception) {
                CraftAutocomplete.LOGGER.warn("Could not read learned weights, starting empty", exception);
            }
        }
        PlayerWeights weights = new PlayerWeights(directory, learned);
        weights.announced.addAll(announced);
        weights.updates = updates;
        weights.outcomes.putAll(outcomes);
        return weights;
    }

    public CraftModel model() {
        return model;
    }

    /**
     * The player preferred {@code winner} over {@code loser}. Changes stay in memory until
     * {@link #saveIfDirty()}, which the controller calls when a station closes.
     */
    public void prefer(Features winner, Features loser, double strength) {
        if (winner == null || loser == null || winner == loser) {
            return;
        }
        if (model.learnPair(winner, loser, strength)) {
            updates++;
            dirty = true;
        }
    }

    public void count(CraftSession.Outcome outcome) {
        outcomes.merge(outcome.name().toLowerCase(java.util.Locale.ROOT), 1, Integer::sum);
        dirty = true;
    }

    public void countUndone(int times) {
        if (times > 0) {
            outcomes.merge("tab_undone", times, Integer::sum);
            dirty = true;
        }
    }

    public void saveIfDirty() {
        if (dirty) {
            save();
        }
    }

    /** @return true the first time this world is joined */
    public boolean markAnnounced(String worldKey) {
        if (worldKey == null || worldKey.isEmpty() || !announced.add(worldKey)) {
            return false;
        }
        save();
        return true;
    }

    /**
     * Writes a copy without the list of visited worlds, and returns that file. Written on the
     * calling thread: the player waits for the path in chat anyway.
     */
    public Path export() {
        save();
        Map<String, Object> shareable = new LinkedHashMap<>();
        shareable.put("schema_version", FORMAT);
        shareable.put("updates", updates);
        shareable.put("outcomes", outcomes());
        shareable.put("minecraft", modVersion("minecraft"));
        shareable.put("mod", modVersion(CraftAutocomplete.MOD_ID));
        Set<String> mods = otherMods();
        shareable.put("modded", !mods.isEmpty());
        shareable.put("mods", mods);
        List<Map.Entry<String, Double>> entries = new ArrayList<>(model.learned().entrySet());
        entries.removeIf(entry -> Math.abs(entry.getValue()) < EXPORT_BELOW);
        entries.sort((left, right) -> Double.compare(Math.abs(right.getValue()), Math.abs(left.getValue())));
        shareable.put("dropped_below", EXPORT_BELOW);
        Map<String, Map<String, Double>> weights = new LinkedHashMap<>();
        for (Map.Entry<String, Double> entry : entries) {
            Map<String, Double> row = new LinkedHashMap<>();
            row.put("learned", round(entry.getValue()));
            row.put("total", round(model.weight(entry.getKey())));
            weights.put(entry.getKey(), row);
        }
        shareable.put("weights", weights);
        write(exportFile, shareable);
        return exportFile.toAbsolutePath();
    }

    /** Snapshot on the client thread, write on the writer thread. */
    private void save() {
        dirty = false;
        model.prune();
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("version", FORMAT);
        stored.put("updates", updates);
        stored.put("outcomes", outcomes());
        stored.put("announced", new ArrayList<>(announced));
        stored.put("learned", new HashMap<>(model.learned()));
        WRITER.execute(() -> write(file, stored));
    }

    /** Every kind present, zero included, so an export always has the same keys. */
    private Map<String, Integer> outcomes() {
        Map<String, Integer> all = new LinkedHashMap<>();
        for (CraftSession.Outcome outcome : CraftSession.Outcome.values()) {
            String name = outcome.name().toLowerCase(java.util.Locale.ROOT);
            all.put(name, outcomes.getOrDefault(name, 0));
        }
        all.put("tab_undone", outcomes.getOrDefault("tab_undone", 0));
        return all;
    }

    private static String modVersion(String id) {
        return FabricLoader.getInstance().getModContainer(id)
                .map(container -> container.getMetadata().getVersion().getFriendlyString())
                .orElse("");
    }

    /** Top-level mods besides Minecraft, the loader, Fabric API and this mod. */
    private static Set<String> otherMods() {
        Set<String> mods = new TreeSet<>();
        for (ModContainer container : FabricLoader.getInstance().getAllMods()) {
            String id = container.getMetadata().getId();
            if (container.getContainingMod().isPresent()
                    || id.equals("minecraft")
                    || id.equals("java")
                    || id.equals("fabricloader")
                    || id.startsWith("fabric-")
                    || id.equals("fabric-api")
                    || id.equals(CraftAutocomplete.MOD_ID)) {
                continue;
            }
            mods.add(id + "@" + container.getMetadata().getVersion().getFriendlyString());
        }
        return mods;
    }

    private static void write(Path path, Object value) {
        try {
            Files.createDirectories(path.getParent());
            Path temporary = path.resolveSibling(path.getFileName() + ".tmp");
            try (Writer writer = Files.newBufferedWriter(temporary)) {
                GSON.toJson(value, writer);
            }
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException exception) {
            CraftAutocomplete.LOGGER.warn("Could not write learned weights", exception);
        }
    }

    private static double round(double value) {
        return Math.round(value * 1000d) / 1000d;
    }

    private static List<String> strings(Object value) {
        List<String> result = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String text) {
                    result.add(text);
                }
            }
        }
        return result;
    }

    private static Map<String, Double> numbers(Object value) {
        Map<String, Double> result = new HashMap<>();
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() instanceof String key && entry.getValue() instanceof Number number) {
                    result.put(key, number.doubleValue());
                }
            }
        }
        return result;
    }
}
