import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import release_tools as release


GH_FIXTURE = '''#!/usr/bin/env python3
import json
import os
import sys

args = sys.argv[1:]
if args[0] != "api":
    sys.exit(0)
status = os.environ.get("GH_FIXTURE_STATUS", "200")
if status != "200":
    print("gh: fixture API failure (HTTP " + status + ")", file=sys.stderr)
    sys.exit(1)
data = json.loads(os.environ.get("GH_FIXTURE_REPOSITORY", '{"full_name":"fixture/module"}'))
if "--jq" in args:
    print(json.dumps(data.get("permissions", {}).get("push")))
elif "--silent" not in args:
    print(json.dumps(data))
'''


def dex_fixture(descriptor, defined=True):
    encoded = descriptor.encode()
    data = bytearray(152)
    data[:8] = b"dex\n035\0"
    struct.pack_into("<II", data, 56, 1, 112)
    struct.pack_into("<II", data, 64, 1, 116)
    struct.pack_into("<II", data, 96, int(defined), 120)
    struct.pack_into("<I", data, 112, 152)
    return bytes(data) + bytes([len(encoded)]) + encoded + b"\0"


class ReleaseToolsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def properties(self, name="0.1.0", code="1"):
        (self.root / "gradle.properties").write_text(
            f"appVersionName={name}\nappVersionCode={code}\n",
            encoding="utf-8",
            newline="\n",
        )
        return release.read_version(self.root)

    def test_version_and_xposed_tag(self):
        self.assertEqual(self.properties()["xposed_tag"], "1-0.1.0")
        self.assertEqual(self.properties()["source_tag"], "v0.1.0")
        self.assertEqual(self.properties("0.2.0-beta.1", "2")["source_tag"], "v0.2.0-beta.1")

    def test_rejects_invalid_versions_and_codes(self):
        for name in ["../0.1.0", "0.1.0;echo unsafe", "0.1.0 unsafe", "v0.1.0", "01.2.3"]:
            with self.subTest(name=name), self.assertRaises(ValueError):
                self.properties(name)
        for code in ["0", "-1", "2147483647", "1x"]:
            with self.subTest(code=code), self.assertRaises(ValueError):
                self.properties(code=code)

    def test_exact_changelog_section(self):
        text = "## [0.1.00]\nwrong\n## [0.1.0] - 2026-12-23\nright\n## [0.0.9]\nold\n"
        self.assertEqual(release.extract_notes(text, "0.1.0"), "right\n")
        for invalid in ["## [0.1.00]\nwrong", "## [0.1.0]\n\n## [0.0.9]\nold",
                        "## [0.1.0]\nfirst\n## [0.1.0]\nsecond"]:
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                release.extract_notes(invalid, "0.1.0")

    def test_metadata_allowlist_and_source_links(self):
        (self.root / "README.md").write_text(
            "[changelog](CHANGELOG.md) [license](LICENSE) [web](https://example.com) [anchor](#use)\n",
            encoding="utf-8",
            newline="\n",
        )
        (self.root / "local.properties").write_text("not-for-publication", encoding="utf-8")
        output = self.root / "metadata"
        commit = "a" * 40
        release.write_xposed_metadata(self.root, output, "owner/project", commit)
        self.assertEqual({p.name for p in output.iterdir()}, {"README.md", "SCOPE", "SOURCE_URL", "SUMMARY"})
        self.assertEqual((output / "SCOPE").read_text(encoding="utf-8"), '["com.miui.tsmclient"]\n')
        text = (output / "README.md").read_text(encoding="utf-8")
        self.assertIn(f"https://github.com/owner/project/blob/{commit}/CHANGELOG.md", text)
        self.assertIn(f"https://github.com/owner/project/blob/{commit}/LICENSE", text)
        self.assertIn("[web](https://example.com)", text)
        self.assertIn("[anchor](#use)", text)

    def archive(
        self,
        *,
        extra_abi=False,
        defined=True,
        scope=release.SCOPE,
        entry=release.ENTRY,
        dex_entry=None,
        module_prop="minApiVersion=102\ntargetApiVersion=102\nstaticScope=true\nautoHotReload=true\n",
    ):
        apk = self.root / "fixture.apk"
        actual_dex_entry = entry if dex_entry is None else dex_entry
        with zipfile.ZipFile(apk, "w") as z:
            z.writestr("lib/arm64-v8a/libdexkit.so", b"fixture")
            if extra_abi:
                z.writestr("lib/x86_64/libdexkit.so", b"extra ABI")
            z.writestr("META-INF/xposed/java_init.list", entry)
            z.writestr("META-INF/xposed/scope.list", scope)
            z.writestr("META-INF/xposed/module.prop", module_prop)
            z.writestr("classes.dex", dex_fixture("L" + actual_dex_entry.replace(".", "/") + ";", defined))
        return apk

    def test_archive_accepts_debug_and_release_variants(self):
        release.verify_archive(self.archive(), variant="debug")
        release.verify_archive(self.archive(extra_abi=True), variant="debug")
        release.verify_archive(self.archive(), variant="release")
        release.verify_archive(self.archive(entry="s6", dex_entry="s6"), variant="release")
        release.verify_archive(self.archive(entry="s6", dex_entry="s6"), variant="unsigned")

    def test_archive_rejects_invalid_abi_scope_prop_or_entry(self):
        cases = [
            ("release", {"extra_abi": True}),
            ("unsigned", {"extra_abi": True}),
            ("release", {"defined": False}),
            ("release", {"entry": "s6", "dex_entry": "other"}),
            ("debug", {"entry": "s6", "dex_entry": "s6"}),
            ("release", {"scope": "android"}),
            ("release", {"entry": ""}),
            ("release", {"entry": "bad entry name"}),
            ("release", {"module_prop": "minApiVersion=102\ntargetApiVersion=102\nstaticScope=true\n"}),
        ]
        for variant, args in cases:
            with self.subTest(variant=variant, args=args), self.assertRaises(ValueError):
                release.verify_archive(self.archive(**args), variant=variant)

    def test_badging_requires_correct_version_package_and_debug_flag(self):
        version = self.properties()
        good = "package: name='org.hdhmc.cardpinner' versionCode='1' versionName='0.1.0'\n"
        release.parse_badging(good, version, "release")
        release.parse_badging(good + "application-debuggable\n", version, "debug")
        for text, variant in [(good, "debug"), (good + "application-debuggable", "release"),
                              (good.replace("'1'", "'2'"), "release"),
                              (good.replace("org.hdhmc.cardpinner", "wrong.package"), "release")]:
            with self.subTest(text=text, variant=variant), self.assertRaises(ValueError):
                release.parse_badging(text, version, variant)

    def test_certificate_pin_rejects_wrong_signer(self):
        version = self.properties()
        apk = self.archive()
        badging = "package: name='org.hdhmc.cardpinner' versionCode='1' versionName='0.1.0'"
        results = [subprocess.CompletedProcess([], 0, stdout=badging),
                   subprocess.CompletedProcess([], 0, stdout="Signer #1 certificate SHA-256 digest: " + "a" * 64)]
        with patch.object(release, "sdk_tool", return_value="fixture"), \
             patch.object(release.subprocess, "run", side_effect=results), \
             patch.dict(os.environ, {"RELEASE_CERT_SHA256": "b" * 64}), self.assertRaises(ValueError):
            release.verify_apk(apk, "release", version)

    def test_old_and_new_certificate_formats(self):
        digest = "a" * 64
        for signer in ["Signer #1", "Signer (minSdkVersion=28, maxSdkVersion=2147483647)"]:
            output = f"{signer} certificate SHA-256 digest: {digest}\n"
            output += "Source Stamp Signer certificate SHA-256 digest: " + "b" * 64 + "\n"
            output += f"{signer} public key SHA-256 digest: " + "c" * 64 + "\n"
            with self.subTest(signer=signer):
                self.assertEqual(release.parse_certificate(output), digest)
                self.assertEqual(release.parse_certificate(output + output), digest)

    def test_rejects_missing_or_ambiguous_signing_certificates(self):
        for output in ["no certificate", "Signer #1 certificate SHA-256 digest: 1234",
                       "Signer #1 certificate SHA-256 digest: " + "a" * 64 + "\n"
                       "Signer #2 certificate SHA-256 digest: " + "b" * 64]:
            with self.subTest(output=output), self.assertRaises(ValueError):
                release.parse_certificate(output)

    def test_uses_installed_ci_build_tools_instead_of_newest_preinstalled(self):
        for version in ["36.0.0", "38.0.0"]:
            directory = self.root / "build-tools" / version
            directory.mkdir(parents=True)
            (directory / "apksigner").write_text("fixture", encoding="utf-8")
        with patch.dict(os.environ, {"ANDROID_HOME": str(self.root), "ANDROID_BUILD_TOOLS_VERSION": "36.0.0"}):
            self.assertEqual(release.sdk_tool("apksigner"), str(self.root / "build-tools/36.0.0/apksigner"))


