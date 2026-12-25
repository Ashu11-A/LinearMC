# Contributing

This repository has the storage code (`core/`, `adapter/`) and what connects it to
each server: patches for Folia, an overlay for CanvasMC, a plugin for Horizon. It
is not a fork checkout. The scripts put our files into a pinned clone of the
server at build time.

[docs/architecture.md](docs/architecture.md) explains the parts. [AGENTS.md](AGENTS.md)
has the rules that no change may break.

## Build from source

You need Java 25. A fork build needs network access and about 5 GB of free memory.

```bash
scripts/build.sh --mc 26.3                # Folia: proof/build-26.3/folia-server/build/libs/folia-paperclip-*.jar
scripts/validate-all.sh --jars            # tests every leg, and builds the jars of both forks and of the plugin
```

The plugin alone: `./gradlew build` in `versions/plugins/horizon/1.0.0/`. The jar to
install is `build/libs/horizon-plugin-<version>.jar`, not the one that ends in
`-plugin.jar`.

## Run preflight before pushing

It finds staging mistakes in seconds that would cost a long CI build.

```bash
scripts/stage.sh folia          # once: creates proof/fork-folia, which preflight reads
scripts/preflight.sh            # inventory, pins, patches, parity, import lint
scripts/preflight.sh --compile  # also compiles the fork
scripts/preflight.sh --tests    # also runs the Linear suite on the fork
```

Exit code 0 means that you can push. `--folia-dir <dir>` selects another checkout.

## Where a change goes

| Change | Place |
| --- | --- |
| A rule: format, flush, save order, conversion, setting, command | `core/` |
| Something that needs a Minecraft or Paper type | `adapter/` |
| The point where the server calls us | a patch, the overlay or a mixin: one short call |

Do the core first, then the adapter, and then all three legs in the same change.

## Patch conventions

These rules are for the Folia patches. [OVERLAY.md](versions/servers/26.3/canvasmc/OVERLAY.md)
has the ones for CanvasMC.

- **Place.** `minecraft-*.patch` goes to `folia-server/minecraft-patches/features/`
  and `paper-*.patch` to `folia-server/paper-patches/features/`.
- **Name.** `<area>-<NNNN>-<Subject>.patch`, with the text of its `Subject:` line.
  The next free numbers are `minecraft-0024` and `paper-0016`. Preflight expects
  exactly 3 `minecraft` and 2 `paper` patches, so change that check when you add one.
- **Only calls.** A patch must not create files in `io/linearmc/` or `net/linear/`.
  `scripts/stage-core.sh` refuses it.
- **Anvil stays as it is.** What the server does with `.mca` files must not change,
  unless the change is about Anvil.
- **Exact hunks.** paperweight uses `git am`, which refuses counts that `git apply`
  accepts. The old count is context plus `-` lines, the new one context plus `+`
  lines. A blank context line is one space. Copy the context from the real file.

To edit a patch:

1. Run `scripts/stage.sh folia`.
2. Edit the applied tree in `proof/fork-folia` (`folia-server/src/minecraft/java` or
   `paper-server`).
3. Commit with `--fixup` into the commit of that patch, and autosquash.
4. Run `./gradlew :folia-server:rebuildAllServerFeaturePatches` and copy the patch
   back.

After a small edit by hand, `python3 scripts/patch-recount.py <file.patch>` corrects
the counts.

## The build-file hunk

The forks take the adapter from a Maven folder, `linearmc-repo/`, that
`scripts/stage.sh` creates in the fork. It must be a repository: with a plain jar
file the fork compiles, but the server jar leaves the adapter out without a warning.

- **Folia:** `versions/servers/<line>/folia/build-hunk.py` adds the repository and
  the dependencies to `folia-server/build.gradle.kts.patch`. A script does it because
  `git` cannot read the headers that paperweight uses there. It stops when upstream
  moved the place.
- **CanvasMC:** `scripts/stage.sh canvas` adds them to `canvas-server/build.gradle.kts`.
- **Horizon:** its `build.gradle.kts` puts the adapter and the libraries inside the
  plugin jar.

`scripts/check-fork-jar.py <jar>` checks that a finished server jar has the adapter.

The versions of zstd, LZ4 and the hash are in `core/build.gradle.kts`, in the
Horizon `build.gradle.kts`, in `build-hunk.py` and in `scripts/stage.sh`. Change them
together. The forks use the LZ4 of Minecraft.

## Porting to a new MC version

Each line has a folder `versions/servers/<line>/` with its pins
(`upstream.properties`, `upstream.canvas.properties`) and its legs (`folia/`,
`canvasmc/`). Start a Folia line with the script, never by copying folders:

