# Shared patches, line 26.3

This folder has no patches now. `scripts/stage.sh folia` copies any
`minecraft-*.patch` or `paper-*.patch` from here before the patches of
[../folia/](../folia/). The CanvasMC overlay does not use this folder.

Put code that both forks need in `adapter/` or `core/`. A patch belongs here only
if it is byte-identical for every leg that stages it, passes the Linear suite on
each, and does not change what the server does with `.mca` files.
