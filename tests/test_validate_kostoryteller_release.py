import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
COMMAND = ROOT / "scripts/validate-kostoryteller-release"


def git(directory, *arguments):
    return subprocess.check_output(
        ["git", "-C", directory, *arguments], text=True, stderr=subprocess.DEVNULL
    ).strip()


class ValidateKostorytellerReleaseTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name) / "repository"
        (self.root / "scripts").mkdir(parents=True)
        shutil.copy2(COMMAND, self.root / "scripts/validate-kostoryteller-release")
        mobile = self.root / "applications/mobile"
        mobile.mkdir(parents=True)
        (mobile / "package.json").write_text(json.dumps({"version": "2.11.1"}))
        (mobile / "kostoryteller-release.json").write_text(
            json.dumps(
                {
                    "schemaVersion": 1,
                    "upstreamVersion": "2.11.1",
                    "downstreamSequence": 1,
                    "versionName": "2.11.1-ko.1",
                    "versionCode": 2110101,
                    "signingCertificateSha256": ":".join(["AB"] * 32),
                }
            )
        )
        self.android = self.root / "android"
        (self.android / "app/src/main").mkdir(parents=True)
        (self.android / "app/src/main/AndroidManifest.xml").write_text("<manifest />\n")
        (self.android / "app/build.gradle").write_text(
            "namespace 'io.raph.kostoryteller'\n"
            "applicationId 'io.raph.kostoryteller'\n"
            'versionName "2.11.1-ko.1"\n'
            "versionCode 2110101\n"
        )
        self.apk = self.root / "app.apk"
        self.apk.write_bytes(b"apk")
        self.aapt2 = self.root / "aapt2"
        self.aapt2.write_text(
            "#!/bin/sh\n"
            "printf \"%s\\n\" \"package: name='io.raph.kostoryteller' versionCode='2110101' versionName='2.11.1-ko.1'\"\n"
        )
        self.aapt2.chmod(0o755)
        self.apksigner = self.root / "apksigner"
        self.apksigner.write_text(
            "#!/bin/sh\n"
            "printf '%s\\n' 'Verifies' 'Number of signers: 1' "
            "'Signer #1 certificate DN: CN=KOStoryteller Personal' "
            "'Signer #1 certificate SHA-256 digest: " + "ab" * 32 + "'\n"
        )
        self.apksigner.chmod(0o755)
        git(self.root, "init", "--quiet")
        git(self.root, "config", "user.name", "Release test")
        git(self.root, "config", "user.email", "release-test@example.invalid")
        git(self.root, "add", ".")
        git(self.root, "commit", "--quiet", "-m", "fixture")
        git(self.root, "tag", "mobile-v2.11.1-ko.1")
        self.environment = os.environ | {
            "AAPT2": str(self.aapt2),
            "APKSIGNER": str(self.apksigner),
        }

    def run_validator(self, tag="mobile-v2.11.1-ko.1"):
        return subprocess.run(
            [self.root / "scripts/validate-kostoryteller-release", tag, self.android, self.apk],
            text=True,
            capture_output=True,
            env=self.environment,
        )

    def test_accepts_matching_tag_project_and_apk(self):
        self.assertEqual(self.run_validator().returncode, 0)

    def test_rejects_tag_metadata_or_generated_project_mismatch(self):
        self.assertEqual(
            self.run_validator("mobile-v2.11.1-ko.01").returncode, 65
        )
        (self.android / "app/build.gradle").write_text("applicationId 'wrong'\n")
        self.assertEqual(self.run_validator().returncode, 65)

    def test_rejects_final_apk_mismatch(self):
        self.aapt2.write_text("#!/bin/sh\nprintf '%s\\n' \"package: name='wrong'\"\n")
        self.assertEqual(self.run_validator().returncode, 65)

    def test_rejects_wrong_signer_or_non_increasing_version(self):
        self.apksigner.write_text(
            "#!/bin/sh\nprintf '%s\\n' 'Verifies' 'Number of signers: 1' "
            "'Signer #1 certificate DN: CN=Android Debug' "
            "'Signer #1 certificate SHA-256 digest: " + "ab" * 32 + "'\n"
        )
        self.assertEqual(self.run_validator().returncode, 65)
        self.apksigner.write_text("#!/bin/sh\nexit 1\n")
        result = subprocess.run(
            [
                self.root / "scripts/validate-kostoryteller-release",
                "mobile-v2.11.1-ko.1",
                self.android,
                self.apk,
                "2110101",
            ],
            env=self.environment,
        )
        self.assertEqual(result.returncode, 65)


if __name__ == "__main__":
    unittest.main()
