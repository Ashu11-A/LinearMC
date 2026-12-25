# Concepts

The words that the other pages use.

## The world on disk

- **Chunk**: a square of 16 by 16 blocks. The game loads and saves the world chunk by chunk.
- **Region**: 32 by 32 chunks in one file. The name has its position: `r.0.-1.linear` is the region with x 0 and z -1. A region is 512 by 512 blocks.
- **Storage folders**: each world has three folders with regions. `region` has the terrain, `entities` has mobs and other moving things, and `poi` has places such as village beds. LinearMC stores all three.
- **Dimension**: one world, such as the Nether. Its storage folders are in `world/dimensions/minecraft/the_nether`. Commands call it `world_nether`, the name that Bukkit gives it.

## Formats

- **ANVIL**: the format of the game, in `.mca` files. Most world tools read only this one.
- **LINEAR**: the compact format of LinearMC, in `.linear` files. An `.mca` file gives each chunk at least 4 KiB of space. A Linear file has no such gaps, and compresses 16 chunks together.
- **Layout (V1, V2, V3)**: how a `.linear` file is arranged inside. LinearMC reads all three and writes only V3.
- **B_LINEAR**: an older format, in `.b_linear` files. A `.b_linear.swp` file can be beside each one, with newer chunks. The two belong together. LinearMC only reads them.
- **Pumpkin file**: a `.linear` file of the Pumpkin server. LinearMC reads it, and keeps a copy in `linear-legacy` before it writes the region again.

An older Linear file becomes V3 the first time one of its chunks changes. Reading a file never changes it.

## Inside a V3 file

- **Bucket**: a group of 16 chunks that is compressed on its own and has its own checksum. A new file has 64 of them, in a grid of 8 by 8. Opening a chunk unpacks one bucket, and a save compresses only the buckets that changed.
- **Compression level**: a number from 1 to 22. A higher level makes smaller files and slower saves. The default is 6. Levels 12 and above are unsafe.

The whole file is still written at each save, under another name. Then it takes the place of the old one. So a crash leaves the old file or the new one, never a mix.

## Saving

- **Flush**: writing the changed regions from memory to the disk.
- **Dirty region**: a region with changes that are not on disk yet. This is normal while the server runs.
- **Coupled save**: a region saves its chunks first, and its player files are written after those chunks are on disk.
- **Marker**: the file `linear-checkpoint/save-all.done`. It says that a `save-all flush` has ended, and whether it worked.

## Folders that LinearMC creates

| Folder or file | What is in it |
| --- | --- |
| `linear-conflicts` | Copies of region files that could not be read |
| `linear-legacy` | Pumpkin files from before their first change |
| `new_region`, `new_entities`, `new_poi` | Files of a conversion that is running. They go away when it ends |
| `<region file>.corrupt-<time>` | A region file that was empty |
| `players/data/linear-quarantine` | Player files that a crash left unfinished |
| `linear-checkpoint` | The marker of `save-all flush` |

The first three are beside the storage folders of a world, so a backup of the world has them too. LinearMC never deletes what is in the first two.
