package org.mtr.resource;

/**
 * The role a model-properties part plays for its vehicle (Resource Pack Creator "Model Parts"
 * {@code type}). {@code WEATHER_COVER} marks an invisible box over which the weather is
 * sheltered — positions under it get no rain or snow (ported from upstream's rain-cover branch).
 */
public enum PartType {NORMAL, DISPLAY, FLOOR, DOORWAY, WEATHER_COVER, SEAT}
