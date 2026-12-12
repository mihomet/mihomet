"""Bounded controls execute the runner's actual teardown function, without ADB/AVD."""
import ast
import re
from pathlib import Path
import subprocess
import types
import unittest

source = Path(__file__).with_name('run-owned-avd.py').read_text()
tree = ast.parse(source)
function = next(n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name == 'finish_owned_emulator')
namespace = {'subprocess': subprocess, 're': re}
exec(compile(ast.Module(body=[function], type_ignores=[]), '<runner-teardown>', 'exec'), namespace)
finish = namespace['finish_owned_emulator']

class TeardownTest(unittest.TestCase):
    def run_control(self, process_exit=0, command_exit=0):
        class Emulator:
            def wait(self, timeout): return process_exit
            def poll(self): return process_exit
            def terminate(self): raise AssertionError('Must not signal a reaped process')
            def kill(self): raise AssertionError('Must not signal a reaped process')
        calls = []
        def adb(*argv, **kwargs):
            calls.append(argv)
            return types.SimpleNamespace(returncode=command_exit if argv == ('emu', 'kill') else 0)
        receipt = {}
        finish(adb, Emulator(), lambda: False, receipt)
        self.assertEqual([('shell', 'am', 'force-stop', 'org.mihomet.app'), ('emu', 'kill')], calls)
        self.assertTrue(receipt['emulatorReaped'])
        self.assertEqual(process_exit, receipt['emulatorExitCode'])
        return receipt

    def test_success_requires_successful_shutdown_and_exit_zero(self):
        self.assertTrue(self.run_control()['normalTeardown'])

    def test_nonzero_reaped_emulator_preserves_failure(self):
        receipt = self.run_control(process_exit=42)
        self.assertFalse(receipt['normalTeardown'])
        self.assertIn('process=42', receipt['teardownError'])

    def test_shutdown_command_failure_preserves_failure(self):
        receipt = self.run_control(command_exit=1)
        self.assertFalse(receipt['normalTeardown'])
        self.assertIn('command=1', receipt['teardownError'])

class CleanupMemoryGuardTest(unittest.TestCase):
    def test_memory_failure_blocks_work_but_allows_identity_checked_shutdown(self):
        function = next(n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name == 'adb')
        calls = []
        def run(argv, **kwargs):
            calls.append(argv)
            return types.SimpleNamespace(returncode=0, stdout='owned-avd\nOK\n')
        scope = {'owned_live': lambda: True, 'memory_errors': ['over limit'],
            'run': run, 'args': types.SimpleNamespace(sdk=Path('/sdk')),
            'serial': 'emulator-5580', 'name': 'owned-avd'}
        exec(compile(ast.Module(body=[function], type_ignores=[]), '<adb-memory-guard>', 'exec'), scope)
        with self.assertRaises(AssertionError): scope['adb']('shell', 'true')
        self.assertEqual([], calls)
        scope['adb']('emu', 'kill', enforce_memory=False)
        self.assertEqual(['emu', 'avd', 'name'], calls[0][-3:])
        self.assertEqual(['emu', 'kill'], calls[1][-2:])
        self.assertEqual(['over limit'], scope['memory_errors'])

class InstrumentationOracleTest(unittest.TestCase):
    def test_exact_positive_count_and_failure_controls(self):
        function = next(n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name == 'instrumentation_passed')
        exec(compile(ast.Module(body=[function], type_ignores=[]), '<runner-junit>', 'exec'), namespace)
        check = namespace['instrumentation_passed']
        self.assertTrue(check(0, 'OK (2 tests)\n', 2))
        for code, text in [(1, 'OK (2 tests)'), (0, 'OK (0 tests)'), (0, 'OK (1 test)'),
                           (0, 'FAILURES!!!\nOK (2 tests)'), (0, 'INSTRUMENTATION_FAILED\nOK (2 tests)'),
                           (0, 'INSTRUMENTATION_STATUS_CODE: -3\nOK (2 tests)')]:
            self.assertFalse(check(code, text, 2), (code, text))

class MemoryGuardTest(unittest.TestCase):
    def test_actual_sampler_records_and_rejects_over_limit(self):
        import tempfile
        function = next(n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name == 'sample_owned_memory')
        class FakePath:
            def __init__(self, value): self.value = value
            def read_text(self): return f'Rss: {self.value} kB\nPss: {self.value} kB\nPrivate_Dirty: 1024 kB\nSwapPss: 0 kB\n'
        for kib, failed in [(2000000, False), (3*1024*1024+1, True)]:
            with tempfile.TemporaryDirectory() as output:
                scope = {'Path': lambda _: FakePath(kib), 'process': types.SimpleNamespace(pid=123),
                    'owned_live': lambda: True, 'memory_samples': [], 'memory_errors': [],
                    'output': Path(output), 'json': __import__('json'), 'time': __import__('time')}
                exec(compile(ast.Module(body=[function], type_ignores=[]), '<memory-sampler>', 'exec'), scope)
                scope['sample_owned_memory']()
                self.assertEqual(failed, bool(scope['memory_errors']))
                self.assertEqual(kib, scope['memory_samples'][0]['PssKiB'])
                self.assertTrue((Path(output)/'host-memory.json').is_file())

if __name__ == '__main__': unittest.main()
