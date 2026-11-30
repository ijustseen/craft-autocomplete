package dev.ijustseen.craftautocomplete.rank;

import java.util.Arrays;

/** Active features of one candidate: names with values. Zero values are not stored. */
public final class Features {
    private String[] names = new String[24];
    private double[] values = new double[24];
    private int size;

    public void add(String name, double value) {
        if (value == 0d) {
            return;
        }
        if (size == names.length) {
            names = Arrays.copyOf(names, size * 2);
            values = Arrays.copyOf(values, size * 2);
        }
        names[size] = name;
        values[size] = value;
        size++;
    }

    public int size() {
        return size;
    }

    public String name(int index) {
        return names[index];
    }

    public double value(int index) {
        return values[index];
    }

    public boolean has(String name) {
        for (int index = 0; index < size; index++) {
            if (names[index].equals(name)) {
                return true;
            }
        }
        return false;
    }
}
