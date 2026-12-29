# Semantic versioning

This repository versions its own reactor artifacts using SemVer 2.0. The `VERSION`
file and reactor POM versions must agree. The 9.4-based compatibility line starts
at 1.0.0; the 10.1-based line starts at 2.0.0; the 10.1-based line with the AEL
plugin hooks (branch `10.1-spark`, CWDI-422) starts at 3.0.0. Development uses `-SNAPSHOT`, release
candidates use `-rc.N` (N >= 1), and stable releases use MAJOR.MINOR.PATCH.

- MAJOR: incompatible public/protected Java API, plugin or extension contracts,
  serialized file/repository formats, CLI options/exit codes, license formats,
  or supported Java baselines.
- MINOR: backward-compatible features or new public APIs.
- PATCH: compatible bug fixes and dependency/security updates with no API changes.

The public contract includes the public/protected Java types of shipped JARs and
published Maven coordinates. Kettle additionally covers step, job-entry and database
interfaces, plugin annotations, extension points, `.ktr`/`.kjb` and repository formats,
Pan/Kitchen/Carte CLI options and exit codes, Java 17/21 support and license codes.

Existing Maven group IDs, artifact IDs, Java packages and OSGi symbolic names are
preserved. Release versions are immutable. Build numbers and commits are recorded
in release manifests rather than appended to release versions. Karaf references
must use exact versions: OSGi qualifier ordering differs from SemVer precedence.

Run `python3 tools/check_version.py` before committing. Release tags are `vX.Y.Z`
or `vX.Y.Z-rc.N` and must match VERSION and POMs exactly. Component CI validates
versions; the coordinated build in crosswalk-data/pdi-build resolves cross-repository
dependencies, runs japicmp against the preceding release, enforces the required bump,
and checks Maven coordinate collisions before publication to GitHub Packages.
Non-Java contract changes must declare their required bump and reason in that line's
`component-versions.tsv`; binary comparison cannot infer file or CLI compatibility.

The product release BOM pins each repository version; unchanged components retain
those versions. Kettle owns the distribution version and must advance when its
product manifest changes. Product tags in pdi-build use `pdi-X.Y.Z`.

Both source lines accept compatible fixes. No support end date is implied; publish
an explicit support schedule before promising one to users. Existing license
entitlements continue to apply across majors; this migration does not change keys.
The old Pentaho versions remain available in historical release records. Third-party
plugins should import `org.pentaho:pdi-release-bom` for the target product release.
