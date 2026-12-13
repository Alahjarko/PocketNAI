import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from zipfile import ZipFile

from check_apk_size import LAB, MAIN, check


class ReleaseSize(unittest.TestCase):
    def test_bad_artifacts_fail(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            apk = root / "fixture.apk"
            name = LAB + "previews/example.webp"
            image = root / MAIN / name
            image.parent.mkdir(parents=True)
            image.write_bytes(b"image")

            def build(extra=None):
                with ZipFile(apk, "w") as archive:
                    archive.writestr("AndroidManifest.xml", b"manifest")
                    archive.writestr("classes.dex", b"dex")
                    if extra:
                        archive.writestr(extra, b"data")
                    else:
                        archive.write(image, name)

            build()
            self.assertEqual(check(apk, root)["preview_bytes"], 5)
            for limit in ("APK_LIMIT", "PREVIEW_LIMIT"):
                with patch("check_apk_size." + limit, 4), self.assertRaisesRegex(ValueError, "exceeds"):
                    check(apk, root)
            image.write_bytes(b"other")
            with self.assertRaisesRegex(ValueError, "catalog mismatch"):
                check(apk, root)
            for extra in (LAB + "live-expansion.json", "org/bouncycastle/pqc/crypto/picnic/lowmcL1.bin.properties"):
                build(extra)
                with self.assertRaisesRegex(ValueError, "unexpected packaged data"):
                    check(apk, root)
            build("other")
            with self.assertRaisesRegex(ValueError, "missing catalog"):
                check(apk, root)
