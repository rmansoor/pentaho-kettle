<!-- SPDX-License-Identifier: Apache-2.0 -->
<!-- SPDX-FileCopyrightText: 2026 CrossWalk Data -->
# Release notes: 3.1

## Removed steps

- **LDIF Input** (step type `LDIFInput`) and **SAS Input** (step type `SASInput`) are no longer part of the build.
  They depend on libraries (ldapjdk and SassyReader) whose licences could not be confirmed for redistribution
  (CWDI-624).
  Transformations that use them still open: the step shows as missing. Running such a transformation stops at
  start-up with a log line that names the step and says it was removed.

## XSLT and XML output

- Saxon 9.1 is replaced by **Saxon-HE 12** (CWDI-614). The XSLT step and job entry's SAXON option now support XSLT
  2.0 and 3.0. Saxon-HE also registers itself as the default JAXP transformer, as Saxon 9.1 did, so the JAXP option
  and other XML steps keep using Saxon.
- **XML Join**: when the target document has a default namespace and the joined elements have none, the output now
  keeps the root's `xmlns="..."` and writes `xmlns=""` on the joined element. Saxon 9.1 dropped the root's
  declaration, which silently moved the root out of its namespace.
