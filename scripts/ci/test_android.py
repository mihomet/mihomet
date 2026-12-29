"""Lightweight controls for the actual CI planner/readers; no build, socket, ADB or emulator."""
import contextlib
import copy
import io
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import types
import unittest
import warnings
from unittest.mock import patch
import zipfile

import android
import android_inventory as inventory


class AndroidInventoryTest(unittest.TestCase):
    def test_current_sources_are_classified_exactly_once(self):
        data, found = inventory.load()
        self.assertEqual(set(found), {row['test'] for row in data['tests']})
        self.assertTrue(all(row['gate'] and row['runner'] for row in data['tests'] if row['lane'] in inventory.EXTERNAL))

    def test_core_methods_are_mutually_applicable(self):
        data, _ = inventory.load()
        for api in [26, 35]:
            old = inventory.plan(data, 'native', api, 'old')['selected']
            new = inventory.plan(data, 'native', api, 'new')['selected']
            self.assertTrue(any('realOldImageLegacyTunnelAndFeatureRefusal' in t for t in old))
            self.assertFalse(any('nativeSelectionFallback' in t or 'conflictingOutbound' in t for t in old))
            self.assertTrue(any('nativeSelectionFallback' in t for t in new))
            self.assertFalse(any('realOldImageLegacyTunnel' in t for t in new))
            for row in inventory.plan(data, 'platform', api)['selected']:
                self.assertNotIn(row, old + new)

    def test_api26_noops_are_not_reported_as_passes(self):
        data, _ = inventory.load()
        before = inventory.plan(data, 'client', 26)
        after = inventory.plan(data, 'client', 35)
        for token in ['shrinkingExpandedWidget', 'android12WidgetColors', 'android12HostColors']:
            self.assertFalse(any(token in t for t in before['selected']))
            self.assertTrue(any(token in t for t in after['selected']))
        self.assertTrue(any('leaveRenderedBusyAction' in row['test'] for row in before['notExecuted']))

    def test_unknown_native_lane_and_external_shortcut_refuse(self):
        data, _ = inventory.load()
        for lane, core in [('native', None), ('native', 'guess'), ('direct', 'new'), ('profile', 'new'), ('recreation', None)]:
            with self.assertRaises(ValueError):
                inventory.plan(data, lane, 35, core)

    def test_new_unclassified_and_stale_methods_fail_closed(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get('MIHOMET_CI_SELFTEST_TMP')) as directory:
            root = Path(directory)
            source = root/'app/src/androidTest/kotlin/MiniTest.kt'
            source.parent.mkdir(parents=True)
            code = 'package fixture\nimport org.junit.Test\nclass MiniTest { @Test fun first() {}\n%s\n}\n'
            source.write_text(code % '')
            (root/'scripts/ci').mkdir(parents=True)
            spec = root/'scripts/ci/android-tests.json'
            spec.write_text(json.dumps({'schema': 1, 'tests': [{'test':'fixture.MiniTest#first','lane':'platform','apis':[26,35]}]}))
            inventory.load(root)
            source.write_text(code % '@Test fun unclassified() {}')
            with self.assertRaisesRegex(ValueError, 'unclassified'):
                inventory.load(root)
            source.write_text(code % '')
            spec.write_text(json.dumps({'schema':1,'tests':[]}))
            with self.assertRaisesRegex(ValueError, 'drift'):
                inventory.load(root)

    def test_comments_and_json_cannot_create_test_methods(self):
        code = 'package sample\n/* @Test fun no() {} /* nested */ */\nval x = "@Test fun no2()"\nclass MiniTest { @Test fun real() {} }'
        stripped = inventory.code_only(code)
        self.assertEqual(1, stripped.count('@Test'))
        self.assertIn('fun real', stripped)
        with self.assertRaises(ValueError):
            inventory.code_only('/* not closed')


