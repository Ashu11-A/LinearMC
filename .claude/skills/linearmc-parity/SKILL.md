---
name: linearmc-parity
description: Keep every LinearMC release feature-identical across the Folia fork, the CanvasMC fork and the Horizon plugin. Use when adding or changing a user-facing capability, checking which leg lacks a feature, editing parity/capabilities.yml, or before tagging a release.
---

# Leg parity contract

No release ships a leg with fewer capabilities. The contract is
`parity/capabilities.yml`, whose header explains the format.

```bash
scripts/parity-check.sh            # evidence and test names exist; lists gaps and missing tests
scripts/parity-check.sh --matrix   # table of capabilities and legs (✅* = supported, a test is missing)
scripts/parity-check.sh --release  # fails on any gap; build.yml runs it before it builds a tag
```

## Rules

- One capability is one behaviour that a user can observe.
- Evidence is `path#symbol`. The symbol must disappear together with the feature: a
  method name or a distinctive statement, never a comment or a common word. In a
  `.patch` only added lines count.
- For the forks, the evidence is the call in the patch or overlay. For shared code, use
  `core:` or the file in `adapter/`.
- `test` names real `*Test` classes. A suite does not count. A behaviour that only a
  real server proves needs a `test_gap`.
- "Not ported yet" is a `gap`. `exempt` is only for a limit of the host that the owner
  approved (`approved: who/when`).

## Adding a capability

1. Add it with `{gap: "..."}` on every leg.
2. Implement it leg by leg (skill `linearmc-leg-port`), and turn each cell into
   `{ev: [...], test: ...}`.
3. When a symbol moved, correct the entry. Never weaken the check.
