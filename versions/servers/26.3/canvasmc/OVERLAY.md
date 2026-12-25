# Canvas overlay, line 26.3

`scripts/stage.sh canvas` applies these patches after Canvas has applied its own.
No file in the patch folders of Canvas changes.

| Folder | Where it goes |
| --- | --- |
| `overlay/nms/` | `canvas-server/src/minecraft/java` |
| `overlay/paper/` | `paper-server` |
| `overlay/config/` | the root of the fork |
| `paper-server/` | copied into `paper-server` |
| `tests/` | `canvas-server/src/test/java`: the suite that runs the tests of the adapter on the patched server |

There is one patch per class, and its first line says what it is for. A patch only
calls `io.linearmc`: every rule is in `adapter/` or `core/`. The script adds their
jar to `canvas-server/build.gradle.kts` through the Maven folder `linearmc-repo/`.

## Where Canvas is not like Folia

The other hooks are those of [../folia/](../folia/README.md), with another context.

| Canvas | Hook |
| --- | --- |
| It ignores the world configuration of Paper | `GlobalConfiguration` has the keys of `canvas-server.yml`. `WorldConfig` has those of `canvas-worlds.yml` and of each `canvas-patch.yml`, and publishes them before the world opens its storage and at each reload |
| It has its own `save-all`, which the management protocol calls too | The hook is in `SaveAllCommand` and calls `RegionSave.run`, which also saves the global data and the dragon fight and sets `lastWorldAutoSave` |
| `World#save` leaves a ticket for each region | `MinecraftServer` handles the ticket with `HostSave.saveRegion` |
| The periodic player save can be turned off (`autosave-players`) | The check stays, and only the save inside it is ours |
| The stop disconnects the players before it saves the chunks | `HostSave.beginStop` comes before that, so the player files wait in memory until `finishStop` |

## A new Canvas build

1. Change the pin and run `scripts/stage.sh canvas`. It checks a whole folder of
   patches before it applies any of them.
2. If a patch fails, edit the class in `proof/fork-canvas` and write the patch
   again with `git diff`. Keep the first line.
3. Run `./gradlew :canvas-server:test --tests net.linear.LinearNmsTestSuite` in the
   fork. `HookTest` and `CanvasTest` fail when a call is gone, or when Canvas
   renamed something that the adapter looks up.
