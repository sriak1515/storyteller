import importlib.machinery
import json
import tempfile
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parent.parent
COMMAND = ROOT / "scripts/publish-kostoryteller-release"


class FakeForgejo:
    existing = False
    events = []

    def __init__(self):
        self.uploaded = []

    def request(self, method, path, *_arguments):
        if "/releases/tags/" in path:
            return (200, {}) if self.existing else (404, None)
        if path.endswith("/assets"):
            return 200, self.uploaded
        raise AssertionError((method, path))

    def json(self, method, path, value):
        self.events.append((method, path, value))
        if method == "POST":
            return 201, {"id": 1, "draft": True}
        return 200, {"id": 1, "draft": False}

    def upload(self, _release_id, path):
        self.events.append(("upload", path.name))
        self.uploaded.append({"name": path.name, "size": path.stat().st_size})


class PublishKostorytellerReleaseTest(unittest.TestCase):
    def setUp(self):
        loader = importlib.machinery.SourceFileLoader("mobile_publisher", str(COMMAND))
        self.publisher = loader.load_module()
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.assets = Path(self.temporary.name)
        version = "2.11.1-ko.1"
        names = [
            f"kostoryteller-{version}.apk",
            f"kostoryteller-{version}.apk.sha256",
            f"kostoryteller-{version}-tested-set.json",
            f"kostoryteller-{version}-release-notes.md",
        ]
        for name in names:
            (self.assets / name).write_text(name)
        (self.assets / names[2]).write_text(
            json.dumps(
                {
                    "component": "mobile",
                    "tag": "mobile-v2.11.1-ko.1",
                    "sourceRevision": "a" * 40,
                }
            )
        )
        FakeForgejo.existing = False
        FakeForgejo.events = []

    def test_uploads_all_assets_before_finalizing(self):
        with mock.patch.object(self.publisher, "Forgejo", FakeForgejo):
            self.publisher.publish("mobile-v2.11.1-ko.1", self.assets)
        self.assertEqual(FakeForgejo.events[0][:2], ("POST", "/releases"))
        self.assertEqual(FakeForgejo.events[-1][:2], ("PATCH", "/releases/1"))
        self.assertEqual(
            len([event for event in FakeForgejo.events if event[0] == "upload"]), 4
        )

    def test_existing_release_stops_before_creating_draft(self):
        FakeForgejo.existing = True
        with mock.patch.object(self.publisher, "Forgejo", FakeForgejo):
            with self.assertRaisesRegex(ValueError, "already exists"):
                self.publisher.publish("mobile-v2.11.1-ko.1", self.assets)
        self.assertEqual(FakeForgejo.events, [])


if __name__ == "__main__":
    unittest.main()
