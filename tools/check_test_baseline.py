#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 CrossWalk Data
"""Fail on any failing unit test that is not in the committed baseline (CWDI-637).

Reads the Surefire XML reports (target/surefire-reports/TEST-*.xml) of every module under the given root and
compares the failing tests with tools/test-baseline.txt. One baseline line is `module:class#method`, with an optional
trailing `  # comment` (an issue key for a real bug). Exit codes: 0 no new failure, 1 a failing test is not in the
baseline, 2 usage error or no reports at all (so a build that never ran the tests can't pass).

Known failures are reported but don't fail the check. Baseline entries whose test ran and passed are listed as fixed
(remove them from the baseline); with --strict they fail the check, so the list can only shrink.
"""
import argparse
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


def read_baseline(path):
    """Set of test ids from a baseline file; blank lines and #-lines are ignored."""
    ids = set()
    for line in Path(path).read_text(encoding='utf-8').splitlines():
        line = line.split('  #', 1)[0].strip()
        if line and not line.startswith('#'):
            ids.add(line)
    return ids


def module_of(report, root):
    """The module directory (relative to root) that owns target/surefire-reports/<report>."""
    return report.parent.parent.parent.relative_to(root).as_posix() or '.'


def read_reports(root):
    """(failed, passed) sets of ids over all reports under root; raises LookupError when there are none."""
    root = Path(root).resolve()
    failed, passed = set(), set()
    reports = sorted(root.glob('**/target/surefire-reports/TEST-*.xml'))
    if not reports:
        raise LookupError('no surefire reports under %s: the tests did not run' % root)
    for report in reports:
        module = module_of(report, root)
        for case in ET.parse(report).getroot().iter('testcase'):
            test_id = '%s:%s#%s' % (module, case.get('classname'), case.get('name'))
            if case.find('failure') is not None or case.find('error') is not None:
                failed.add(test_id)
            elif case.find('skipped') is None:
                passed.add(test_id)
    return failed, passed


def compare(failed, passed, baseline):
    """(new failures, known failures seen, fixed baseline entries, baseline entries not run)."""
    new = sorted(failed - baseline)
    known = sorted(failed & baseline)
    fixed = sorted((baseline - failed) & passed)
    not_run = sorted(baseline - failed - passed)
    return new, known, fixed, not_run


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    parser.add_argument('root', nargs='?', default='.', help='repository root (default: .)')
    parser.add_argument('--baseline', default=None, help='baseline file (default: <root>/tools/test-baseline.txt)')
    parser.add_argument('--strict', action='store_true', help='also fail when a baseline test now passes')
    args = parser.parse_args(argv)
    baseline_path = args.baseline or str(Path(args.root) / 'tools' / 'test-baseline.txt')
    try:
        baseline = read_baseline(baseline_path)
        failed, passed = read_reports(args.root)
    except (OSError, LookupError) as e:
        print('check_test_baseline: %s' % e, file=sys.stderr)
        return 2
    new, known, fixed, not_run = compare(failed, passed, baseline)
    print('tests: %d failed, %d passed; baseline: %d entries' % (len(failed), len(passed), len(baseline)))
    print('known failures seen: %d' % len(known))
    if not_run:
        print('baseline entries whose test did not run (module skipped or test removed): %d' % len(not_run))
    if fixed:
        print('baseline entries that now PASS (remove them from the baseline): %d' % len(fixed))
        for t in fixed:
            print('  fixed: %s' % t)
    if new:
        print('NEW failing tests, not in the baseline: %d' % len(new))
        for t in new:
            print('  FAIL: %s' % t)
        return 1
    if fixed and args.strict:
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
