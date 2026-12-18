"""Small synthetic APK/API controls; no build, SDK process, key or network is used."""

from contextlib import redirect_stderr, redirect_stdout
from copy import deepcopy
import hashlib
import io
import json
from pathlib import Path
import struct
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch
from urllib.error import HTTPError, URLError
import warnings
import zipfile

import verify_release as gate

COMMIT, TAG_SHA, CERT = "a" * 40, "b" * 40, "c" * 64
VERSION = {"versionName": "1.4.0", "versionCode": 27}
BASELINE = {"versionName": "1.3.10", "versionCode": 26}


class ReleaseGateTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        (self.root / "app").mkdir()
        (self.root / "gradle").mkdir()
        (self.root / "app/build.gradle.kts").write_text('versionName = "1.4.0"\nversionCode = 27\n')
        self.cores = {abi: (abi + "-core").encode() for abi in gate.ABIS}
        pins = "version=core-test\n" + "".join(
            f"checksum.{abi}={hashlib.sha256(data).hexdigest()}\nsize.{abi}={len(data)}\n"
            for abi, data in self.cores.items())
        (self.root / "gradle/mihomo-core.properties").write_text(pins)
        self.apk_dir = self.root / "apks"
        self.apk_dir.mkdir()
        self.apks = [self.make_apk(abi) for abi in gate.ABIS]
        self.tools = self.root / "tools"
        self.tools.mkdir()
        for tool in ("aapt2", "apksigner"):
            (self.tools / tool).touch()
        self.ref = {"ref": "refs/tags/v1.4.0", "object": {"type": "tag", "sha": TAG_SHA}}
        self.tag = {"sha": TAG_SHA, "tag": "v1.4.0", "object": {"type": "commit", "sha": COMMIT},
                    "verification": {"verified": True, "reason": "valid", "signature": "signed"}}
        self.release = {"draft": False, "prerelease": False, "tag_name": "v1.3.10", "assets": [{
            "name": "version-info.json", "state": "uploaded",
            "browser_download_url": "https://github.com/mihomet/mihomet/releases/download/v1.3.10/version-info.json"}]}
        self.github = SimpleNamespace(repository="mihomet/mihomet", get=Mock(side_effect=self.api),
                                      download=Mock(return_value=BASELINE))

    def api(self, endpoint):
        return {"/git/ref/tags/v1.4.0": self.ref, "/git/tags/" + TAG_SHA: self.tag,
                "/releases/latest": self.release}[endpoint]

    def make_apk(self, abi, core=None, extra=()):
        apk = self.apk_dir / f"app-{abi}-release.apk"
        with zipfile.ZipFile(apk, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            archive.writestr("AndroidManifest.xml", b"synthetic manifest; aapt output is a separate seam")
            archive.writestr(f"lib/{abi}/libmihomo.so", self.cores[abi] if core is None else core)
            for name, data in extra:
                archive.writestr(name, data)
        return apk

    def tool(self, argv):
        if str(argv[0]) == "git":
            return COMMIT + "\n" if "rev-parse" in argv else ""
        if Path(argv[0]).name == "apksigner":
            return f"Signer #1 certificate SHA-256 digest: {CERT}\n"
        with zipfile.ZipFile(argv[-1]) as archive:
            abi = next(name.split("/")[1] for name in archive.namelist() if name.endswith("/libmihomo.so"))
        return ("package: name='org.mihomet.app' versionCode='27' versionName='1.4.0'\n"
                f"native-code: '{abi}'\n")

    def verify(self, apks=None, cert=CERT):
        with patch.object(gate, "command", side_effect=self.tool):
            return gate.verify_apks(self.apks if apks is None else apks, self.root, VERSION, self.tools, cert)

    def test_real_tag_formats_match_literal_source_and_reject_mismatch(self):
        for name in ("1.4.0", "1.3.10-beta5", "1.3.9-rc3", "1.4.0-beta.1", "1.4.0-alpha-test.2"):
            with self.subTest(name=name):
                (self.root / "app/build.gradle.kts").write_text(f'versionCode = 27 // comment\nversionName = "{name}"\n')
                self.assertEqual(name, gate.source_version(self.root, "v" + name)["versionName"])
                with self.assertRaises(gate.ReleaseError):
                    gate.source_version(self.root, "v2.0.0")
        for tag in ("1.4.0", "v1.4", "v1.4.0/other", "v1.4.0-", "v01.4.0"):
            with self.subTest(tag=tag), self.assertRaises(gate.ReleaseError):
                gate.tag_version(tag)

    def test_source_does_not_guess_expressions_or_ambiguous_assignments(self):
        for body in ('versionCode = 27\nversionName = releaseVersion\n',
                     'versionCode = 27\nversionCode = 28\nversionName = "1.4.0"\n'):
            (self.root / "app/build.gradle.kts").write_text(body)
            with self.assertRaises(gate.ReleaseError):
                gate.source_version(self.root, "v1.4.0")

    def test_verified_tag_binds_ref_object_name_event_head_and_clean_source(self):
        with patch.object(gate, "command", side_effect=self.tool):
            self.assertEqual(TAG_SHA, gate.verify_tag(self.root, "v1.4.0", COMMIT, self.github))
            for obj, key, bad in ((self.ref, "ref", "refs/tags/v9.0.0"),
                                  (self.ref["object"], "type", "commit"),
                                  (self.tag, "tag", "v9.0.0"), (self.tag, "sha", "d" * 40),
                                  (self.tag["object"], "sha", "d" * 40),
                                  (self.tag["object"], "type", "tag"),
                                  (self.tag["verification"], "verified", False),
                                  (self.tag["verification"], "verified", "true"),
                                  (self.tag["verification"], "reason", "unknown_key"),
                                  (self.tag["verification"], "signature", None)):
                with self.subTest(key=key, bad=bad):
                    old = obj[key]
                    obj[key] = bad
                    with self.assertRaises(gate.ReleaseError):
                        gate.verify_tag(self.root, "v1.4.0", COMMIT, self.github)
                    obj[key] = old
            with self.assertRaisesRegex(gate.ReleaseError, "HEAD differs"):
                gate.verify_tag(self.root, "v1.4.0", "d" * 40, self.github)
        with patch.object(gate, "command", side_effect=[COMMIT, " M app/build.gradle.kts"]):
            with self.assertRaisesRegex(gate.ReleaseError, "source changes"):
                gate.verify_tag(self.root, "v1.4.0", COMMIT, self.github)

    def test_latest_stable_asset_and_its_tag_must_agree(self):
        self.assertEqual(BASELINE, gate.latest_stable(self.github))
        original = deepcopy(self.release)
        for key, bad in (("prerelease", True), ("draft", True), ("assets", []),
                         ("tag_name", "v1.3.10-beta5")):
            with self.subTest(key=key):
                self.release[key] = bad
                with self.assertRaises(gate.ReleaseError):
                    gate.latest_stable(self.github)
                self.release = deepcopy(original)
        self.release["assets"][0]["browser_download_url"] = "https://example.org/version-info.json"
        with self.assertRaises(gate.ReleaseError):
            gate.latest_stable(self.github)
        self.release = original
        self.github.download.return_value = {**BASELINE, "versionName": "1.3.9"}
        with self.assertRaises(gate.ReleaseError):
            gate.latest_stable(self.github)

    def test_stable_version_code_is_strict_and_typed(self):
        gate.check_monotonic(VERSION, BASELINE)
        for code in (26, 25):
            with self.subTest(code=code), self.assertRaises(gate.ReleaseError):
                gate.check_monotonic({**VERSION, "versionCode": code}, BASELINE)
        for code in (True, "26", 26.0, None, 0, 2100000001):
            with self.subTest(code=code), self.assertRaises(gate.ReleaseError):
                gate.version_info({**BASELINE, "versionCode": code})
        with self.assertRaises(gate.ReleaseError):
            gate.load_json(b'{"versionCode":26,"versionCode":1}')
        with self.assertRaises(gate.ReleaseError):
            gate.load_json(b" " * (gate.JSON_LIMIT + 1))

    def test_api_and_baseline_download_errors_never_pass_preflight(self):
        for error in (URLError("unavailable"), HTTPError("https://api.github.com", 404, "missing", {}, None)):
            for location in ("tag", "latest", "asset"):
                with self.subTest(error=type(error).__name__, location=location):
                    def request(endpoint):
                        if location == "tag" or (location == "latest" and endpoint == "/releases/latest"):
                            raise error
                        return self.api(endpoint)
                    self.github.get.side_effect = request
                    self.github.download.side_effect = error if location == "asset" else None
                    with patch.object(gate, "GitHub", return_value=self.github), patch.object(gate, "command", side_effect=self.tool):
                        with self.assertRaises((URLError, HTTPError)):
                            gate.preflight(self.root, "v1.4.0", COMMIT, "mihomet/mihomet")
        with patch.object(gate, "urlopen", side_effect=URLError("offline")):
            with self.assertRaises(URLError):
                gate.GitHub("mihomet/mihomet").get("/releases/latest")

    def test_http_client_bounds_json_and_authenticates_only_api_requests(self):
        response = Mock()
        response.__enter__ = Mock(return_value=response)
        response.__exit__ = Mock(return_value=False)
        response.read.return_value = json.dumps(BASELINE).encode()
        with patch.dict(gate.os.environ, {"GH_TOKEN": "synthetic-test-token"}, clear=True), \
                patch.object(gate, "urlopen", return_value=response) as opened:
            client = gate.GitHub("mihomet/mihomet")
            self.assertEqual(BASELINE, client.get("/releases/latest"))
            self.assertEqual("Bearer synthetic-test-token", opened.call_args.args[0].get_header("Authorization"))
            client.download(self.release["assets"][0]["browser_download_url"])
            self.assertIsNone(opened.call_args.args[0].get_header("Authorization"))
            response.read.assert_called_with(gate.JSON_LIMIT + 1)
            response.read.return_value = b"not json"
            with self.assertRaises(ValueError):
                client.get("/releases/latest")

    def test_build_tools_discovery_uses_stable_numeric_order_and_requires_signer(self):
        sdk = self.root / "sdk"
        for version in ("9.0.0", "36.0.0", "37.0.0-rc1"):
            tools = sdk / "build-tools" / version
            tools.mkdir(parents=True)
            for tool in ("aapt2", "apksigner"):
                (tools / tool).touch()
        with patch.dict(gate.os.environ, {"ANDROID_HOME": str(sdk)}, clear=True):
            latest = sdk / "build-tools/36.0.0"
            self.assertEqual(latest, gate.build_tools(None, signed=True))
            (latest / "apksigner").unlink()
            with self.assertRaises(gate.ReleaseError):
                gate.build_tools(None, signed=True)
            self.assertEqual(latest, gate.build_tools(None, signed=False))
        with patch.dict(gate.os.environ, {}, clear=True):
            with self.assertRaises(gate.ReleaseError):
                gate.build_tools(None, signed=True)

    def test_release_cli_rechecks_live_provenance_and_fails_without_baseline(self):
        output_dir = self.root / "cli-release"
        argv = ["release", "--source-dir", str(self.root), "--repository", "mihomet/mihomet",
                "--tag", "v1.4.0", "--commit", COMMIT, "--apk-dir", str(self.apk_dir),
                "--build-tools", str(self.tools), "--expected-cert-sha256", CERT,
                "--output-dir", str(output_dir)]
        with patch.object(gate, "GitHub", return_value=self.github), \
                patch.object(gate, "command", side_effect=self.tool), redirect_stdout(io.StringIO()) as output:
            self.assertEqual(0, gate.main(argv))
            proof = json.loads(output.getvalue())
            self.assertEqual(COMMIT, proof["commit"])
            self.assertEqual(BASELINE, proof["baseline"])
            self.assertEqual(CERT, proof["certificateSha256"])
            self.assertEqual(set(gate.ABIS), set(proof["apks"]))
        self.github.download.side_effect = URLError("baseline unavailable")
        with patch.object(gate, "GitHub", return_value=self.github), \
                patch.object(gate, "command", side_effect=self.tool), redirect_stderr(io.StringIO()) as errors:
            self.assertEqual(1, gate.main(argv))
            self.assertIn("baseline unavailable", errors.getvalue())

    def test_three_abis_and_exact_embedded_core_bytes_pass(self):
        found = self.verify()
        self.assertEqual(set(gate.ABIS), set(found))
        self.assertEqual(len(self.cores["arm64-v8a"]), found["arm64-v8a"]["core"]["size"])

    def test_missing_duplicate_extra_or_symlink_apks_fail(self):
        with self.assertRaises(gate.ReleaseError):
            self.verify(self.apks[:2])
        with self.assertRaises(gate.ReleaseError):
            self.verify([self.apks[0], self.apks[0], self.apks[2]])
        extra = self.apk_dir / "extra.apk"
        extra.write_bytes(b"extra")
        with self.assertRaises(gate.ReleaseError):
            gate.apk_set(self.apk_dir)
        extra.unlink()
        self.apks[0].unlink()
        self.apks[0].symlink_to(self.apks[1])
        with self.assertRaises(gate.ReleaseError):
            gate.apk_set(self.apk_dir)

    def test_size_hash_and_abi_substitutions_fail(self):
        for core, extra, message in ((b"too long" * 20, (), "size mismatch"),
                                     (b"X" * len(self.cores[gate.ABIS[0]]), (), "SHA-256 mismatch"),
                                     (None, (("lib/x86/other.so", b"x"),), "one supported ABI"),
                                     (None, (("assets/libmihomo.so", b"x"),), "one embedded")):
            with self.subTest(message=message):
                self.make_apk(gate.ABIS[0], core=core, extra=extra)
                with self.assertRaisesRegex(gate.ReleaseError, message):
                    self.verify()

    def test_duplicate_zip_entry_and_missing_pin_fail(self):
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            self.make_apk(gate.ABIS[0], extra=((f"lib/{gate.ABIS[0]}/libmihomo.so", b"x"),))
        with self.assertRaisesRegex(gate.ReleaseError, "Duplicate ZIP"):
            self.verify()
        pins = self.root / "gradle/mihomo-core.properties"
        pins.write_text(pins.read_text().replace("size.x86_64=", "missing.x86_64="))
        with self.assertRaisesRegex(gate.ReleaseError, "pinned size"):
            gate.core_pins(self.root)

    def test_wrong_manifest_package_version_code_and_abi_fail(self):
        good = self.tool([self.tools / "aapt2", "dump", "badging", self.apks[0]])
        for old, new in (("org.mihomet.app", "org.other.app"), ("27", "28"), ("1.4.0", "1.3.10"),
                         ("arm64-v8a", "x86_64")):
            with self.subTest(field=old), self.assertRaises(gate.ReleaseError):
                gate.check_manifest(good.replace(old, new), VERSION, "arm64-v8a")
        with self.assertRaises(gate.ReleaseError):
            gate.check_manifest(good + "application-debuggable\n", VERSION, "arm64-v8a")

    def test_signature_verification_and_pinned_certificate_are_required(self):
        for output in ("", f"Signer #1 certificate SHA-256 digest: {'d' * 64}\n",
                       f"Signer #1 certificate SHA-256 digest: {CERT}\nSigner #2 certificate SHA-256 digest: {CERT}\n"):
            with self.subTest(output=output), patch.object(gate, "command", return_value=output):
                with self.assertRaises(gate.ReleaseError):
                    gate.check_signature(self.apks[0], self.tools, CERT)
        with patch.object(gate.subprocess, "run", return_value=subprocess.CompletedProcess([], 1, "", "DOES NOT VERIFY")):
            with self.assertRaisesRegex(gate.ReleaseError, "DOES NOT VERIFY"):
                gate.check_signature(self.apks[0], self.tools, CERT)
        self.assertEqual(CERT, gate.certificate_digest(":".join(["CC"] * 32)))

    def test_build_tools37_scheme_signers_require_one_matching_certificate(self):
        output = f"Number of signers: 1\nV2 Signer: certificate SHA-256 digest: {CERT}\nV3 Signer: certificate SHA-256 digest: {CERT}\n"
        with patch.object(gate, "command", return_value=output):
            gate.check_signature(self.apks[0], self.tools, CERT)
        for bad in [output.replace('Number of signers: 1', 'Number of signers: 2'),
                    output.replace('Number of signers: 1\n', ''),
                    output.replace(f'V3 Signer: certificate SHA-256 digest: {CERT}', 'V3 Signer: certificate SHA-256 digest: '+'d'*64),
                    output + f'V2 Signer: certificate SHA-256 digest: {CERT}\n']:
            with self.subTest(output=bad), patch.object(gate, "command", return_value=bad):
                with self.assertRaises(gate.ReleaseError):
                    gate.check_signature(self.apks[0], self.tools, CERT)

    def test_local_unsigned_rejects_jar_and_apk_signing_blocks(self):
        self.verify(cert=None)
        self.make_apk(gate.ABIS[0], extra=(("META-INF/RELEASE.RSA", b"signature"),))
        with self.assertRaisesRegex(gate.ReleaseError, "JAR-signed"):
            self.verify(cert=None)
        apk = self.make_apk(gate.ABIS[0])
        raw = apk.read_bytes()
        with zipfile.ZipFile(apk) as archive:
            central = archive.start_dir
        raw = bytearray(raw[:central] + b"APK Sig Block 42" + raw[central:])
        struct.pack_into("<I", raw, raw.rfind(b"PK\x05\x06") + 16, central + 16)
        apk.write_bytes(raw)
        with self.assertRaisesRegex(gate.ReleaseError, "APK signing block"):
            self.verify(cert=None)

    def test_staging_publishes_only_verified_copies_and_derived_version_info(self):
        args = SimpleNamespace(build_tools=self.tools, expected_cert_sha256=CERT,
                               apk_dir=self.apk_dir, source_dir=self.root)
        for name in ("1.4.0", "1.3.10-beta5", "1.3.9-rc3"):
            with self.subTest(name=name):
                args.output_dir, args.tag = self.root / name, "v" + name
                version = {**VERSION, "versionName": name}
                def tool(argv):
                    return self.tool(argv).replace("versionName='1.4.0'", f"versionName='{name}'")
                with patch.object(gate, "command", side_effect=tool):
                    result = gate.stage_release(args, {"tag": args.tag, **version})
                self.assertEqual(version, json.loads((args.output_dir / "version-info.json").read_bytes()))
                self.assertEqual({f"Mihomet-{args.tag}-{abi}.apk" for abi in gate.ABIS} | {"version-info.json"},
                                 {p.name for p in args.output_dir.iterdir()})
                self.assertEqual(set(gate.ABIS), set(result["apks"]))
                for apk, abi in zip(self.apks, gate.ABIS):
                    self.assertEqual(apk.read_bytes(), (args.output_dir / f"Mihomet-{args.tag}-{abi}.apk").read_bytes())
        args.output_dir = self.root / "rejected"
        self.make_apk(gate.ABIS[0], core=b"corrupt")
        with patch.object(gate, "command", side_effect=self.tool):
            with self.assertRaises(gate.ReleaseError):
                gate.stage_release(args, VERSION)
        self.assertFalse(args.output_dir.exists())

    def test_local_unsigned_cli_is_explicit_offline_and_never_allowed_in_ci(self):
        baseline = self.root / "version-info.json"
        baseline.write_text(json.dumps(BASELINE))
        argv = ["local-unsigned", "--source-dir", str(self.root), "--tag", "v1.4.0",
                "--apk-dir", str(self.apk_dir), "--build-tools", str(self.tools),
                "--baseline-version-info", str(baseline)]
        with patch.dict(gate.os.environ, {}, clear=True), patch.object(gate, "command", side_effect=self.tool), \
                patch.object(gate, "urlopen", side_effect=AssertionError("network forbidden")), redirect_stdout(io.StringIO()) as output:
            self.assertEqual(0, gate.main(argv))
            self.assertFalse(json.loads(output.getvalue())["publishable"])
        for environment in ({"CI": "true"}, {"GITHUB_ACTIONS": "true"}, {"CI": "false"}):
            with self.subTest(environment=environment), patch.dict(gate.os.environ, environment, clear=True), \
                    redirect_stderr(io.StringIO()) as errors:
                self.assertEqual(1, gate.main(argv))
                self.assertIn("forbidden in CI", errors.getvalue())


if __name__ == "__main__":
    unittest.main()