class AndroidReaderTest(unittest.TestCase):
    target = 'org.mihomet.app.MiniTest#first'

    def output(self, target=None):
        klass, method = (target or self.target).split('#')
        return '\n'.join(f'INSTRUMENTATION_STATUS: class={klass}\nINSTRUMENTATION_STATUS: test={method}\nINSTRUMENTATION_STATUS: numtests=1\nINSTRUMENTATION_STATUS_CODE: {code}' for code in [1, 0]) + '\nOK (1 test)\nINSTRUMENTATION_CODE: -1\n'

    def test_exact_real_runner_protocol_is_required(self):
        self.assertTrue(android.instrumentation_result(0, self.output(), self.target)['passed'])

    def test_fail_skip_duplicate_wrong_method_and_fake_summary_refuse(self):
        good = self.output()
        cases = [(1, good), (0, good.replace('STATUS_CODE: 0','STATUS_CODE: -2')),
                 (0, good.replace('STATUS_CODE: 0','STATUS_CODE: -3')),
                 (0, good.replace('STATUS_CODE: 0','STATUS_CODE: -4')),
                 (0, good + good), (0, self.output(self.target.replace('#first','#other'))),
                 (0, good.replace('numtests=1','numtests=2')),
                 (0, 'OK (1 test)\nINSTRUMENTATION_CODE: -1\n'),
                 (0, good + 'INSTRUMENTATION_RESULT: shortMsg=Process crashed\n')]
        for code, text in cases:
            with self.subTest(code=code, text=text):
                with self.assertRaises(ValueError):
                    android.instrumentation_result(code, text, self.target)

    def test_signer_parser_preserves_strict_single_cert_equality_input(self):
        cert = 'a1' * 32
        self.assertEqual(cert, android.certificate('Signer #1 certificate SHA-256 digest: '+cert+'\n'))
        for text in ['', 'Signer #1 certificate SHA-256 digest: invalid\n',
                     'Signer #1 certificate SHA-256 digest: '+cert+'\nSigner #2 certificate SHA-256 digest: '+cert+'\n']:
            with self.assertRaises(ValueError):
                android.certificate(text)

    def test_actual_build_tools37_signer_and_multiple_schemes(self):
        raw = (inventory.ROOT/'scripts/ci/fixtures/apksigner-build-tools37-debug.txt').read_text()
        digest = android.certificate(raw)
        self.assertEqual('c66de7c61ba7bf976369b16d0d920635e2d241ef9299ed0958838500049559ce', digest)
        self.assertEqual(digest, android.certificate(raw + 'V3 Signer: certificate SHA-256 digest: '+digest+'\n'))
        for bad in [raw.replace('Number of signers: 1', 'Number of signers: 2'),
                    raw.replace('Number of signers: 1\n', ''),
                    raw + 'V3 Signer: certificate SHA-256 digest: '+'d'*64+'\n',
                    raw + 'V2 Signer: certificate SHA-256 digest: '+digest+'\n',
                    raw.replace('V2 Signer: certificate SHA-256', 'V2 Signer #2: certificate SHA-256')]:
            with self.subTest(output=bad), self.assertRaises(ValueError):
                android.certificate(bad)

    def test_old_cli_refusal_is_not_any_failed_execution(self):
        expected = {'lane':'old'}
        self.assertEqual('old', android.capability_lane(expected, 2, 'flag provided but not defined: -capabilities'))
        for code, text in [(0,'flag provided but not defined: -capabilities'),(1,'Permission denied'),(1,'Killed'),(1,'{}')]:
            with self.assertRaises(ValueError):
                android.capability_lane(expected, code, text)

    def test_saved_actual_native_report_matches_production_decoder_contract(self):
        fixture=inventory.ROOT/'scripts/ci/fixtures/capabilities-v1.19.35-mihomet.2.json'
        origin=json.loads((fixture.parent/'origins.json').read_text())
        raw=fixture.read_bytes()
        self.assertEqual(origin['rawSha256'],hashlib.sha256(raw).hexdigest())
        production=inventory.ROOT/'app/src/main/kotlin/org/mihomet/app/core/capabilities/CoreCapabilities.kt'
        source=production.read_text()
        import re
        names=dict(re.findall(r'const val (\w+) = "([^"\n]+)"',source))
        supported=re.search(r'val supported = setOf\(([^)]+)\)',source)[1].replace(' ','').split(',')
        # The decoder can know optional features absent from the pinned native image.
        optional_features = {
            'mihomet.dns.xray-capture', 'mihomet.dns.xray-non-ip-query',
            'mihomet.routing.xray-bittorrent',
            'mihomet.local.xray-sniff', 'mihomet.local.split-ports', 'mihomet.local.original-dns',
            'mihomet.dns.xray-timeout-ms',
            'mihomet.dns.xray-skip-fallback',
            'mihomet.direct.xray-use-ip', 'mihomet.dns.xray-order', 'mihomet.dns.xray-scoped-hosts', 'mihomet.dns.xray-scopes', 'mihomet.routing.xray-ips', 'mihomet.routing.xray-scopes', 'mihomet.local.auth-associate', 'mihomet.ws.xray-heartbeat', 'mihomet.tcp.xray-keep-alive', 'mihomet.tls.xray-fragment',
            'mihomet.vless.xray-mux', 'mihomet.reality.spider-path',
        }
        self.assertTrue(android.CAPABILITIES.isdisjoint(optional_features))
        self.assertEqual(android.CAPABILITIES | optional_features, {names[name] for name in supported})
        self.assertIn('setOf("meta", "version", "schemaVersion", "implementation", "capabilities")',source)
        self.assertIn('root["meta"] == JsonPrimitive(true)',source)
        self.assertIn('root["schemaVersion"] == JsonPrimitive(1)',source)
        self.assertIn('root["implementation"] == JsonPrimitive("mihomet-core")',source)
        self.assertEqual('new',android.capability_lane({'lane':'new','version':origin['version']},0,raw.decode()))
        self.assertEqual(origin['version'],json.loads(raw)['version'])

    def test_new_image_requires_exact_stamp_schema_and_capabilities(self):
        expected = {'lane':'new','version':'v1.19.35-mihomet.2'}
        report = {'meta':True,'schemaVersion':1,'implementation':'mihomet-core','version':expected['version'],
                  'capabilities':[{'id':c,'revision':1} for c in sorted(android.CAPABILITIES)]}
        self.assertEqual('new', android.capability_lane(expected, 0, json.dumps(report)))
        mutations = []
        for key, value in [('version','1.10.0'),('schemaVersion',True),('schemaVersion',2),('implementation','other'),('meta',False)]:
            row = copy.deepcopy(report);row[key]=value;mutations.append(json.dumps(row))
        for entries in [[], [{'id':'unknown','revision':1}], report['capabilities'] + report['capabilities'], [{'id':c,'revision':'1'} for c in android.CAPABILITIES]]:
            row=copy.deepcopy(report);row['capabilities']=entries;mutations.append(json.dumps(row))
        mutations += ['x'*16385, json.dumps(report).replace('"meta": true','"meta": true,"meta": true')]
        for text in mutations:
            with self.subTest(text=text[:100]):
                with self.assertRaises((ValueError, TypeError)):
                    android.capability_lane(expected, 0, text)

    def test_native_digest_machine_and_duplicate_zip_controls(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get('MIHOMET_CI_SELFTEST_TMP')) as directory:
            path=Path(directory)/'fixture.apk';elf=b'\x7fELF\x02\x01'+b'\0'*12+(62).to_bytes(2,'little')+b'\0'*16
            expected={'bytes':len(elf),'sha256':hashlib.sha256(elf).hexdigest()}
            with zipfile.ZipFile(path,'w') as z:z.writestr('lib/x86_64/libmihomo.so',elf)
            android.check_native(path,expected)
            for patch in [{'bytes':1},{'sha256':'0'*64}]:
                with self.assertRaises(ValueError):android.check_native(path,{**expected,**patch})
            arm=elf[:18]+(183).to_bytes(2,'little')+elf[20:]
            with zipfile.ZipFile(path,'w') as z:z.writestr('lib/x86_64/libmihomo.so',arm)
            with self.assertRaisesRegex(ValueError,'machine'):
                android.check_native(path,{'bytes':len(arm),'sha256':hashlib.sha256(arm).hexdigest()})
            with zipfile.ZipFile(path,'w') as z:z.writestr('lib/x86_64/libmihomo.so',elf)
            with zipfile.ZipFile(path,'a') as z:z.writestr('lib/arm64-v8a/other.so',elf)
            with self.assertRaises(ValueError):android.check_native(path,expected)
            with warnings.catch_warnings():
                warnings.simplefilter('ignore',UserWarning)
                with zipfile.ZipFile(path,'w') as z:
                    z.writestr('lib/x86_64/libmihomo.so',elf)
                    z.writestr('lib/x86_64/libmihomo.so',elf)
            with self.assertRaisesRegex(ValueError,'Duplicate ZIP'):
                android.check_native(path,expected)


