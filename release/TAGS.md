# Tag scheme

A release tag is always `v<X.Y.Z>-release.<N>`.

- `X.Y.Z` names the patch set. A change of ours raises it.
- `N` counts the releases of that set, from 1. A rebuild, or a build against a
  newer upstream, raises only `N`.

| Tag | Meaning |
| --- | --- |
| `v2.0.0-release.1` | First release of the 2.0.0 patch set |
| `v2.0.0-release.2` | A later release of the same patch set |

The first tag of this form is `v1.1.4-release.1`. Never create a new plain
`vX.Y.Z` tag. Never move, delete or alias a tag that exists, including the old
plain ones (`v1.0.0` to `v1.1.3`, `v1.2.0`, `v1.3.0`).

## Asset names

An asset name has the base version without the release counter, and the number of
the upstream build as `+build.<N>`:

- `linearmc-folia-26.3-2.0.0+build.30.jar`
- `linearmc-canvas-26.3-2.0.0+build.1060.jar`
- `linearmc-horizon-26.1-26.3-2.0.0+build.90.jar`

The forks have the Minecraft version in the name. The Horizon plugin has the
range that its one jar supports. The release text writes the build as `#N`, but
GitHub rewrites a `#` in a file name, so the name uses `+build.N`.
