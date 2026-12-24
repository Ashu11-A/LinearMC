package io.linearmc.config

/** Format of the region files that a folder creates. Existing files are read in any format. */
enum class Format(@JvmField val extension: String) {
	ANVIL(".mca"),
	LINEAR(".linear"),
}
