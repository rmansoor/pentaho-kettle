# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 CrossWalk Data
"""Tests for tools/check_test_baseline.py (CWDI-637). Run: python3 -m unittest discover -s tools -p 'test_*.py'"""
import io
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import check_test_baseline as c  # noqa: E402


def report(root, module, classname, cases):
    """Write a surefire report; cases is a list of (name, outcome) with outcome pass/fail/error/skip."""
    d = Path(root) / module / 'target' / 'surefire-reports'
    d.mkdir(parents=True, exist_ok=True)
    body = ''
    for name, outcome in cases:
        inner = {'pass': '', 'fail': '<failure message="x"/>', 'error': '<error message="x"/>',
                 'skip': '<skipped/>'}[outcome]
        body += '<testcase classname="%s" name="%s">%s</testcase>' % (classname, name, inner)
    (d / ('TEST-%s.xml' % classname)).write_text('<testsuite>%s</testsuite>' % body, encoding='utf-8')


def run(root, baseline_lines, *flags):
    baseline = Path(root) / 'tools' / 'test-baseline.txt'
    baseline.parent.mkdir(parents=True, exist_ok=True)
    baseline.write_text('\n'.join(baseline_lines) + '\n', encoding='utf-8')
    out, err = io.StringIO(), io.StringIO()
    with redirect_stdout(out), redirect_stderr(err):
        code = c.main([str(root), *flags])
    return code, out.getvalue(), err.getvalue()


class BaselineTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def test_only_known_failures_pass(self):
        report(self.root, 'engine', 'a.A', [('t1', 'fail'), ('t2', 'error'), ('t3', 'pass')])
        code, out, _ = run(self.root, ['engine:a.A#t1', 'engine:a.A#t2'])
        self.assertEqual(0, code)
        self.assertIn('known failures seen: 2', out)

    def test_new_failure_fails_and_is_named(self):
        report(self.root, 'engine', 'a.A', [('t1', 'fail'), ('t4', 'fail')])
        code, out, _ = run(self.root, ['engine:a.A#t1'])
        self.assertEqual(1, code)
        self.assertIn('FAIL: engine:a.A#t4', out)

    def test_planted_failure_in_another_module_fails(self):
        report(self.root, 'engine', 'a.A', [('t1', 'fail')])
        report(self.root, 'plugins/json/core', 'j.J', [('ok', 'pass'), ('planted', 'error')])
        code, out, _ = run(self.root, ['engine:a.A#t1'])
        self.assertEqual(1, code)
        self.assertIn('FAIL: plugins/json/core:j.J#planted', out)

    def test_fixed_entries_are_reported_and_only_fail_when_strict(self):
        report(self.root, 'engine', 'a.A', [('t1', 'pass')])
        code, out, _ = run(self.root, ['engine:a.A#t1'])
        self.assertEqual(0, code)
        self.assertIn('fixed: engine:a.A#t1', out)
        code, _, _ = run(self.root, ['engine:a.A#t1'], '--strict')
        self.assertEqual(1, code)

    def test_entry_whose_test_did_not_run_is_not_called_fixed(self):
        report(self.root, 'engine', 'a.A', [('t1', 'skip')])
        code, out, _ = run(self.root, ['engine:a.A#t1', 'engine:b.B#gone'], '--strict')
        self.assertEqual(0, code)
        self.assertNotIn('fixed:', out)
        self.assertIn('did not run', out)

    def test_no_reports_is_an_error_not_a_pass(self):
        code, _, err = run(self.root, [])
        self.assertEqual(2, code)
        self.assertIn('did not run', err)

    def test_comments_and_blank_lines_in_the_baseline(self):
        report(self.root, 'engine', 'a.A', [('t1', 'fail')])
        code, _, _ = run(self.root, ['# header', '', 'engine:a.A#t1  # CWDI-999 real bug'])
        self.assertEqual(0, code)

    def test_module_of_the_root_module(self):
        report(self.root, '.', 'r.R', [('t', 'fail')])
        failed, _ = c.read_reports(self.root)
        self.assertEqual({'.:r.R#t'}, failed)

    def test_parameterised_names_are_kept(self):
        report(self.root, 'core', 'p.P', [('check[0]', 'fail'), ('check[1]', 'pass')])
        code, out, _ = run(self.root, ['core:p.P#check[0]'])
        self.assertEqual(0, code)


if __name__ == '__main__':
    unittest.main()