class DeviceIsolationTest(unittest.TestCase):
    def test_emulator_guard_rejects_root_shell_or_permissive_guest(self):
        values = {('emu','avd','name'):'ci-own\nOK\n', ('shell','getprop','ro.kernel.qemu'):'1',
                  ('shell','getprop','ro.build.version.sdk'):'35',('shell','getprop','ro.product.cpu.abi'):'x86_64',
                  ('shell','id','-u'):'2000',('shell','getenforce'):'Enforcing'}
        device=android.Device(types.SimpleNamespace(sdk=Path('/unused'),serial='emulator-5554',avd_name='ci-own',api=35),Path('/unused'))
        device.call=lambda *command,**kwargs:types.SimpleNamespace(stdout=values[command])
        device.identity()
        for key, bad in [(('shell','id','-u'),'0'),(('shell','getenforce'),'Permissive'),(('shell','getprop','ro.kernel.qemu'),'0')]:
            previous=values[key];values[key]=bad
            with self.assertRaises(ValueError):device.identity()
            values[key]=previous

    def test_reset_stops_every_fixture_before_clearing_and_resets_consent(self):
        device = android.Device(types.SimpleNamespace(sdk=Path('/unused'),serial='emulator-5554'),Path('/unused'))
        calls=[]
        device.uids={'10077','10079'}
        def call(*command,**kwargs):
            calls.append(command)
            return types.SimpleNamespace(stdout='UID PID PPID NAME\n' if command[:2]==('shell','ps') else 'Success\n')
        device.call=call
        device.clean([android.APP,'org.mihomet.helper'],'synthetic')
        self.assertEqual([('shell','am','force-stop',android.APP),('shell','am','force-stop','org.mihomet.helper')],calls[:2])
        self.assertEqual(('shell','cmd','appops','reset',android.APP),calls[-1])
        self.assertEqual(2,len([row for row in calls if row[:3]==('shell','pm','clear')]))

    def test_remaining_uid_process_is_not_hidden_by_reset(self):
        device = android.Device(types.SimpleNamespace(sdk=Path('/unused'),serial='emulator-5554'),Path('/unused'))
        calls=[];device.uids={'10077'}
        def call(*command,**kwargs):
            calls.append(command)
            return types.SimpleNamespace(stdout='UID PID PPID NAME\n10077 41 1 libmihomo.so\n')
        device.call=call
        with patch('android.time.monotonic',side_effect=[0,6]):
            with self.assertRaisesRegex(ValueError,'survived'):
                device.clean([android.APP],'synthetic')
        self.assertFalse(any(row[:3]==('shell','pm','clear') for row in calls))

    def test_unrecognized_process_uid_cannot_hide_a_leftover(self):
        device=android.Device(types.SimpleNamespace(sdk=Path('/unused'),serial='emulator-5554'),Path('/unused'))
        device.uids={'10077'}
        device.call=lambda *command,**kwargs:types.SimpleNamespace(stdout='UID PID PPID NAME\nu0_a77 41 1 app\n')
        with self.assertRaisesRegex(ValueError,'Unrecognized process'):
            device.clean([android.APP],'synthetic')

    def test_force_stop_waits_for_an_exiting_owned_process_before_clear(self):
        device=android.Device(types.SimpleNamespace(sdk=Path('/unused'),serial='emulator-5554'),Path('/unused'))
        device.uids={'10077'};samples=[]
        def call(*command,**kwargs):
            if command[:2]==('shell','ps'):
                samples.append(command)
                return types.SimpleNamespace(stdout='UID PID PPID NAME\n'+('10077 41 1 app\n' if len(samples)==1 else ''))
            return types.SimpleNamespace(stdout='Success\n')
        device.call=call
        with patch('android.time.sleep') as sleep:
            device.clean([android.APP],'synthetic')
            sleep.assert_called_once_with(.25)
        self.assertEqual(2,len(samples))

    def test_timeout_retains_output_and_never_executes_a_real_command(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get('MIHOMET_CI_SELFTEST_TMP')) as directory:
            device=android.Device(types.SimpleNamespace(sdk=Path('/unused'),serial='emulator-5554'),Path(directory))
            with patch('android.subprocess.run',side_effect=subprocess.TimeoutExpired('synthetic',1,output=b'original failure\n')):
                with self.assertRaises(subprocess.TimeoutExpired):device.run(['synthetic'],'failure',timeout=1)
            self.assertEqual('original failure\n',(Path(directory)/'failure.log').read_text())
            self.assertTrue(device.commands[0]['timeout'])


