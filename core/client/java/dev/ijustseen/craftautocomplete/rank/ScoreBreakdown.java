package dev.ijustseen.craftautocomplete.rank;

/**
 * @param total model score; candidates sort by it, highest first
 * @param features what the score was made of, kept so a later choice can train on it
 */
public record ScoreBreakdown(double total, Features features) {}
