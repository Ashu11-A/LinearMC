# AGENTS.md: LinearMC

Guide for AI agents and contributors. Keep it short: details are in the linked docs
and in `.claude/skills/linearmc-*`.

## What this repo is

LinearMC stores Minecraft regions as compact `.linear` files. Our code is Kotlin, in
two parts that ship as one jar:

- **`core/`**: format, regions, flush, save order, conversion, config and commands.
  Minecraft is not on its classpath.
- **`adapter/`**: what knows the server. Compiled once, against the oldest supported
  one; finds the region classes of Folia and CanvasMC at run time.

Three **legs** connect that jar to a server. They are Java, only call the adapter and
hold no rules:

| Leg | Where | Shape |
| --- | --- | --- |
| Folia fork 26.3 | `versions/servers/26.3/folia/` | paperweight patches (`minecraft-*`, `paper-*`) |
| CanvasMC fork 26.3 | `versions/servers/26.3/canvasmc/` | overlay patches, one per class |
| Horizon plugin 1.0.0 | `versions/plugins/horizon/1.0.0/` | mixins (`src/main`) and Paper plugin (`src/plugin`), for Paper, Folia and CanvasMC 26.1 to 26.3 |

`versions/servers/removed/` is an archive. Never build a leg from it without a port.

## Non-negotiable invariants

1. **Leg parity.** Everything a user can see (command, flag, permission, config key,
   system property, storage folder, save or stop behaviour, statistic) ships on every
   leg in the same change, or has an approved `exempt` in `parity/capabilities.yml`.
   `scripts/parity-check.sh` must pass.
2. **Anvil stays byte-identical**, unless the change is about Anvil. An `.mca` region
   runs the code of the server.
3. **No data loss paths.** Opening or reading must find a region that exists in any
   format (`.mca`, `.linear`, `.b_linear`) before it counts as absent. A file with
   bytes that cannot be read is an error, never an empty region. A source is deleted only after
   its new file was read back and compared. Test with a world that ALREADY EXISTS in
   the other format, never only with fresh ones.
4. **Files are replaced, never edited**: temporary file, fsync, atomic rename, fsync
   of the folder (`SafeFiles` in `core/`).
5. **The hot path does not allocate per chunk** beyond the compressed chunk that is
   kept. Buffers and zstd contexts are reused. A new allocation or copy needs a
   measurement (`docs/performance.md`).
6. **The bytes of a layout never change.** `docs/linear-format-requirements.md` is
   normative.
7. **Patches apply with `git am`**: exact hunk counts, real context, and a blank
   context line is one space. See `CONTRIBUTING.md`.
8. **Mixins.** `MixinDescriptorsTest` checks every hook on each dev bundle. A hook that
   some hosts cannot have uses `require = 0`. Every hook is in `MIXIN-CONTRACT.md`.
9. **A test never kills a server.** It runs to completion and stops the server with the
   `stop` command: no simulated crash, no `timeout`. Only a server that hangs after
   `stop` is killed, as cleanup (TERM, then -9), and then the test FAILED and says so.
10. **Places and language.** Code, identifiers and comments are in English. Scripts live
    in `scripts/`, never in `/tmp`. Scratch work goes in `proof/`, which git ignores.

## Verify before you claim done

```bash
G=versions/plugins/horizon/1.0.0/gradlew
$G -p core test                                      # core
$G -p adapter test                                   # adapter on the oldest server; run it first
$G -p adapter test -PtestBundle=<pin>                # the same classes on another server
(cd versions/plugins/horizon/1.0.0 && ./gradlew test -PdevBundle=<pin>)   # mixins
scripts/stage.sh <folia|canvas>                      # fork workspace in proof/fork-<leg>, as in CI
scripts/preflight.sh [--compile|--tests]             # inventory, pins, patches, parity, import lint
scripts/parity-check.sh                              # capability contract
python3 scripts/lint-java.py [--fix]                 # imports and qualified names
scripts/audit-mixin-sites.sh <server.jar>            # every `new RegionFile` is redirected
scripts/validate-all.sh [--jars]                     # all tests of every leg, one build at a time
```

The pins are `HORIZON_DEV_BUNDLE` in
`versions/plugins/horizon/upstream.horizon-*.properties`. The one with `folia:` is only
for the mixins.

A fork build needs about 5 GB of free memory. Run one at a time, as `validate-all.sh`
does, and stop the Gradle daemons afterwards.

A change to open, save, stop or convert also needs real servers: skill
`linearmc-test`. A server JVM that runs out of memory exits with code 3, which is a
FAIL.

## Workflow

Research, implement, review with a score from 0 to 10 and evidence as `file:line`
(skill `linearmc-review`), fix until every score is 10, then run all the tests (skill
`linearmc-test`).

## Skills index (`.claude/skills/`)

| Skill | Use when |
| --- | --- |
| `linearmc-explore` | Finding code, or the same behaviour on another leg |
| `linearmc-core-dev` | Changing `core/` or `adapter/` |
| `linearmc-leg-port` | Bringing a change to Folia, CanvasMC and Horizon |
| `linearmc-parity` | Adding or checking capabilities, editing `parity/capabilities.yml` |
| `linearmc-test` | Choosing and running tests, real servers, migrations |
| `linearmc-perf` | Benchmarks, profiling, allocation, compression |
| `linearmc-upstream-bump` | New builds of Canvas, Folia, Paper or Horizon, new Minecraft versions |
| `linearmc-release` | Tags, release notes, release gates |
| `linearmc-review` | Scoring a change before merge |

## Key docs

`docs/architecture.md` (how a chunk gets to disk), `docs/configuration.md` (every
setting), `docs/commands.md`, `docs/limitations.md`,
`docs/linear-format-requirements.md` (format), `CONTRIBUTING.md` (build, patches,
ports, releases), `release/RELEASE.md` (pins), `release/TAGS.md` (names).
