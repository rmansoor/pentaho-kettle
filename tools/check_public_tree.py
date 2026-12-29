#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 CrossWalk Data
"""Checks a tree before it goes to a public repository (CWDI-547): no private keys or key files, no tokens, no BSL or
proprietary licence text, no licence-module code, no internal hosts. Scans the files git tracks (or every file with
--all). Prints each finding and exits 1 if there is any.

usage: check_public_tree.py [root] [--all]
"""
import os
import re
import subprocess
import sys

KEY_FILES = re.compile(r'\.(der|key|pem|p12|pfx|helixact|jks|keystore)$', re.I)
# upstream Pentaho test keystores for the FTPS tests: public test fixtures, kept
ALLOWED_KEY_FILES = {
    'plugins/ftps/impl/src/it/resources/org/pentaho/di/job/entries/ftpsget/ftpserver.jks',
    'plugins/put-a-file-with-ftp/impl/src/it/resources/org/pentaho/di/job/entries/ftpput/ftpserver.jks',
}
LEFT_OUT = re.compile(r'^(license|license-issuer|docs/licensing|qa)/|(^|/)LicenseActivationDialog\.java$|'
                      r'(^|/)(license\.sh|License\.bat)$|^\.github/workflows/release-on-merge\.yml$|'
                      r'(^|/)ManifestGetterTest\.java$')
TEXT = [
    ('private key', re.compile(r'-----BEGIN (RSA |EC |DSA |OPENSSH |ENCRYPTED |PGP )?PRIVATE KEY')),
    ('token', re.compile(r'\b(ghp_|gho_|ghs_|github_pat_)[A-Za-z0-9_]{20,}|\bAKIA[0-9A-Z]{16}\b|\bxox[baprs]-[A-Za-z0-9-]{10,}'
                         r'|\bAIza[0-9A-Za-z_-]{35}\b|\bsk_live_[0-9a-zA-Z]{20,}|\bpdil_[A-Za-z0-9]{8,}')),
    ('BSL text', re.compile(r'business source licen[cs]e|\bBSL[- ]?1\.1\b|Pentaho Developer Edition', re.I)),
    ('proprietary licence', re.compile(r'LicenseRef-CrossWalk|CrossWalk[- ]Proprietary|proprietary and confidential', re.I)),
    ('licence-module code', re.compile(r'\borg\.pentaho\.di\.license\b|\bkettle-license\b|HELIX(1|REQ|REL)-[A-Z0-9]')),
    ('internal host', re.compile(r'\b[a-z0-9-]+\.(crosswalkdata|crosswalk)\.(local|internal|corp)\b|\bpdi-license\.internal\b', re.I)),
    ('private repository', re.compile(r'github\.com/crosswalk-data/(pdi-license-portal|pdi-build)\b|maven\.pkg\.github\.com/crosswalk-data', re.I)),
]
# example hosts in documentation and tests are fine
ALLOWED_HOSTS = re.compile(r'\b(tray|worker-\d+|w\d+)\.internal\b')


def files(root, everything):
    if everything:
        for d, dirs, fs in os.walk(root):
            dirs[:] = [x for x in dirs if x not in ('.git', 'target', 'node_modules')]
            for f in fs:
                yield os.path.relpath(os.path.join(d, f), root)
    else:
        out = subprocess.run(['git', '-C', root, 'ls-files', '-z'], check=True, capture_output=True, text=True).stdout
        yield from (f for f in out.split('\0') if f)


def main(argv):
    root = next((a for a in argv if not a.startswith('--')), '.')
    findings = []
    for rel in files(root, '--all' in argv):
        if rel == 'tools/check_public_tree.py':
            continue
        if LEFT_OUT.search(rel):
            findings.append((rel, 0, 'left-out path', rel))
        if KEY_FILES.search(rel) and rel not in ALLOWED_KEY_FILES:
            findings.append((rel, 0, 'key file', rel))
        path = os.path.join(root, rel)
        try:
            with open(path, 'rb') as f:
                data = f.read(4_000_000)
        except OSError:
            continue
        if b'\0' in data[:8000]:
            continue  # binary
        text = data.decode('utf-8', 'replace')
        for n, line in enumerate(text.splitlines(), 1):
            for what, rx in TEXT:
                m = rx.search(line)
                if m and not (what == 'internal host' and ALLOWED_HOSTS.search(m.group(0))):
                    findings.append((rel, n, what, line.strip()[:160]))
    for rel, n, what, line in findings:
        print(f'{rel}:{n}: {what}: {line}')
    print(f'{len(findings)} finding(s)')
    return 1 if findings else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
