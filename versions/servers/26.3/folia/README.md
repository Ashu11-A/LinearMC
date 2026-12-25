# Folia server leg, line 26.3

Five small patches connect Folia to the adapter. They only call `io.linearmc`:
every rule is in `adapter/` or `core/`, at the root of the repository. The pin is
in [../upstream.properties](../upstream.properties).

| Patch | What it does |
| --- | --- |
| `minecraft-0021` | Opens, evicts and upgrades region files in any format; allows `--forceUpgrade` and `--recreateRegionFiles` again |
| `minecraft-0022` | Saves players after their chunks, `save-all` by region, the stop, `save-off` |
| `minecraft-0023` | Registers `save-all`, and converts worlds before plugins load |
| `paper-0014` | The `region-format` keys, for the server and for each world |
| `paper-0015` | `/linear` and `/linearstats`, `Player#saveData`, and the upgrader for `--recreateRegionFiles` alone |

`scripts/stage.sh folia` builds the adapter jar, puts it in the `linearmc-repo/`
folder of the fork, adds the dependencies with `build-hunk.py`, and applies the
patches.

`tests/LinearNmsTestSuite.java` is the only test source here. It runs the
compiled tests of the adapter on the patched server. `HookTest` fails when a call
of a patch is gone, so add every new call to it.

[CONTRIBUTING.md](../../../../CONTRIBUTING.md) has the rules for patches, and
[architecture.md](../../../../docs/architecture.md) what the calls do.