@unittest.skipIf(os.name == "nt", "POSIX shell script tests run on Linux CI")
class RepositoryAccessTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        root = Path(self.temp.name)
        gh = root / "gh"
        gh.write_text(GH_FIXTURE, encoding="utf-8", newline="\n")
        gh.chmod(0o755)
        self.env = dict(os.environ, GH_TOKEN="test-fixture", GH_FIXTURE_STATUS="200",
                        PATH=str(root) + os.pathsep + os.environ["PATH"])
        self.script = Path(__file__).resolve().parents[1] / "check_repository.sh"

    def check(self, repository="fixture/module", **overrides):
        return subprocess.run(["bash", str(self.script), repository],
                              env=dict(self.env, **overrides), capture_output=True, text=True)

    def test_accepts_accessible_repo_without_user_push_permissions(self):
        for response in ['{"full_name":"fixture/module"}',
                         '{"full_name":"fixture/module","permissions":{"push":false}}']:
            with self.subTest(response=response):
                result = self.check(GH_FIXTURE_REPOSITORY=response)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn("Repository accessible: fixture/module", result.stdout)

    def test_api_failures_are_not_ignored(self):
        for status in ("401", "403", "404", "500"):
            with self.subTest(status=status):
                result = self.check(GH_FIXTURE_STATUS=status)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("HTTP " + status, result.stderr)
                self.assertIn("Cannot access fixture/module", result.stderr)

    def test_requires_token_and_valid_repository(self):
        self.assertNotEqual(self.check(GH_TOKEN="").returncode, 0)
        for repository in ("owner", "owner/repo/extra", "owner/repo?query", "owner/repo\n"):
            with self.subTest(repository=repository):
                self.assertNotEqual(self.check(repository).returncode, 0)


