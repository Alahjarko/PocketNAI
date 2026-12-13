import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

HERE = Path(__file__).resolve().parent
LIVE = HERE.parent / "app/src/main/res/xml/file_paths.xml"


class FilePaths(unittest.TestCase):
    def check_cli(self, path, valid):
        result = subprocess.run([sys.executable, "-B", HERE / "check_file_paths.py", path],
                                capture_output=True, text=True, timeout=5)
        self.assertEqual(result.returncode == 0, valid, result.stderr)
        if not valid:
            self.assertIn(str(path), result.stderr)
            self.assertNotIn("Traceback", result.stderr)

    def variant(self, data, valid=False):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "paths.xml"
            path.write_bytes(data)
            self.check_cli(path, valid)

    def test_shipping_and_equivalent_xml(self):
        self.check_cli(LIVE, True)
        root = ET.parse(LIVE).getroot()
        root[:] = list(reversed(root))
        root.insert(0, ET.Comment(" <!DOCTYPE example> "))
        self.variant(ET.tostring(root).replace(b"/>", b"  />\n"), True)

    def test_clean_exports_required_independently_of_live_file(self):
        self.variant(b'<paths><cache-path name="updates" path="updates/" />'
                     b'<files-path name="generations" path="generations/" /></paths>')

    def test_never_expand_the_share_boundary(self):
        for change in (
            lambda x: x.append(x[0]),
            lambda x: ET.SubElement(x, "root-path", name="extra", path="."),
            lambda x: x[1].set("path", "../"),
            lambda x: x[0].set("name", "other"),
            lambda x: setattr(x[0], "tag", "files-path"),
            lambda x: setattr(x[1], "tag", "{other}cache-path"),
            lambda x: ET.SubElement(x[0], "external-path"),
            lambda x: x[2].set("extra", "true"),
            lambda x: x.set("extra", "true"),
            lambda x: setattr(x, "tag", "resources"),
        ):
            root = ET.parse(LIVE).getroot()
            change(root)
            with self.subTest(xml=ET.tostring(root)):
                self.variant(ET.tostring(root))

    def test_invalid_input(self):
        for data in (b"", b"<paths>", b'<?xml version="1.0" encoding="bogus"?><paths/>'):
            self.variant(data)
        with tempfile.TemporaryDirectory() as folder:
            self.check_cli(Path(folder) / "missing.xml", False)


if __name__ == "__main__":
    unittest.main()
