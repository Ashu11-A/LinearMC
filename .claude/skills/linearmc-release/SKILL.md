---
name: linearmc-release
description: "Cut a LinearMC release - tag scheme vX.Y.Z-release.N, jar asset names with +build.N, release notes with the upstream #N builds, parity and test gates. Use when preparing, tagging, drafting notes for, or verifying a release."
---

# Releasing LinearMC

The steps are in `CONTRIBUTING.md`, "Cutting a release". The names of tags and jars are
in `release/TAGS.md`. The pins are in `release/RELEASE.md`. Do not repeat them elsewhere.

**Never publish a release or push a tag without the explicit approval of the user.**

## Gates (all must pass)

1. `scripts/parity-check.sh --release`: no `gap`. `build.yml` refuses a tag otherwise.
2. `scripts/validate-all.sh --jars` locally, and `test.yml` green on the commit.
3. The tests on real servers with the built jars, with old worlds and a clean stop
   (skill `linearmc-test`). Record the sha256 of each jar and the results.
4. No `TODO(` is left that the release text presents as done:
   `grep -rn 'TODO(' README.md docs release`.
5. `CHANGELOG.md` has the entry, and the compatibility table in `README.md` matches the
   pins.

## Notes

- A release that only follows upstream has an introduction and the build table, nothing
  else.
- `scripts/release-notes.py` writes the table between two HTML markers. Do not write it
  by hand.
- The version inside the plugin comes from the tag. There is no file to edit.
- Drafts are in `release/notes-drafts/`.

## Afterwards

```bash
gh release view vX.Y.Z-release.N --repo Ashu11-A/LinearMC
```

Three jars, the names of `TAGS.md`, and the build table in the text. If one leg failed,
build only that one again (`release/RELEASE.md`, "Per-version builds").
