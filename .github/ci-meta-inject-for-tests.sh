#!/bin/bash
# SPDX-FileCopyrightText: 2026 CrossWalk Data
# SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary
# Installs meta-inject-plugins-impl for the Tray plugin's tests (CWDI-330), which run real Metadata Injection steps.
# No registry we use has it for 11.1, and its lineage analyzer needs pentaho-metaverse-api, which none has either. So it
# is built from this branch's source in a copy, without the analyzer and the start-up hook that registers it (lineage
# only), and without its own tests. It is installed in the local Maven repository for this job only; never published.
set -euo pipefail
# beside the original, so the parent (plugins/pom.xml) is found where Maven looks for it
work=plugins/.ci-meta-inject-for-tests
rm -rf "$work"
mkdir -p "$work"
cp -R plugins/meta-inject/. "$work/"
rm -rf "$work"/impl/target "$work"/assemblies/target
rm -f "$work"/impl/src/main/java/org/pentaho/di/trans/steps/metainject/analyzer/MetaInjectAnalyzer.java \
      "$work"/impl/src/main/java/org/pentaho/di/trans/steps/metainject/lifecycle/KettleMetaInjectPluginLifecycleListener.java
python3 - "$work/impl/pom.xml" <<'PY'
import re, sys
p = sys.argv[1]
s = open(p).read()
s, n = re.subn(r'\s*<dependency>\s*<groupId>pentaho</groupId>\s*<artifactId>pentaho-metaverse-api</artifactId>.*?</dependency>', '', s, flags=re.S)
assert n == 1, "pentaho-metaverse-api dependency not found once"
open(p, 'w').write(s)
PY
"$(dirname "$0")/ci-mvn.sh" -B -ntp -f "$work/pom.xml" -pl impl -am install -DskipTests
rm -rf "$work"
