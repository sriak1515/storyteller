import os
import shutil
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
COMMAND = ROOT / "scripts/release-kostoryteller-dry-run"


class ReleaseKostorytellerDryRunTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name) / "repository"
        (self.root / "scripts").mkdir(parents=True)
        shutil.copy2(COMMAND, self.root / "scripts/release-kostoryteller-dry-run")
        android = self.root / "applications/mobile/android"
        (android / "app/build/outputs/apk/release").mkdir(parents=True)
        (android / "gradlew").write_text(
            "#!/bin/sh\nset -eu\nprintf '%s\\n' gradle >> \"$CALLS\"\nprintf apk > app/build/outputs/apk/release/app-release.apk\n"
        )
        (android / "gradlew").chmod(0o755)
        self.calls = self.root / "calls"
        self.write_script(
            "verify-kostoryteller-in-container",
            "printf '%s\\n' verify >> \"$CALLS\"\n[ \"${FAIL_VERIFY:-0}\" != 1 ]",
        )
        self.write_script("validate-kostoryteller-release", "printf '%s\\n' validate >> \"$CALLS\"")
        self.write_script(
            "generate-kostoryteller-release",
            "printf '%s\\n' generate >> \"$CALLS\"\nprintf checksum > \"$4/kostoryteller-2.11.1-ko.1.apk.sha256\"",
        )
        binaries = self.root / "bin"
        binaries.mkdir()
        yarn = binaries / "yarn"
        yarn.write_text("#!/bin/sh\nprintf '%s\\n' prebuild >> \"$CALLS\"\n")
        yarn.chmod(0o755)
        self.signing = self.root / "signing"
        self.signing.mkdir()
        names = ["release.jks", "store-password", "key-alias", "key-password"]
        for name in names:
            (self.signing / name).write_text(name)
        self.environment = os.environ | {
            "CALLS": str(self.calls),
            "PATH": f"{binaries}:{os.environ['PATH']}",
            "KOSTORYTELLER_KEYSTORE_FILE": str(self.signing / names[0]),
            "KOSTORYTELLER_STORE_PASSWORD_FILE": str(self.signing / names[1]),
            "KOSTORYTELLER_KEY_ALIAS_FILE": str(self.signing / names[2]),
            "KOSTORYTELLER_KEY_PASSWORD_FILE": str(self.signing / names[3]),
        }

    def write_script(self, name, body):
        path = self.root / "scripts" / name
        path.write_text("#!/bin/sh\nset -eu\n" + textwrap.dedent(body) + "\n")
        path.chmod(0o755)

    def run_dry_run(self, output, environment=None):
        return subprocess.run(
            [
                self.root / "scripts/release-kostoryteller-dry-run",
                "mobile-v2.11.1-ko.1",
                self.root / "kostoryteller",
                output,
            ],
            text=True,
            capture_output=True,
            env=environment or self.environment,
        )

    def test_builds_and_validates_before_exposing_assets(self):
        output = self.root / "output"
        result = self.run_dry_run(output)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(
            self.calls.read_text().splitlines(),
            ["verify", "prebuild", "gradle", "validate", "generate"],
        )
        self.assertTrue((output / "kostoryteller-2.11.1-ko.1.apk").is_file())

    def test_missing_signing_input_or_existing_output_fails_before_checks(self):
        environment = self.environment | {"KOSTORYTELLER_KEY_PASSWORD_FILE": ""}
        self.assertEqual(
            self.run_dry_run(self.root / "missing", environment).returncode, 65
        )
        output = self.root / "existing"
        output.mkdir()
        self.assertEqual(self.run_dry_run(output).returncode, 65)
        self.assertFalse(self.calls.exists())

    def test_failed_verification_exposes_no_assets(self):
        output = self.root / "failed"
        result = self.run_dry_run(
            output, self.environment | {"FAIL_VERIFY": "1"}
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(output.exists())
        self.assertEqual(self.calls.read_text().splitlines(), ["verify"])


if __name__ == "__main__":
    unittest.main()
