---
name: linearmc-review
description: Expert review of a LinearMC change with a 0-10 score per dimension backed by file:line evidence, repeated until 10. Use after implementing anything non-trivial, before merging or releasing, or when asked to review a diff.
---

# Expert review loop

Review, fix every finding, review again until each score is 10. Then run the tests (skill
`linearmc-test`).

Give a reviewer the diff (`git diff main...HEAD`), not your conclusions. Use at most 3
reviewers at the same time, with prompts in English.

## Dimensions

| Dimension | Must check |
| --- | --- |
| Data safety | A region is found in every format; nothing unreadable counts as absent; atomic and synced writes; a source is deleted only after its copy was compared; stop and save order; what a crash between any two steps leaves; the way back |
| Threads | One copy of a region in memory; no I/O under a short lock; no forced flush on a pool thread; eviction or conversion while another thread uses the file |
| Leg parity | The same behaviour on Folia, CanvasMC and Horizon with its three hosts; `parity/capabilities.yml` updated |
| Place of the code | Rules in `core/`, server types in `adapter/`, only calls in patches and mixins; a test per public behaviour |
| Upstream | Mixins checked on every pinned bundle; `require = 0` only where a host lacks the method; `HookTest`, `MIXIN-CONTRACT.md` and `OVERLAY.md` updated; patches clean with `git am` |
| Performance | No new allocation, copy or system call per chunk without a measurement |

## Scoring

- Every score has evidence: `path:line`, the code, or the output of a command.
- Below 10, list the exact fixes. For a 10, say why nothing is left.
- A claim without proof ("should work on Folia") limits the score to 7 until a test or a
  real server proves it.
- The result is a table of dimension, score and evidence, and then the list of fixes.
