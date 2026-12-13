import shutil
import tempfile
import unittest
from pathlib import Path

from check_contracts import CODE, MAIN, ROOT, XML, android, database, delivery, kotlin


class Contracts(unittest.TestCase):
    def test_mutations_are_detected(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for directory in (CODE, XML, Path("app/schemas")):
                shutil.copytree(ROOT / directory, root / directory)
            for file in (MAIN / "AndroidManifest.xml", Path("gradle.properties"), Path("app/build.gradle.kts")):
                shutil.copy(ROOT / file, root / file)
            for check in (android, database, delivery, kotlin):
                check(root)
            for check, path, before, after in [
                (android, XML / "backup_rules.xml", "pocketnai_secure.xml", "other.xml"),
                (android, XML / "data_extraction_rules.xml", "mcp-jobs/", "other/"),
                (android, MAIN / "AndroidManifest.xml", "@xml/file_paths", "@xml/unverified"),
                (android, MAIN / "AndroidManifest.xml", 'android:exported="false"', 'android:exported="true"'),
                (database, CODE / "data/local/PocketNaiDatabase.kt", "MIGRATION_14_15,", ""),
                (delivery, "gradle.properties", "leaveApksInstalledAfterRun=true", "leaveApksInstalledAfterRun=false"),
                (delivery, "app/build.gradle.kts", "https://image.novelai.net", "https://other.invalid"),
                (kotlin, CODE / "data/mcp/LocalMcpServer.kt", 'NanoHTTPD("127.0.0.1"', 'NanoHTTPD("0.0.0.0"'),
                (kotlin, CODE / "data/security/CredentialStore.kt", 'KEY_IV = "token_iv"', 'KEY_IV = "v2"'),
                (kotlin, CODE / "di/AppContainer.kt", ".retryOnConnectionFailure(false)", ".retryOnConnectionFailure(true)"),
                (kotlin, CODE / "domain/metadata/NovelAiMetadataParser.kt", "package ", "import android.util.Log\npackage "),
                (kotlin, CODE / "data/local/PocketNaiDatabase.kt", "ALTER TABLE generations ADD", "DROP TABLE generations"),
                (kotlin, CODE / "data/network/RedactingHttpLogger.kt", "request.method", "request.headers"),
            ]:
                with self.subTest(path=path, mutation=before):
                    target = root / path
                    original = target.read_text(encoding="utf-8")
                    self.assertIn(before, original)
                    try:
                        target.write_text(original.replace(before, after, 1), encoding="utf-8")
                        with self.assertRaises(ValueError):
                            check(root)
                    finally:
                        target.write_text(original, encoding="utf-8")


if __name__ == "__main__":
    unittest.main()