```bash
scripts/new-version.sh --dry-run 26.4.x ver/26.4.x <ref>   # shows the plan
scripts/new-version.sh 26.4.x ver/26.4.x <ref>             # copies the newest line, pins it, applies the patches
```

1. Port each patch that was refused. Keep its name and number, so that lines can be
   compared. Keep its behaviour, unless the new base forces a change.
2. Check `MC_VERSION` in the new `upstream.properties`: the script guesses it.
3. Run `scripts/preflight.sh`, and then `scripts/build.sh --mc 26.4.x`.
4. Add the CanvasMC leg by hand when there is a Canvas pin.
5. For Horizon, add `versions/plugins/horizon/upstream.horizon-<mc>.properties`. CI
   tests every pin with that name.
6. Update the table in [release/RELEASE.md](release/RELEASE.md#2-version-pins).

The legs in `versions/servers/removed/` are an archive. Do not build one again
without a port.

## Leg parity

Everything a user can see ships on Folia, CanvasMC and Horizon in the same change:
commands, flags, permissions, settings and defaults, saved files, save and stop
behaviour, statistics and events.

- [parity/capabilities.yml](parity/capabilities.yml) is the contract. Its header
  explains the format.
- `scripts/parity-check.sh` runs on every push, as a part of preflight. With
  `--release` it refuses any `gap`, and it runs before a tag is built.
- Each key in the table of `docs/configuration.md` must be in the `config.yml` of the
  plugin (`versions/plugins/horizon/1.0.0/src/plugin/resources/`) and be read by the
  adapter. Preflight checks both, with a few named exceptions.
- A change to open, save, stop or convert also needs a PASS of
  `scripts/migration-smoke.sh` on each affected server.

## Tests

```bash
versions/plugins/horizon/1.0.0/gradlew -p core test
versions/plugins/horizon/1.0.0/gradlew -p adapter test                       # oldest server, compiles the classes
versions/plugins/horizon/1.0.0/gradlew -p adapter test -PtestBundle=<pin>    # the same classes on another server
(cd versions/plugins/horizon/1.0.0 && ./gradlew test -PdevBundle=<pin>)      # the mixins
scripts/validate-all.sh                                                      # all of these, both forks and preflight
```

`<pin>` is `HORIZON_DEV_BUNDLE` in `versions/plugins/horizon/upstream.horizon-*.properties`.
The adapter takes only the Paper pins. The mixins also take the one that starts with
`folia:`.

- The tests are JUnit 5, in `src/test/kotlin`.
- The forks have no tests of their own to maintain. They get the ones of the adapter
  compiled, in its `tests` jar, and run them on the patched server.
- The Gradle task of a fork runs only classes named `*TestSuite`. Ours is
  `LinearNmsTestSuite`, which selects the package `io.linearmc.server`. A test in
  another package never runs there.
- `HookTest` checks that every call of the patches is there. Add each new one.

The skill [linearmc-test](.claude/skills/linearmc-test/SKILL.md) lists the tests on
real servers.

## CI

| Workflow | Runs on | Jobs |
| --- | --- | --- |
| `test.yml` | every push and pull request | `static` (YAML, shell, preflight), `adapter` (core and adapter), `unit` (Folia fork and its suite), `horizon` (one per bundle), `config-check` |
| `build.yml` | `v*` tags, published releases, by hand | `discover` (parity gate, legs), `build` (jars, suites, boot checks), `release` (attaches the jars), `release-notes` (table of upstream builds) |

CI stages the forks with `scripts/stage.sh`, like a local build. Every `gh release`
command has `--repo`, and jars are found as `folia-paperclip-*.jar`, because the end
of the name has changed before. Preflight checks both.

## Cutting a release

[release/TAGS.md](release/TAGS.md) has the names of tags and jars.

1. `scripts/validate-all.sh` and `scripts/parity-check.sh --release` pass, and so do
   the tests on real servers.
2. `CHANGELOG.md` has the changes, the pins are right, and
   [release/RELEASE.md](release/RELEASE.md) shows the same pins.
3. Push to `main` and wait until `test.yml` is green.
4. Publish a GitHub release with the tag `vX.Y.Z-release.N`. The release must exist,
   because `build.yml` attaches the jars to it.
5. `build.yml` builds and attaches one jar per leg, sets the version inside the plugin
   from the tag, and writes the table of upstream builds into the release text.
6. Check that the three jars are there, with the names of `TAGS.md`.

Write the entry in `CHANGELOG.md` in the change that needs it, not at the release.

## Documentation

[docs/DOC-REQUIREMENTS.md](docs/DOC-REQUIREMENTS.md) has the rules. The main one:
every claim has a source in the repository, and what was not measured is said to be
so. `README.md` must be enough to install and run LinearMC. `docs/` has the detail,
and `release/` the pages for operators.
