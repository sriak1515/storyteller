import hashlib
import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
COMMAND = ROOT / "scripts/generate-kostoryteller-release"


def git(directory, *arguments):
    return subprocess.check_output(
        ["git", "-C", directory, *arguments], text=True, stderr=subprocess.DEVNULL
    ).strip()


class GenerateKostorytellerReleaseTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name) / "storyteller"
        (self.root / "scripts").mkdir(parents=True)
        shutil.copy2(COMMAND, self.root / "scripts/generate-kostoryteller-release")
        mobile = self.root / "applications/mobile"
        mobile.mkdir(parents=True)
        (mobile / "package.json").write_text(json.dumps({"version": "2.11.1"}))
        (mobile / "kostoryteller-release.json").write_text(
            json.dumps(
                {
                    "upstreamVersion": "2.11.1",
                    "downstreamSequence": 1,
                    "versionName": "2.11.1-ko.1",
                    "versionCode": 2110101,
                    "signingCertificateSha256": ":".join(["AB"] * 32),
                }
            )
        )
        git(self.root, "init", "--quiet")
        git(self.root, "config", "user.name", "Release test")
        git(self.root, "config", "user.email", "release-test@example.invalid")
        git(self.root, "add", ".")
        git(self.root, "commit", "--quiet", "-m", "fixture")
        self.revision = git(self.root, "rev-parse", "HEAD")
        git(self.root, "tag", "mobile-v2.11.1-ko.1")
        self.ko = Path(self.temporary.name) / "kostoryteller"
        (self.ko / "release").mkdir(parents=True)
        (self.ko / "storyteller-source.sh").write_text(
            "STORYTELLER_REPOSITORY='ssh://git@example.invalid/storyteller.git'\n"
            f"STORYTELLER_REVISION='{self.revision}'\n"
        )
        (self.ko / "release/environment.json").write_text(
            json.dumps(
                {
                    "supportedProtocolVersions": [1],
                    "testedKoreader": {
                        "version": "v2025.10",
                        "revision": "0" * 40,
                        "platform": "kobo-aura-one",
                    },
                }
            )
        )
        self.output = Path(self.temporary.name) / "output"
        self.apk = Path(self.temporary.name) / "kostoryteller-2.11.1-ko.1.apk"
        self.apk.write_bytes(b"signed apk")

    def generate(self, tag="mobile-v2.11.1-ko.1", integration=None):
        return subprocess.run(
            [
                self.root / "scripts/generate-kostoryteller-release",
                tag,
                self.apk,
                integration or self.ko,
                self.output,
            ],
            text=True,
            capture_output=True,
            env=os.environ,
        )

    def test_generates_checksum_notes_and_exact_tested_set(self):
        result = self.generate()
        self.assertEqual(result.returncode, 0, result.stderr)
        apk_sha = hashlib.sha256(self.apk.read_bytes()).hexdigest()
        checksum = self.output / f"{self.apk.name}.sha256"
        self.assertEqual(checksum.read_text(), f"{apk_sha}  {self.apk.name}\n")
        manifest = json.loads(
            (self.output / "kostoryteller-2.11.1-ko.1-tested-set.json").read_text()
        )
        self.assertEqual(manifest["sourceRevision"], self.revision)
        self.assertEqual(manifest["supportedProtocolVersions"], [1])
        self.assertEqual(manifest["storyteller"]["android"]["versionCode"], 2110101)
        self.assertEqual(manifest["artifacts"][0]["sha256"], apk_sha)

    def test_requires_integration_record_for_the_exact_revision(self):
        integration = Path(self.temporary.name) / "integration.json"
        record = json.loads((self.ko / "release/environment.json").read_text())
        record.update(
            schemaVersion=1,
            kostorytellerRevision="1" * 40,
            storytellerRevision="0" * 40,
            storytellerMobileVersion="2.11.1",
        )
        integration.write_text(json.dumps(record))
        result = self.generate(integration=integration)
        self.assertEqual(result.returncode, 65, result.stderr)
        self.assertFalse(self.output.exists())
        record["storytellerRevision"] = self.revision
        integration.write_text(json.dumps(record))
        result = self.generate(integration=integration)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_rejects_tag_metadata_or_kostoryteller_pin_mismatch(self):
        self.assertEqual(self.generate("mobile-v2.11.1-ko.01").returncode, 65)
        (self.ko / "storyteller-source.sh").write_text(
            "STORYTELLER_REPOSITORY='ssh://git@example.invalid/storyteller.git'\n"
            f"STORYTELLER_REVISION='{'0' * 40}'\n"
        )
        self.assertEqual(self.generate().returncode, 65)


if __name__ == "__main__":
    unittest.main()