@unittest.skipIf(os.name == "nt", "POSIX shell script tests run on Linux CI")
class XposedSyncTest(unittest.TestCase):
    def test_empty_repo_idempotence_and_preserving_unrelated_files(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            bare = root / "remote.git"
            metadata = root / "metadata"
            metadata.mkdir()
            names = ("README.md", "SCOPE", "SOURCE_URL", "SUMMARY")
            for name in names:
                (metadata / name).write_text("fixture metadata\n", encoding="utf-8", newline="\n")
            binary = root / "bin"
            binary.mkdir()
            gh = binary / "gh"
            gh.write_text(GH_FIXTURE, encoding="utf-8", newline="\n")
            gh.chmod(0o755)
            config = root / "gitconfig"
            env = dict(os.environ, GH_TOKEN="test-fixture", XPOSED_REPOSITORY="fixture/module",
                       METADATA_DIR=str(metadata), GITHUB_OUTPUT=str(root / "output"),
                       GIT_CONFIG_GLOBAL=str(config), GIT_CONFIG_NOSYSTEM="1",
                       PATH=str(binary) + os.pathsep + os.environ["PATH"])

            def git(*args):
                return subprocess.check_output(["git", *args], env=env, stderr=subprocess.STDOUT, text=True).strip()

            git("init", "--bare", "-b", "main", str(bare))
            git("config", "--file", str(config), f"url.{bare.as_uri()}.insteadOf", "https://github.com/fixture/module.git")
            script = Path(__file__).resolve().parents[1] / "sync_xposed.sh"

            def sync():
                subprocess.run(["bash", str(script)], env=env, check=True, capture_output=True, text=True)
                return git("--git-dir", str(bare), "rev-parse", "main")

            first = sync()
            denied = subprocess.run(["bash", str(script)], env=dict(env, GH_FIXTURE_STATUS="403"),
                                    capture_output=True, text=True)
            self.assertNotEqual(denied.returncode, 0)
            self.assertEqual(git("--git-dir", str(bare), "rev-parse", "main"), first)
            self.assertEqual(first, sync())
            self.assertEqual(set(git("--git-dir", str(bare), "ls-tree", "--name-only", "main").splitlines()), set(names))
            clone = root / "clone"
            git("clone", str(bare), str(clone))
            (clone / "unrelated.txt").write_text("preserve me", encoding="utf-8")
            git("-C", str(clone), "add", "unrelated.txt")
            git("-C", str(clone), "-c", "user.name=Fixture", "-c", "user.email=fixture@example.com", "commit", "-m", "fixture")
            git("-C", str(clone), "push", "origin", "main")
            (metadata / "README.md").write_text("updated metadata\n", encoding="utf-8", newline="\n")
            self.assertNotEqual(first, sync())
            self.assertEqual(git("--git-dir", str(bare), "show", "main:unrelated.txt"), "preserve me")
            self.assertEqual(git("--git-dir", str(bare), "show", "main:README.md"), "updated metadata")


if __name__ == "__main__":
    unittest.main()
