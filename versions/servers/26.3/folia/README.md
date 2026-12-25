# Folia server leg, line 26.3

Supported release leg.

Upstream pin: Folia branch ver/26.3.x at eca40f9 (build 26), game version 26.3.
Replaces the archived 26.1.x leg (versions/servers/removed/26.1.x); Folia 26.1.2 hosts use the Horizon plugin.
Pin source: upstream.properties in the parent folder.

Patches live with each fork and are applied at build time. Hunks used by more
than one leg live once in the `common/` folder next door.

The patches only call code of ours; they hold none. The rules live in `core/` and
the part that knows the server in `adapter/`, both at the repo root and both in
the one jar that `scripts/stage.sh` publishes for the fork. `scripts/stage-core.sh`
refuses a patch with code of ours, and `scripts/check-fork-jar.py` a server jar
without the adapter.

| Patch | What it does |
| --- | --- |
| `minecraft-0021` | opens, evicts and upgrades region files in any format |
| `minecraft-0022` | saves players behind their chunks, `save-all` by region |
| `minecraft-0023` | registers `save-all` and the conversion at startup |
| `paper-0014` | the `region-format` keys, global and per world |
| `paper-0015` | `/linear`, `/linearstats`, `saveData` and `--recreateRegionFiles` |

For format, behavior and settings, see `docs/architecture.md`,
`docs/configuration.md`, `docs/observability.md` and `docs/limitations.md`,
plus the operator notes and release notes under `release/`.
