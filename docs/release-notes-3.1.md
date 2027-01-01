<!-- SPDX-License-Identifier: Apache-2.0 -->
<!-- SPDX-FileCopyrightText: 2026 CrossWalk Data -->
# Release notes: 3.1

## Removed steps

- **LDIF Input** (step type `LDIFInput`) and **SAS Input** (step type `SASInput`) are no longer part of the build.
  They depend on libraries (ldapjdk and SassyReader) whose licences could not be confirmed for redistribution
  (CWDI-624).
  Transformations that use them still open: the step shows as missing. Running such a transformation stops at
  start-up with a log line that names the step and says it was removed.

## SNMP

- snmp4j is now 1.10.1 (Apache License 2.0), from Maven Central (CWDI-625).

## Known issues

- **SNMP Trap job entry, "User (SNMP V3)" target: no trap is sent.** The entry reports an error and sends nothing. This
  is not new: it behaved the same with the previous snmp4j (1.9.3d). The "Community (SNMP V1)" target works.
  Tracked as CWDI-626.
