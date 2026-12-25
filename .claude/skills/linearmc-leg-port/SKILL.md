---
name: linearmc-leg-port
description: Land one change on all three LinearMC legs (Folia patches, CanvasMC overlay, Horizon mixins). Use when editing paperweight patches, overlay patches, mixins or plugin code, or when a feature exists on one leg but not on another.
---

# Bringing a change to every leg

Order: core and adapter (skill `linearmc-core-dev`), Folia, CanvasMC, Horizon, parity
contract. A leg only calls the adapter. If you write a rule in a patch or a mixin, move
it.

## Folia (`versions/servers/26.3/folia/`)

- `CONTRIBUTING.md`, "Patch conventions", has the format and how to edit a patch.
- Edit the last patch that touches a line, so the context of later patches stays right.
- Add each new call to `HookTest` in `adapter/src/test/kotlin/io/linearmc/server/`.

## CanvasMC (`versions/servers/26.3/canvasmc/`)

- `OVERLAY.md` has the folders and what differs from Folia.
- The patches apply with `git apply` on top of the patches of Canvas, which changes the
  same classes (`MinecraftServer`, `SaveAllCommand`, `RegionFileStorage`). Read the
  Canvas code around the hook; do not copy the Folia hunk.
- Settings are in the files of Canvas, not in `paper-world-defaults.yml`.
- `CanvasTest` covers what only Canvas has.

## Horizon (`versions/plugins/horizon/1.0.0/`)

- `src/main` has the mixins, listed in `mixins.linearmc.json`. `src/plugin` has the
  commands and loads the settings.
- Paper has no region classes. A target that only some hosts have uses `require = 0`, and
  the adapter asks `RegionSave.hasRegions()`.
- Add each hook to the table of `MIXIN-CONTRACT.md` and to the map in
  `MixinDescriptorsTest`. Run that test on every pin, the one of Folia too.
- No dev bundle of CanvasMC exists for 26.x: test there on a real server.

## Move together

- [ ] The same commands, flags, permissions, keys and defaults on every leg.
- [ ] `parity/capabilities.yml` updated for every leg, and `scripts/parity-check.sh`
      green.
- [ ] A test on each leg that fails without the change.
- [ ] `docs/commands.md`, `docs/configuration.md` and `CHANGELOG.md` when users see it.
