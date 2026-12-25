# Operator manual

Step by step: install, move worlds, back up, go back, and repair. If you already use LinearMC, read [Upgrading to 2.0.0](../docs/upgrade-kotlin.md) first.

In these steps, `world` is the main world folder and `<dimension>` is the folder of one world, for example `world/dimensions/minecraft/the_nether`. The commands are written for the console.

## Before you change anything

1. Stop the server with `stop` and wait until the process has ended.
2. Check the free disk space. You need about two and a half times the size of the worlds.
3. Look for broken links. This must print nothing:

   ```bash
   find world -xtype l
   ```

4. Look for empty region files. This must print nothing. Restore the ones it finds from a backup:

   ```bash
   find world -name 'r.*' -size 0
   ```

5. Copy the whole server folder, and not only the world, because the players have to match the chunks:

   ```bash
   cp -a /srv/minecraft /backup/minecraft
   diff -r /srv/minecraft /backup/minecraft && date -u +%FT%TZ > /backup/minecraft/BACKUP_VERIFIED
   ```

   If `diff` prints something, the copy is not good. The file `BACKUP_VERIFIED` is only for you: it shows that this copy was compared.

Keep the backup until the worlds have run for some days.

## Installing

1. Do the steps above.
2. Install Java 25 and check it with `java -version`.
3. Put the jar in place, as in the [quick start](../README.md#quick-start).
4. Decide:
   - **Convert every world now:** start the server as usual. Each world is converted before it loads.
   - **Convert one world at a time:** go on with the next section.
5. Read the log. No line may say `Falling back` or `PROTECTION HALT`.

## Moving worlds one at a time

This is the safer way for a big server. Begin with a world that matters little, and leave the busiest one for last.

1. Start the server once with this flag. It creates the config files and converts nothing:

   ```bash
   java -Dlinearmc.format=ANVIL -jar <server-jar> --nogui
   ```

2. Stop it. Set `format: ANVIL` in the file for all worlds. [Configuration](../docs/configuration.md#where-each-setting-lives) has the file of your server.
3. From now on, start without the flag, because it would win over the files.
4. Set `format: LINEAR` for one world, in the file or section for that world only.
5. Restart. The log says `[Linear] Startup conversion done` for each folder of that world with `.mca` files.
6. [Check that it works](#check-that-it-works).
7. Let the server run, restart it once more, and check again.
8. Go on with the next world at step 4.

Worlds in different formats run well on one server, so there is no hurry.

## Keeping a world on .mca

Set `format: ANVIL` for that world **before** the first start with LinearMC, or the start converts it. If it is converted already, set the format, restart, and run `linear convert <world> --to-mca --execute`.

## Check that it works

1. Run `linear stats`. The `f` value of each line must be `f0`. [Observability](../docs/observability.md#the-stats-panel) explains the rest.
2. Look for the files. The number grows as players explore:

   ```bash
   find world -name '*.linear' | wc -l
   ```

3. To check one file without trusting its name, look at its first 9 bytes:

   ```bash
   head -c 9 <file>.linear | od -A n -t x1
   ```

   A V3 file starts with `c3 ff 13 18 3c ca 9d 9a 04`. Older layouts have another last byte.
4. Stop the server. The log must say `LinearMC: final stop drain complete`.

The times of the files change when a region is saved, and not with every change in the game.

## Backups of a running server

A copy of a stopped server is the safest one. For a server that has to run:

1. Set [`save-off-max-duration`](../docs/configuration.md#settings) above the time of your longest backup. Otherwise saving turns on again during the copy.
2. Read the `id` in `world/linear-checkpoint/save-all.done`. The file does not exist before the first `save-all flush`.
3. Run `save-off`, and then `save-all flush`.
4. Wait until the file has a new `id`. Go on only if `failed` is 0:

   ```bash
   grep -q '"failed":0}' world/linear-checkpoint/save-all.done && echo ok
   ```

5. Copy the server folder.
6. Run `save-on`, also when a step before failed.

Copy a `.b_linear` file always together with its `.b_linear.swp`. [Commands](../docs/commands.md#save-commands) describes the file and the time limits.

## Going back to the stock server

A stock server cannot read `.linear` files. Convert everything while LinearMC still runs.

1. Make a [backup](#before-you-change-anything).
2. Set `format: ANVIL` for every world, and remove `-Dlinearmc.format` if you use it. Start the server. Without this step, the next start converts the `.mca` files to `.linear` again.
3. For each world, also those of plugins, run:

   ```text
   linear convert <world> --to-mca --execute
   ```

4. Wait until `linear queue list` shows each job as `Finished`. If one is `Stopped`, `linear queue status <id>` and the log say why.
5. Check each world. The answer must say `0 candidate file(s)`:

   ```text
   linear convert <world> --to-mca
   ```

   If files are left, the server was using them. Restart it and go back to step 3 before players join.
6. Stop the server. This must print nothing:

   ```bash
   find world -name '*.linear' -o -name '*.b_linear' -o -name '*.b_linear.swp'
   ```

   Never delete a file that it prints: its chunks exist nowhere else.
7. Put the stock server jar back, or remove the plugin, and start.

To stop using Linear files but keep LinearMC, do steps 1 to 5.

To return to an older LinearMC, see [Upgrading to 2.0.0](../docs/upgrade-kotlin.md#how-to-go-back).

## When something goes wrong

Find the line of the log in [Observability](../docs/observability.md#log-lines) first.

### The server stops at the start

- **`PROTECTION HALT`:** a file could not be converted. The log names it and the reason, and the file is still there. Free the disk or repair the permissions if that is the reason, and start again. If the file is damaged, restore it, or set that world to `ANVIL` to start without converting it.
- **`is a broken symbolic link`:** mount the disk or repair the link. Do not turn the check off to start a normal game: the server would generate the region again.

### A region is damaged

1. Stop the server.
2. Find the file. The region of a block is x / 512 and z / 512, rounded down. The block -100, 700 is in `r.-1.1`.
3. Move **every** file of that region out of the folder: `r.<x>.<z>.mca`, `.linear`, `.b_linear` and `.b_linear.swp`. If two are there, the server may use the wrong one.
4. Copy the file of the region from the backup. An `.mca` file from before the conversion is fine: the next start converts it.
5. Do the same in `entities` and `poi` if they are damaged too.
6. Start the server.

A copy of the damaged file is in `linear-conflicts`, beside the storage folder.

### Saves fail

If `f` in `linear stats` grows, the changes are only in memory. Free disk space or repair the permissions **before** you stop the server. LinearMC tries again by itself.
