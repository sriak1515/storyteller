import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
COMMAND = ROOT / "scripts/build-kostoryteller-snapshot"
REVISION = "a" * 40


class BuildKostorytellerSnapshotTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name) / "repository"
        (self.root / "scripts").mkdir(parents=True)
        shutil.copy2(COMMAND, self.root / "scripts/build-kostoryteller-snapshot")
        mobile = self.root / "applications/mobile"
        android = mobile / "android"
        apk = android / "app/build/outputs/apk/release/app-release.apk"
        apk.parent.mkdir(parents=True)
        (mobile / "kostoryteller-release.json").write_text(
            json.dumps(
                {
                    "versionCode": 2110104,
                    "versionName": "2.11.1-ko.4",
                    "signingCertificateSha256": ":".join(["AB"] * 32),
                }
            )
        )
        (android / "gradlew").write_text(
            "#!/bin/sh\nset -eu\nprintf apk > app/build/outputs/apk/release/app-release.apk\n"
        )
        (android / "gradlew").chmod(0o755)

        binaries = self.root / "bin"
        binaries.mkdir()
        self.write_command(binaries, "yarn", "exit 0")
        self.write_command(
            binaries,
            "aapt2",
            "printf \"%s\\n\" \"package: name='io.raph.kostoryteller' versionCode='2110104' versionName='2.11.1-ko.4'\"",
        )
        self.apksigner = self.write_command(
            binaries,
            "apksigner",
            "printf '%s\\n' 'Verifies' 'Number of signers: 1' "
            "'Signer #1 certificate DN: CN=KOStoryteller Personal' "
            f"'Signer #1 certificate SHA-256 digest: {'ab' * 32}'",
        )
        signing = self.root / "signing"
        signing.mkdir()
        names = ["release.jks", "store-password", "key-alias", "key-password"]
        for name in names:
            (signing / name).write_text(name)
        self.environment = os.environ | {
            "PATH": f"{binaries}:{os.environ['PATH']}",
            "AAPT2": str(binaries / "aapt2"),
            "APKSIGNER": str(self.apksigner),
            "KOSTORYTELLER_KEYSTORE_FILE": str(signing / names[0]),
            "KOSTORYTELLER_STORE_PASSWORD_FILE": str(signing / names[1]),
            "KOSTORYTELLER_KEY_ALIAS_FILE": str(signing / names[2]),
            "KOSTORYTELLER_KEY_PASSWORD_FILE": str(signing / names[3]),
        }

    def write_command(self, directory, name, body):
        path = directory / name
        path.write_text(f"#!/bin/sh\nset -eu\n{body}\n")
        path.chmod(0o755)
        return path

    def run_builder(self, output, revision=REVISION):
        return subprocess.run(
            [self.root / "scripts/build-kostoryteller-snapshot", revision, output],
            text=True,
            capture_output=True,
            env=self.environment,
        )

    def test_builds_checked_commit_named_apk_and_checksum(self):
        output = self.root / "output"
        result = self.run_builder(output)
        self.assertEqual(result.returncode, 0, result.stderr)
        apk = output / f"kostoryteller-snapshot-{REVISION}.apk"
        self.assertEqual(apk.read_bytes(), b"apk")
        self.assertIn(apk.name, (output / f"{apk.name}.sha256").read_text())

    def test_rejects_invalid_revision_or_signer_without_output(self):
        output = self.root / "invalid"
        self.assertEqual(self.run_builder(output, "main").returncode, 65)
        self.assertFalse(output.exists())
        self.apksigner.write_text(
            "#!/bin/sh\nprintf '%s\\n' 'Verifies' 'Number of signers: 1' "
            "'Signer #1 certificate DN: CN=Android Debug'\n"
        )
        self.assertEqual(self.run_builder(output).returncode, 65)
        self.assertFalse(output.exists())

    def test_rejects_apk_version_mismatch(self):
        output = self.root / "wrong-version"
        Path(self.environment["AAPT2"]).write_text(
            "#!/bin/sh\nprintf \"%s\\n\" \"package: name='io.raph.kostoryteller' versionCode='1' versionName='wrong'\"\n"
        )
        self.assertEqual(self.run_builder(output).returncode, 65)
        self.assertFalse(output.exists())


if __name__ == "__main__":
    unittest.main()
