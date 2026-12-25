package io.papermc.paper.configuration.type;

/**
 * Values of {@code region-format.format} in the world configuration.
 * The server itself uses {@code io.linearmc.config.Format}.
 */
public enum RegionFileFormat {
    ANVIL,
    LINEAR,
    /** Name from older files, the same as LINEAR now. */
    B_LINEAR
}
