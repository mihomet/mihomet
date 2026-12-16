#!/usr/bin/env python3
"""Fail-closed release gate using only Python's standard library and Android build-tools.

preflight checks the live GitHub tag, checkout, source version and stable baseline.
release repeats preflight, verifies all three signed APKs, and stages release assets.
local-unsigned checks an offline unsigned set with an explicit stable baseline file;
it is forbidden in CI and never produces release assets.
"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from urllib.parse import quote
from urllib.request import Request, urlopen
import zipfile

ABIS = ("arm64-v8a", "armeabi-v7a", "x86_64")
ROOT = Path(__file__).resolve().parents[1]
VERSION = r"(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)(?:-[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?"
SHA256 = r"[0-9a-f]{64}"
JSON_LIMIT = 1024 * 1024


class ReleaseError(ValueError):
    pass


def require(condition, message):
    if not condition:
        raise ReleaseError(message)


def tag_version(tag):
    require(re.fullmatch("v(" + VERSION + ")", tag), f"Unsupported release tag: {tag!r}")
    return tag[1:]


def version_info(value):
    require(isinstance(value, dict), "version-info.json must be an object")
    require(isinstance(value.get("versionName"), str)
            and re.fullmatch(VERSION, value["versionName"]), "Invalid versionName")
    require(type(value.get("versionCode")) is int and 0 < value["versionCode"] <= 2100000000,
            "versionCode must be a positive Android integer")
    return {key: value[key] for key in ("versionName", "versionCode")}


def source_version(root, tag):
    text = (root / "app/build.gradle.kts").read_text()
    text = re.sub(r"/\*.*?\*/|//[^\n]*", "", text, flags=re.DOTALL)
    result = {}
    for key, pattern in (("versionName", '"(' + VERSION + ')"'), ("versionCode", r"([0-9]+)")):
        values = re.findall(r"(?m)^\s*" + key + r"\s*=\s*([^\n]+)", text)
        require(len(values) == 1, f"Expected exactly one literal {key} in app/build.gradle.kts")
        match = re.fullmatch(pattern, values[0].strip())
        require(match, f"Expected literal {key} in app/build.gradle.kts")
        result[key] = int(match[1]) if key == "versionCode" else match[1]
    require(result["versionName"] == tag_version(tag), "Tag does not match source versionName")
    return version_info(result)


def core_pins(root):
    values = {}
    for line in (root / "gradle/mihomo-core.properties").read_text().splitlines():
        line = line.strip()
        if not line or line.startswith(("#", "!")):
            continue
        key, separator, value = line.partition("=")
        require(separator and key.strip() not in values, "Invalid or duplicate core property")
        values[key.strip()] = value.strip()
    require(values.get("version"), "Missing pinned core version")
    pins = {}
    for abi in ABIS:
        digest, size = values.get(f"checksum.{abi}", ""), values.get(f"size.{abi}", "")
        require(re.fullmatch(SHA256, digest), f"Invalid pinned SHA-256 for {abi}")
        require(size.isascii() and size.isdecimal() and int(size) > 0, f"Invalid pinned size for {abi}")
        pins[abi] = {"sha256": digest, "size": int(size)}
    return pins


def command(argv):
    result = subprocess.run([str(part) for part in argv], capture_output=True, text=True,
                            timeout=60, env={**os.environ, "LC_ALL": "C"})
    require(result.returncode == 0,
            f"{Path(argv[0]).name} failed ({result.returncode}): {result.stderr.strip()[:2000]}")
    return result.stdout


def json_object(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, f"Duplicate JSON key: {key}")
        result[key] = value
    return result


def load_json(data):
    require(len(data) <= JSON_LIMIT, "JSON response exceeds 1 MiB")
    return json.loads(data, object_pairs_hook=json_object)


class GitHub:
    def __init__(self, repository):
        require(re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository), "Invalid repository")
        self.repository = repository
        self.api = f"https://api.github.com/repos/{repository}"

    def get(self, endpoint):
        headers = {"Accept": "application/vnd.github+json", "X-GitHub-Api-Version": "2022-11-28"}
        token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN")
        if token:
            headers["Authorization"] = f"Bearer {token}"
        return self.download(self.api + endpoint, headers)

    @staticmethod
    def download(url, headers=None):
        # Public asset downloads receive no authentication, including on redirects.
        with urlopen(Request(url, headers=headers or {}), timeout=30) as response:
            return load_json(response.read(JSON_LIMIT + 1))


def verify_tag(root, tag, commit, github):
    require(re.fullmatch(r"[0-9a-f]{40}", commit), "Expected full checkout commit SHA")
    head = command(["git", "-C", root, "rev-parse", "HEAD"]).strip()
    require(head == commit, "Checkout HEAD differs from the workflow commit")
    require(not command(["git", "-C", root, "status", "--porcelain", "--untracked-files=all"]).strip(),
            "Release checkout has source changes or untracked files")
    ref = github.get("/git/ref/tags/" + quote(tag, safe=""))
    require(ref.get("ref") == f"refs/tags/{tag}", "GitHub returned a different tag ref")
    obj = ref["object"]
    require(obj["type"] == "tag", "Release requires a signed annotated tag")
    require(re.fullmatch(r"[0-9a-f]{40}", obj["sha"]), "Invalid tag object SHA")
    signed = github.get("/git/tags/" + obj["sha"])
    require(signed.get("sha") == obj["sha"] and signed.get("tag") == tag, "Tag object identity mismatch")
    verification = signed.get("verification", {})
    require(verification.get("verified") is True and verification.get("reason") == "valid"
            and isinstance(verification.get("signature"), str) and verification["signature"].strip(),
            "Tag signature is not verified by GitHub")
    require(signed["object"].get("type") == "commit" and signed["object"].get("sha") == head,
            "Verified tag does not point directly to the checkout commit")
    return obj["sha"]


def latest_stable(github):
    release = github.get("/releases/latest")
    require(release.get("draft") is False and release.get("prerelease") is False,
            "Baseline must be the current published stable release")
    name = tag_version(release["tag_name"])
    require("-" not in name, "Stable baseline has a prerelease tag")
    assets = [asset for asset in release["assets"] if asset.get("name") == "version-info.json"]
    require(len(assets) == 1, "Current stable release needs exactly one version-info.json asset")
    asset = assets[0]
    url = f"https://github.com/{github.repository}/releases/download/{quote(release['tag_name'], safe='')}/version-info.json"
    require(asset.get("state") == "uploaded" and asset.get("browser_download_url") == url,
            "Stable version-info.json asset is not ready or has a different URL")
    info = version_info(github.download(url))
    require(info["versionName"] == name, "Stable version-info.json does not match its release tag")
    return info


def check_monotonic(candidate, baseline):
    require(candidate["versionCode"] > baseline["versionCode"],
            f"versionCode must exceed current stable {baseline['versionCode']}; got {candidate['versionCode']}")


def preflight(root, tag, commit, repository):
    version = source_version(root, tag)
    github = GitHub(repository)
    tag_sha = verify_tag(root, tag, commit, github)
    baseline = latest_stable(github)  # Unavailable API/assets are errors, including HTTP 404.
    check_monotonic(version, baseline)
    return {"tag": tag, "tagObject": tag_sha, "commit": commit, **version, "baseline": baseline}


def build_tools(explicit, signed):
    if explicit:
        tools = explicit
    else:
        sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
        require(sdk, "Set ANDROID_HOME or pass --build-tools")
        candidates = [p for p in (Path(sdk) / "build-tools").iterdir()
                      if p.is_dir() and re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", p.name)]
        require(candidates, "No stable Android build-tools installed")
        tools = max(candidates, key=lambda p: tuple(map(int, p.name.split("."))))
    for tool in (("aapt2", "apksigner") if signed else ("aapt2",)):
        require((tools / tool).is_file(), f"Missing build tool: {tools / tool}")
    return tools


def certificate_digest(value):
    digest = value.replace(":", "").lower()
    require(re.fullmatch(SHA256, digest), "Expected signing certificate SHA-256 (64 hex digits)")
    return digest


def check_manifest(badging, version, abi):
    packages = re.findall(r"(?m)^package: (.+)$", badging)
    require(len(packages) == 1, "APK must have exactly one package declaration")
    fields = dict(re.findall(r"(\w+)='([^']*)'", packages[0]))
    require(fields.get("name") == "org.mihomet.app", "APK package is not org.mihomet.app")
    require(fields.get("versionName") == version["versionName"], "APK versionName differs from source/tag")
    require(fields.get("versionCode") == str(version["versionCode"]), "APK versionCode differs from source")
    native = re.findall(r"(?m)^native-code: (.+)$", badging)
    require(len(native) == 1 and re.findall(r"'([^']*)'", native[0]) == [abi], "APK native ABI mismatch")
    require(not re.search(r"(?m)^application-(?:debuggable|testOnly)\b", badging), "APK is a debug/test build")


def signer_certificate(output):
    """Build-tools 37 prints the same signer separately for each APK scheme."""
    legacy = re.findall(r"(?m)^Signer #(\d+) certificate SHA-256 digest: ([0-9a-fA-F]{64})[ \t]*$", output)
    schemes = re.findall(r"(?m)^(V[1-4](?:\.\d+)? Signer)(?: #(\d+))?: certificate SHA-256 digest: ([0-9a-fA-F]{64})[ \t]*$", output)
    counts = re.findall(r"(?m)^Number of signers: (\d+)[ \t]*$", output)
    if legacy:
        require(not schemes and len(legacy) == 1 and legacy[0][0] == "1"
                and counts in ([], ["1"]), "Expected exactly one verified APK signer")
        return legacy[0][1].lower()
    require(schemes and counts == ["1"] and len({row[0] for row in schemes}) == len(schemes)
            and all(row[1] in ("", "1") for row in schemes)
            and len({row[2].lower() for row in schemes}) == 1,
            "Expected exactly one verified APK signer")
    return schemes[0][2].lower()


def check_signature(apk, tools, expected):
    output = command([tools / "apksigner", "verify", "--verbose", "--print-certs", apk])
    require(signer_certificate(output) == expected, "APK signing certificate mismatch")


def check_core(apk, pins, unsigned):
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)), f"Duplicate ZIP entries in {apk.name}")
        native = {name.split("/")[1] for name in names if name.startswith("lib/") and not name.endswith("/")}
        require(len(native) == 1 and native <= set(ABIS), f"Expected one supported ABI in {apk.name}")
        abi = native.pop()
        members = [name for name in names if name.endswith("/libmihomo.so")]
        member = f"lib/{abi}/libmihomo.so"
        require(members == [member], f"Expected one embedded libmihomo.so in {apk.name}")
        pin = pins[abi]
        require(archive.getinfo(member).file_size == pin["size"], f"Embedded core size mismatch: {abi}")
        digest = hashlib.sha256()
        with archive.open(member) as core:
            for chunk in iter(lambda: core.read(1024 * 1024), b""):
                digest.update(chunk)
        require(digest.hexdigest() == pin["sha256"], f"Embedded core SHA-256 mismatch: {abi}")
        if unsigned:
            require(not any(re.fullmatch(r"META-INF/[^/]+\.(SF|RSA|DSA|EC)", name, re.IGNORECASE)
                            for name in names), "local-unsigned received a JAR-signed APK")
            with apk.open("rb") as stream:
                stream.seek(max(0, archive.start_dir - 16))
                require(stream.read(16) != b"APK Sig Block 42", "local-unsigned received an APK signing block")
    return abi


def apk_set(directory):
    apks = sorted(directory.glob("*.apk"))
    require(len(apks) == len(ABIS) and all(p.is_file() and not p.is_symlink() for p in apks),
            "Expected exactly three regular APK files (arm64-v8a, armeabi-v7a, x86_64)")
    return apks


def verify_apks(apks, root, version, tools, expected_cert=None):
    pins, found = core_pins(root), {}
    for apk in apks:
        abi = check_core(apk, pins, unsigned=expected_cert is None)
        require(abi not in found, f"Duplicate APK ABI: {abi}")
        check_manifest(command([tools / "aapt2", "dump", "badging", apk]), version, abi)
        if expected_cert is not None:
            check_signature(apk, tools, expected_cert)
        found[abi] = {"file": apk.name, "core": pins[abi]}
    require(set(found) == set(ABIS), "APK set does not cover all three required ABIs")
    return found


def stage_release(args, proof):
    require(not args.output_dir.exists(), "--output-dir must not already exist")
    tools = build_tools(args.build_tools, signed=True)
    expected = certificate_digest(args.expected_cert_sha256)
    with tempfile.TemporaryDirectory(prefix="mihomet-release-", dir=args.output_dir.parent) as temporary:
        staging = Path(temporary)
        inputs = staging / "inputs"
        inputs.mkdir()
        for apk in apk_set(args.apk_dir):
            shutil.copyfile(apk, inputs / apk.name)
        apks = sorted(inputs.glob("*.apk"))
        verified = verify_apks(apks, args.source_dir, proof, tools, expected)
        for abi, item in verified.items():
            target = f"Mihomet-{args.tag}-{abi}.apk"
            (inputs / item["file"]).rename(staging / target)
            item["file"] = target
        inputs.rmdir()
        info = {key: proof[key] for key in ("versionName", "versionCode")}
        (staging / "version-info.json").write_text(json.dumps(info, indent=2) + "\n")
        staging.rename(args.output_dir)
    return {**proof, "certificateSha256": expected, "apks": verified, "output": str(args.output_dir)}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="mode", required=True)
    for mode in ("preflight", "release", "local-unsigned"):
        sub = commands.add_parser(mode)
        sub.add_argument("--source-dir", type=Path, default=ROOT)
        sub.add_argument("--tag", required=True, help="vX.Y.Z, vX.Y.Z-betaN, vX.Y.Z-rcN, or dotted prerelease")
        if mode != "local-unsigned":
            sub.add_argument("--repository", required=True, help="GitHub owner/repository")
            sub.add_argument("--commit", required=True, help="Full checkout/GITHUB_SHA commit")
        else:
            sub.add_argument("--baseline-version-info", type=Path, required=True,
                             help="Explicit offline stable version-info.json; never used by CI")
        if mode != "preflight":
            sub.add_argument("--apk-dir", type=Path, required=True)
            sub.add_argument("--build-tools", type=Path, help="Android build-tools directory (auto-detected from SDK)")
        if mode == "release":
            sub.add_argument("--expected-cert-sha256", required=True, help="SHA-256 of the release X.509 certificate DER")
            sub.add_argument("--output-dir", type=Path, required=True, help="New directory for verified release assets")
    args = parser.parse_args(argv)
    try:
        if args.mode == "local-unsigned":
            require("CI" not in os.environ and "GITHUB_ACTIONS" not in os.environ,
                    "local-unsigned is forbidden in CI/GitHub Actions")
            version = source_version(args.source_dir, args.tag)
            baseline = version_info(load_json(args.baseline_version_info.read_bytes()))
            require("-" not in baseline["versionName"], "Offline baseline must be a stable version")
            check_monotonic(version, baseline)
            apks = verify_apks(apk_set(args.apk_dir), args.source_dir, version,
                               build_tools(args.build_tools, signed=False))
            result = {"mode": "local-unsigned", "publishable": False, **version, "baseline": baseline, "apks": apks}
        else:
            result = preflight(args.source_dir, args.tag, args.commit, args.repository)
            if args.mode == "release":
                result = stage_release(args, result)
        print(json.dumps(result, indent=2))
        return 0
    except (OSError, ValueError, KeyError, TypeError, zipfile.BadZipFile, subprocess.SubprocessError) as error:
        print(f"Release verification FAILED: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
