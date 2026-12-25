# Canvas server leg, line 26.3

Supported release leg (ships under v1.4.0-release.2 as
`linearmc-canvas-26.3-1.4.0+build.1060.jar`).

Upstream pin: Canvas `main` at `7b8da22c`, game version 26.3, build **#1060**.
Pin source: upstream.canvas.properties in the parent folder.
The Folia leg for this line is in `../folia/`.

The Linear hunks are applied after the upstream apply, each folder behind a
check, and only call the Kotlin adapter in `adapter/`. `OVERLAY.md` next to this
file has the details.

Canvas 26.1.2 and 26.2 have been unsupported since v1.1.4-release.1. Their legs
are archived under `versions/servers/removed/` and are not built or tested.

For format, settings and operation, see `docs/architecture.md`,
`docs/configuration.md`, the operator notes and the release notes.
