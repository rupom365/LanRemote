import hashlib
import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import updates


class UpdateTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.u = updates.Updates.__new__(updates.Updates)
        self.u.settings = Path(folder.name)/"updates.json"
        self.u.version = "3.9.9"
        self.u.package = "amd64.deb"
        self.u.window = Mock(capture=None, busy=False)
        self.u.busy = False
        self.u.run = lambda task, complete, manual: complete(task())
        self.u.dialog = Mock(return_value=1)
        self.clock = 100*updates.DAY
        self.version = "3.10.0"
        for target, fn in [("updates.time.time",lambda: self.clock),
                           ("updates.request",lambda *_: json.dumps(self.metadata()))]:
            stub = patch(target, fn)
            stub.start()
            self.addCleanup(stub.stop)

    def metadata(self):
        return dict(tag_name="v"+self.version, draft=False, prerelease=False, assets=[
            dict(name="SHA256SUMS.txt", state="uploaded"),
            dict(name="LanRemote-"+self.version+"-linux-amd64.deb", state="uploaded",
                 digest="sha256:"+hashlib.sha256(b"test").hexdigest())])

    def test_ignore_and_expiry(self):
        self.u.check(False)
        self.u.dialog.assert_called_once()
        self.clock += 6*updates.DAY
        self.u.check(False)
        self.u.dialog.assert_called_once()
        self.clock += updates.DAY
        self.u.check(False)
        self.assertEqual(self.u.dialog.call_count, 2)

    def test_manual_and_new_version(self):
        self.u.check(False)
        self.u.check(True)
        self.assertEqual(self.u.dialog.call_count, 2)
        self.version = "3.10.1"
        self.clock += updates.DAY
        self.u.check(False)
        self.assertEqual(self.u.dialog.call_count, 3)
        self.version = "3.9.9"
        self.u.check(True)
        self.assertEqual(self.u.dialog.call_count, 3)

    def test_reject_incomplete_or_modified_updates(self):
        for bad in [dict(draft=True),dict(prerelease=True),dict(tag_name="v3.9.9-beta"),
                    dict(assets=[])]:
            with self.assertRaises((ValueError,KeyError)):
                updates.release({**self.metadata(),**bad},self.u.version,self.u.package)
        info = updates.release(self.metadata(),self.u.version,self.u.package)
        with patch("updates.request", return_value=b"changed"), self.assertRaises(ValueError):
            updates.download(info,self.u.settings.parent)
        self.assertEqual(list(self.u.settings.parent.iterdir()),[])


if __name__ == "__main__":
    unittest.main()
