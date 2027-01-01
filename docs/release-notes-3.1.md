<!-- SPDX-License-Identifier: Apache-2.0 -->
<!-- SPDX-FileCopyrightText: 2026 CrossWalk Data -->
# Release notes: 3.1

## Removed steps

- **LDIF Input** (step type `LDIFInput`) and **SAS Input** (step type `SASInput`) are no longer part of the build.
  They depend on libraries (ldapjdk and SassyReader) whose licences could not be confirmed for redistribution
  (CWDI-624).
  Transformations that use them still open: the step shows as missing. Running such a transformation stops at
  start-up with a log line that names the step and says it was removed.
