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
    def test_missing_smaps_requires_confirmed_exit_after_shutdown(self):
        function = next(n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name == 'sample_owned_memory')
        class Missing:
            def read_text(self): raise ProcessLookupError(3, 'No such process')
        for shutdown, terminal, failure in [(True, True, False), (True, False, True), (False, True, True)]:
            def wait(timeout):
                if not terminal: raise subprocess.TimeoutExpired('emulator', timeout)
                return 0
            scope = {'Path': lambda _: Missing(), 'process': types.SimpleNamespace(pid=123, wait=wait),
                'owned_live': lambda: True, 'memory_errors': [], 'subprocess': subprocess,
                'report': {'shutdownCommandExitCode': 0} if shutdown else {}}
            exec(compile(ast.Module(body=[function], type_ignores=[]), '<memory-sampler>', 'exec'), scope)
            scope['sample_owned_memory']()
            self.assertEqual(failure, bool(scope['memory_errors']), (shutdown, terminal))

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


class OwnedWifiInterruptionTest(unittest.TestCase):
    def test_identity_checked_commands_restore_wifi_even_after_capture_failure(self):
        import json
        import tempfile
        import threading
        function = next(n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name == 'interrupt_owned_wifi')
        for fail_during in [False, True]:
            calls = []
            def adb(*argv, **kwargs):
                calls.append(argv)
                if argv == ('shell', 'cmd', 'wifi', 'help'): self.assertFalse(kwargs['check'])
                if fail_during and argv == ('shell', 'dumpsys', 'connectivity') and ('shell', 'cmd', 'wifi', 'set-wifi-enabled', 'disabled') in calls:
                    raise RuntimeError('capture control failure')
                return types.SimpleNamespace(returncode=0, stdout='set-wifi-enabled enabled|disabled' if argv == ('shell', 'cmd', 'wifi', 'help') else 'owned guest evidence')
            with tempfile.TemporaryDirectory() as directory:
                scope = {'relay': types.SimpleNamespace(lock=threading.Lock(), records=[{'nonce': 'interrupt-ready'}]),
                    'network_stop': types.SimpleNamespace(wait=lambda seconds: False, is_set=lambda: False), 'network_restored': True,
                    'network_errors': [], 'output': Path(directory), 'adb': adb, 'json': json, 'time': __import__('time'),
                    'serial': 'emulator-5580', 'process': types.SimpleNamespace(pid=234), 'start_ticks': '567'}
                exec(compile(ast.Module(body=[function], type_ignores=[]), '<owned-wifi>', 'exec'), scope)
                scope['interrupt_owned_wifi']()
                self.assertEqual(('shell', 'cmd', 'wifi', 'set-wifi-enabled', 'disabled'), calls[3])
                self.assertEqual(('shell', 'cmd', 'wifi', 'set-wifi-enabled', 'enabled'), calls[-1])
                self.assertEqual(fail_during, bool(scope['network_errors']))
                self.assertTrue(scope['network_restored'])

    def test_missing_app_ack_times_out_without_any_network_toggle(self):
        import json
        import tempfile
        import threading
        function = next(n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name == 'interrupt_owned_wifi')
        calls = []
        def adb(*argv, **kwargs):
            calls.append(argv)
            return types.SimpleNamespace(returncode=1, stdout='')
        clock = iter([0, 31])
        with tempfile.TemporaryDirectory() as directory:
            scope = {'relay': types.SimpleNamespace(lock=threading.Lock(), records=[{'nonce': 'interrupt-ready'}]),
                'network_stop': types.SimpleNamespace(wait=lambda seconds: False, is_set=lambda: False),
                'network_restored': True, 'network_errors': [], 'output': Path(directory), 'adb': adb,
                'time': types.SimpleNamespace(monotonic=lambda: next(clock)), 'json': json,
                'serial': 'emulator-5580', 'process': types.SimpleNamespace(pid=234), 'start_ticks': '567'}
            exec(compile(ast.Module(body=[function], type_ignores=[]), '<owned-wifi-ack>', 'exec'), scope)
            scope['interrupt_owned_wifi']()
            self.assertEqual(1, len(calls))
            self.assertEqual(('shell', 'test', '-f', '/sdcard/Android/data/org.mihomet.app/files/vpn-direct-routing/interrupt-armed'), calls[0])
            self.assertTrue(scope['network_restored'])
            self.assertIn('did not acknowledge', scope['network_errors'][0])

if __name__ == '__main__': unittest.main()