class RunProtocolTest(unittest.TestCase):
    def test_exact_main_captures_assertion_timeout_and_diagnostic_failure_before_reset(self):
        for failure in ['assertion', 'timeout', 'capture-exit', None]:
            with self.subTest(failure=failure), tempfile.TemporaryDirectory(dir=os.environ.get('MIHOMET_CI_SELFTEST_TMP')) as directory:
                root=Path(directory);apk=root/'app.apk';apk.write_bytes(b'synthetic apk')
                test=root/'test.apk';test.write_bytes(b'synthetic test apk');output=root/'result'
                target=AndroidReaderTest.target;timeline=[]
                class FakeDevice:
                    commands=[]
                    def __init__(self,*args):pass
                    def run(self,command,label,**kwargs):
                        if command[0].name=='apksigner':text='Signer #1 certificate SHA-256 digest: '+'a1'*32+'\n'
                        else:text="package: name='"+(android.TEST_APP if command[-1]==test else android.APP)+"'\napplication-debuggable\n"
                        return types.SimpleNamespace(stdout=text,returncode=0)
                    def identity(self):pass
                    def installed(self,package,path,label):return '/data/app/'+package+'/base.apk'
                    def clean(self,packages,label):timeline.append('clean:'+label)
                    def call(self,*command,label,**kwargs):
                        timeline.append(label)
                        if label=='installed-uids':text='package:'+android.APP+' uid:10077\npackage:'+android.TEST_APP+' uid:10078\n'
                        elif label.endswith('-instrumentation'):
                            if failure=='timeout':raise subprocess.TimeoutExpired('synthetic',480,output=b'original timeout')
                            text=AndroidReaderTest().output()
                            if failure=='assertion':text=text.replace('STATUS_CODE: 0','STATUS_CODE: -2')
                        else:text=''
                        return types.SimpleNamespace(stdout=text,returncode=1 if failure=='capture-exit' and label.endswith('-logcat') else 0)
                selected={'lane':'platform','api':35,'coreLane':None,'selected':[target],'notExecuted':[],'inventoryTotal':1}
                argv=['android.py','--lane','platform','--api','35','--serial','emulator-5554','--avd-name','ci-own','--sdk','/unused','--apk',str(apk),'--test-apk',str(test),'--output',str(output)]
                with patch('android.Device',FakeDevice), patch('android.check_native'), patch('android.plan',return_value=selected), patch('sys.argv',argv), contextlib.redirect_stdout(io.StringIO()):
                    if failure:
                        with self.assertRaises(SystemExit) as error:android.main()
                        self.assertEqual(1,error.exception.code)
                    else:android.main()
                receipt=json.loads((output/'receipt.json').read_text())
                self.assertEqual(not bool(failure),receipt['passed'])
                self.assertEqual('clean:final',timeline[-1])
                for suffix in ['-files','-logcat','-services']:
                    self.assertTrue(any(label.endswith(suffix) for label in timeline))
                if failure in ['assertion','timeout']:
                    self.assertTrue(receipt['error'].startswith('ValueError:' if failure=='assertion' else 'TimeoutExpired:'))
                    self.assertEqual([target],receipt['notPassedSelected'])
                    self.assertEqual([],receipt['unexecutedSelected'])
                if failure=='capture-exit':self.assertTrue(receipt['captureErrors'])


if __name__ == '__main__':
    unittest.main()
