# Canvas overlay, line 26.3

`scripts/stage.sh canvas` applies these patches after Canvas applied its own. No file of the upstream patch folders changes. Pin: `../upstream.canvas.properties`.

| Folder | Applied in |
| --- | --- |
| `overlay/nms/` | `canvas-server/src/minecraft/java` |
| `overlay/paper/` | `paper-server` |
| `overlay/config/` | the root of the fork |
| `paper-server/` | copied into `paper-server` |
| `tests/` | the suite that runs the tests of the adapter against the patched server |

There is one patch for each class, and its first line says what it is for. A patch only calls `io.linearmc`: every rule is in `adapter/` or `core/`, whose jar the script adds to `canvas-server/build.gradle.kts` through the Maven folder `linearmc-repo/`.

## Where Canvas is not like Folia

The other hooks are those of `../folia/patches/`, with another context.

| Canvas | Hook |
| --- | --- |
| It ignores the world configuration of Paper | `GlobalConfiguration` has the keys of `canvas-server.yml`, `WorldConfig` those of `canvas-worlds.yml` and of each `canvas-patch.yml`. `WorldConfig.buildForLevel` publishes them before the world opens its storage, and again at `/canvas reload`. |
| It has its own `save-all`, which the management protocol calls too | The hook is in `saveAllAsync`. `RegionSave` also does the steps for the global data, the dragon fight and `lastWorldAutoSave`. |
| `World#save` leaves a ticket for each region | `MinecraftServer.tickChildren` consumes it with `HostSave.saveRegion`. |
| It can turn the periodic player save off (`autosave-players`) | The check stays, and only the save in it is ours. |
| The stop disconnects the players before it saves the chunks | `HostSave.beginStop` comes before that, so the player files wait in memory until `finishStop`. |

## A new Canvas build

1. Change the pin and run `scripts/stage.sh canvas`. It checks each folder of patches before it applies any.
2. For a patch that fails, edit the class in `proof/fork-canvas` and write the patch again with `git diff`. The first line stays.
3. Run `:canvas-server:test --tests net.linear.LinearNmsTestSuite`. `HookTest` and `CanvasTest` fail when a call is gone or Canvas renamed something that the adapter looks up.
