# Horizon plugin

The Horizon plugin brings LinearMC to a server through bytecode mixins, so you
don't need to rebuild a fork. One jar covers Paper, Folia and CanvasMC
26.1-26.3. It never links against Canvas-only or Folia-only classes, which keeps
it portable across those hosts and across patch releases in the 26.x line.

The jar has three parts: the mixins in Java (`src/main`), the plugin that Paper
loads with the commands (`src/plugin`), and the libraries. One of those is
`adapter/` of this repository, with the core and a renamed Kotlin library.
Each mixin method makes one call to the adapter, and the forks use the same one.

Install:

- Put the mixin jar in the plugins folder. That is the only jar. The old
  `-plugin` side jar carried the Paper classes without their dependencies and
  could never load on its own, so it is no longer published.
- The shipped default format is LINEAR. Change it in
  `plugins/LinearMC/config.yml`, or with `-Dlinearmc.format` on the server
  startup command line (see `docs/configuration.md`).

Compatibility contract:

- Build target: Paper dev bundle 26.1.2 (oldest supported line), `api-version: 26.1`.
- Tested against 26.1.2, 26.2 and 26.3 on every push by `test.yml`.
- Hosts: Paper, Folia, CanvasMC and compatible forks. The enable log names
  the detected family (`host=CANVAS|FOLIA|PAPER`).
- Every storage injector is required. `MixinDescriptorsTest` applies the mixins
  to each dev bundle, one of them of Folia, and looks for every hook.

When verifying, trust the superblock bytes on disk, never the file names. In
the past the injector did not fail the boot when a patch missed, so a file with
the expected name could hide a miss.

Never target Horizon internals, except the supported inject package, logging
frameworks or the mixin framework itself. A required patch must fail fast when
its target is missing.

The two classes in `src/plugin` must not use the Kotlin library, because the
plugin class loader of Paper has none. The build checks that.

For format, settings and monitoring, see `docs/architecture.md`,
`docs/configuration.md` and `docs/observability.md`.
