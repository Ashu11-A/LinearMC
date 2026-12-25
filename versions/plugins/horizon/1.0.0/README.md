# Horizon plugin

LinearMC as a plugin for [Horizon](https://github.com/CraftCanvasMC/Horizon), so you do not need another server jar. One jar runs on Paper, Folia and CanvasMC 26.1 to 26.3.

## Install

1. Set up Horizon with your server and check that it starts.
2. Stop the server and copy the whole server folder to another place. The default format is LINEAR, so the next start converts every `.mca` region of your worlds. To prevent that, add `-Dlinearmc.format=ANVIL` before `-jar`.
3. Put the LinearMC jar in the `plugins` folder. If a file from an older version has a name that ends in `-plugin`, delete it.
4. Start the server through Horizon.
5. Look for these lines in the log. The first one has the kind of your server:

   ```text
   LinearMC: host=PAPER (generic Paper/Folia/Canvas 26.1-26.3 adapter)
   LinearMC: format=LINEAR level=6
   ```

The settings are in `plugins/LinearMC/config.yml`. [Configuration](../../../../docs/configuration.md) explains them, and the [operator manual](../../../../release/OPERATOR-NOTES.md) covers backups and going back.

**Do not just remove the plugin.** The server cannot read `.linear` files without it and would generate those chunks again. [Convert the worlds first](../../../../release/OPERATOR-NOTES.md#going-back-to-the-stock-server).

## For contributors

The jar has three parts:

| Part | What it is |
| --- | --- |
| `src/main` | The mixins, in Java. Each one makes one call to the adapter |
| `src/plugin` | The plugin that Paper loads: it reads the settings and registers the commands |
| Libraries | `adapter/` of this repository with the core and a renamed Kotlin library, and the libraries for zstd, LZ4 and hashes |

Rules:

- The jar is compiled against Paper 26.1.2, the oldest supported version, with `api-version: 26.1`. The tests also run with the other versions.
- It never links against classes that only Folia or CanvasMC has.
- A missing hook must stop the start. [MIXIN-CONTRACT.md](MIXIN-CONTRACT.md) lists every hook and the few that some servers do not have.
- The classes in `src/plugin` must not use the Kotlin library, because the class loader of the plugin has none. The build checks this.
- Never target the internals of Horizon.
- When you test, check the bytes of the files and not their names. The [operator manual](../../../../release/OPERATOR-NOTES.md#check-that-it-works) has the command.
