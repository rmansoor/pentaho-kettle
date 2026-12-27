# Releasing helix-vfs

The plugin's versions follow [Semantic Versioning](https://semver.org): `MAJOR.MINOR.PATCH`, with an optional
pre-release suffix (`1.2.0-rc.1`). The version is the plugin's own: not PDI's (`pdi.version` in `pom.xml` is the PDI it
is built for) and not the shared VFS library's.

- **MAJOR**: an incompatible change a user sees: a connection that no longer loads, a removed field or `vfsc://` behaviour
- **MINOR**: new, backwards-compatible functionality (a new storage type, a new field)
- **PATCH**: backwards-compatible fixes only

## Where the version lives

`VERSION` (in this folder) is the single source of truth. The branch always carries the **next** version as a snapshot
(`0.1.0-SNAPSHOT`); only a release commit, tagged `helix-vfs-vX.Y.Z`, carries a plain version.
`scripts/version.sh` copies it into the poms of this folder and the `helix-vfs-plugin.version` property of
`assemblies/plugins/pom.xml` (the pom that puts the zip into PDI's plugins), and CI fails when they disagree:

```
plugins/helix-vfs/scripts/version.sh                    # 0.1.0-SNAPSHOT
plugins/helix-vfs/scripts/version.sh set 0.2.0-SNAPSHOT # VERSION and every versioned file
plugins/helix-vfs/scripts/version.sh check              # what CI runs
plugins/helix-vfs/scripts/version.sh next minor         # 0.2.0-SNAPSHOT
```

## Builds

| Build | When | Result |
|---|---|---|
| Pull request and push to `helix/11.1` | `helix-vfs.yml` | the plugin built and tested (emulators required), the zip kept as the artifact `helix-vfs-plugin` |
| Server jars | `server-jars.yml` on a push | the zip published for the platform's build as `com.crosswalkdata.helix:helix-vfs-plugin:<VERSION>` |
| Release | run by hand (below) | tag `helix-vfs-vX.Y.Z` and a GitHub release with `helix-vfs-plugin-X.Y.Z.zip` and its `.sha256` |

## Cutting a release

**A release needs the owner's yes.** Nothing releases on a push or a merge.

1. Merge what goes in, and make sure `helix/11.1` is green.
2. **Actions › helix-vfs-release › Run workflow** on `helix/11.1`:
   - **version**: empty releases `VERSION` without `-SNAPSHOT`; or give one, such as `1.0.0` or `1.1.0-rc.1`
   - **next**: where the branch goes afterwards: `minor` (default), `patch` or `major`
3. The workflow builds and tests that exact version, then pushes `helix-vfs X.Y.Z` (tagged `helix-vfs-vX.Y.Z`) and the next
   development version to `helix/11.1` in one atomic push, and publishes the release. If the branch moved during the run,
   the push is refused and nothing is published: run it again.

A pre-release (`X.Y.Z-rc.N`) is published as a GitHub pre-release, and the branch stays on `X.Y.Z-SNAPSHOT`.

## The other line

The same plugin is also built on the PDI 10.1 line (`10.1-spark`, for the PDI 3.x release). It uses the same `VERSION` file
and package; a release is cut from one line only, `helix/11.1`, and the other line takes the same version when it is
merged forward.
