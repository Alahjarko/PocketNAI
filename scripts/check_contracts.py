"""Offline source checks for the manual Android verification and release jobs."""
import hashlib
import json
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

from artist_previews import extension
from check_file_paths import check_paths

ROOT = Path(__file__).resolve().parents[1]
MAIN = Path("app/src/main")
CODE = MAIN / "java/net/pocketnai"
XML = MAIN / "res/xml"
NS = "{http://schemas.android.com/apk/res/android}"
STORES = {
    "chat/LlmSettingsStore.kt": "pocketnai_llm",
    "openai/OpenAiImageSettings.kt": "pocketnai_openai_images",
    "mcp/McpAccess.kt": "pocketnai_mcp",
}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def android(root: Path):
    check_paths(root / XML / "file_paths.xml")
    app = ET.parse(root / MAIN / "AndroidManifest.xml").find("application")
    require(app is not None, "missing application")
    for key, name in [("fullBackupContent", "backup_rules"), ("dataExtractionRules", "data_extraction_rules")]:
        require(app.get(NS + key) == "@xml/" + name, f"manifest: check {key}")
    providers = [p for p in app.findall("provider") if p.get(NS + "name") == "androidx.core.content.FileProvider"]
    require(len(providers) == 1, "expected a single FileProvider")
    provider = providers[0]
    for k, v in {"exported": "false", "grantUriPermissions": "true",
                 "authorities": "${applicationId}.fileprovider"}.items():
        require(provider.get(NS + k) == v, f"FileProvider: invalid {k}")
    require([e.get(NS + "resource") for e in provider.findall("meta-data")
             if e.get(NS + "name") == "android.support.FILE_PROVIDER_PATHS"] == ["@xml/file_paths"],
            "FileProvider must use the checked paths")
    services = {e.get(NS + "name"): e for e in app.findall("service")}
    for name, kind in {".data.mcp.LocalMcpService": "specialUse",
                       ".data.task.GenerationForegroundService": "dataSync",
                       ".data.artistlab.ArtistLabForegroundService": "dataSync"}.items():
        s = services.get(name)
        require(s is not None and s.get(NS + "exported") == "false"
                and s.get(NS + "foregroundServiceType") == kind
                and s.get(NS + "stopWithTask", "false") == "false", f"foreground service: {name}")
    exclusions = {("sharedpref", name + ".xml") for name in [*STORES.values(), "pocketnai_secure"]}
    exclusions.add(("file", "mcp-jobs/"))
    legacy = ET.parse(root / XML / "backup_rules.xml").getroot()
    modern = ET.parse(root / XML / "data_extraction_rules.xml").getroot()
    require(legacy.tag == "full-backup-content" and modern.tag == "data-extraction-rules", "invalid backup roots")
    for tag in ("cloud-backup", "device-transfer"):
        require(len(modern.findall(tag)) == 1, f"missing or duplicate {tag}")
    for node in [legacy, *modern]:
        missing = exclusions - {(e.get("domain"), e.get("path")) for e in node.findall("exclude")}
        require(not missing, f"{node.tag}: missing backup exclusions {sorted(missing)}")


LEX = re.compile(r'""".*?"""|"(?:\\.|[^"\\])*"|/\*.*?\*/|//[^\n]*', re.S)


def source(path: Path):
    return LEX.sub(lambda m: " " if m[0].startswith("/") else m[0], path.read_text(encoding="utf-8"))


def database(root: Path):
    db = source(root / CODE / "data/local/PocketNaiDatabase.kt")
    version = re.search(r"@Database\s*\(.*?\bversion\s*=\s*(\d+)", db, re.S)
    require(version, "missing Room version")
    latest = int(version[1])
    schema = root / "app/schemas/net.pocketnai.data.local.PocketNaiDatabase"
    require(latest == max(int(f.stem) for f in schema.glob("*.json")), "Room version differs from latest schema")
    registrations = re.findall(r"\.addMigrations\s*\(([^)]*)\)", db)
    names = set(re.findall(r"\bMIGRATION_\d+_\d+\b", " ".join(registrations)))
    for i in range(1, latest + 1):
        exported = json.loads((schema / f"{i}.json").read_text(encoding="utf-8"))["database"]
        require(exported["version"] == i and any(t["tableName"] == "generations" for t in exported["entities"]),
                f"schema {i}: incompatible generation history")
        if i < latest:
            name = f"MIGRATION_{i}_{i+1}"
            signature = rf"\bval\s+{name}\b[^=]*=\s*object\s*:\s*Migration\(\s*{i}\s*,\s*{i+1}\s*\)"
            require(name in names and re.search(signature, db), f"missing explicit registered {name}")


def kotlin(root: Path):
    directory = root / CODE
    constructors = []
    for p in directory.rglob("*"):
        if p.suffix not in (".kt", ".java"):
            continue
        text = source(p)
        path = p.relative_to(directory)
        if path.name != "GenerateViewModel.kt":
            constructors.extend([path.as_posix()] * len(re.findall(r"\bGenerateViewModel\s*\(", text)))
        if path.parts[0] in ("domain", "core"):
            require(not re.search(r"\b(?:android|androidx)\s*\.", text), f"{path}: Android dependency in pure layer")
        for pattern in (r"\bHttpLoggingInterceptor\b", r"\bfallbackToDestructiveMigration\w*\b",
                        r"\bretryOnConnectionFailure\s*\(\s*true\s*\)",
                        r"\bDROP\s+TABLE\s+(?:IF\s+EXISTS\s+)?[^\w]*generations\b",
                        r"\bALTER\s+TABLE\s+[^\w]*generations[^\w]+RENAME\s+TO\b"):
            require(not re.search(pattern, text, re.I), f"{path}: forbidden {pattern}")
    require(constructors == ["di/AppContainer.kt"], "one process-owned GenerateViewModel required")
    container = source(directory / "di/AppContainer.kt")
    require(re.search(r"GitHubReleaseApi\([^)]*client\s*=\s*httpClient\b", container)
            and re.search(r"UpdateDownloader\(\s*application,\s*httpClient\s*\)", container),
            "updates must use the base client without generation proxy settings")
    pairing = source(directory / "ui/settings/LocalMcpScreen.kt")
    require(re.search(r"putBoolean\(\s*ClipDescription\.EXTRA_IS_SENSITIVE\s*,\s*true\s*\)", pairing),
            "MCP pairing clipboard must be marked sensitive")
    credentials = source(directory / "data/security/CredentialStore.kt")
    for key, value in {"KEY_ALIAS": "pocketnai_token_key", "PREFS_NAME": "pocketnai_secure",
                       "KEY_IV": "token_iv", "KEY_CIPHERTEXT": "token_ciphertext",
                       "TRANSFORMATION": "AES/GCM/NoPadding"}.items():
        require(re.search(rf'\bconst\s+val\s+{key}\s*=\s*"{value}"', credentials), f"credential compatibility: {key}")
    for file, store in STORES.items():
        require(re.search(rf'getSharedPreferences\(\s*"{store}"\s*,', source(directory / "data" / file)),
                f"{file}: update backup exclusions and provide a migration")
    server = source(directory / "data/mcp/LocalMcpServer.kt")
    require(re.search(r'NanoHTTPD\s*\(\s*"127\.0\.0\.1"\s*,', server), "MCP must bind to loopback")
    for file in ("di/AppContainer.kt", "data/openai/OpenAiImageApi.kt", "data/chat/OpenAiCompatibleChatClient.kt",
                 "data/chat/WebSearchClient.kt"):
        require(re.search(r'retryOnConnectionFailure\s*\(\s*false\s*\)', source(directory / file)),
                f"{file}: missing explicit no-retry policy")
    logger = source(directory / "data/network/RedactingHttpLogger.kt")
    require(not re.search(r"\b(?:body|headers?|peekBody|query|encodedQuery)\b", logger), "sensitive HTTP logger access")


def assets(root: Path):
    directory = root / MAIN / "assets"
    chat = directory / "chat"
    for name in ("soul.md", "tools.md"):
        require((chat / name).read_text(encoding="utf-8").strip(), f"empty chat asset: {name}")
    specs = source(root / CODE / "domain/chat/ChatSkills.kt")
    ids = re.findall(r'BuiltInSpec\(\s*id\s*=\s*"([^"]+)"', specs)
    skills = list((chat / "skills").glob("*.md"))
    require(ids and sorted(ids) == sorted(p.stem for p in skills), "built-in skill IDs differ from packaged files")
    for path in skills:
        require(path.read_text(encoding="utf-8").strip(), f"empty skill: {path.name}")

    lab = directory / "artist-lab"
    index = json.loads((lab / "source.json").read_text(encoding="utf-8"))
    review = root / "scripts/artist-lab"
    for path, digest in [(lab / "artists.txt", index["pool_sha256"]),
                         (review / "curated-artists.json", index["review_sha256"]),
                         (lab / "previews.json", index["previews_sha256"]),
                         (review / "live-expansion.json", index["live_expansion"]["sha256"])]:
        require(hashlib.sha256(path.read_bytes()).hexdigest() == digest, f"{path}: stale artist index")
    tags = (lab / "artists.txt").read_text(encoding="utf-8").splitlines()
    require(len(set(tags)) == len(tags) == index["count"], "duplicate artist or stale count")
    previews = json.loads((lab / "previews.json").read_text(encoding="utf-8"))
    require([row["tag"] for row in previews] == tags and all(row["previews"] for row in previews),
            "artist list and preview catalog differ")
    images = [item["asset"] for row in previews for item in row["previews"]]
    folder = lab / "previews"
    require(len(set(images)) == len(images) == index["preview_images"] and
            set(images) == {p.name for p in folder.iterdir()}, "missing, duplicate or orphaned preview")
    for name in images:
        require(re.fullmatch(r"[a-f0-9]{16}-[01]\.(?:jpg|webp)", name) and
                extension((folder / name).read_bytes()) == Path(name).suffix, f"invalid preview: {name}")


def delivery(root: Path):
    props = (root / "gradle.properties").read_text(encoding="utf-8")
    keep = re.findall(r"(?m)^\s*android\.injected\.androidTest\.leaveApksInstalledAfterRun\s*[=:]\s*(\S+)", props)
    require(keep == ["true"], "device tests must leave the app and data installed")
    build = source(root / "app/build.gradle.kts")
    for key, value in {"NOVELAI_API_BASE_URL": "https://image.novelai.net", "UPDATE_REPO": "Alahjarko/PocketNAI"}.items():
        require(f'"{key}", "\\"{value}\\""' in build, f"unexpected {key}")
    if (root / ".git").exists():
        files = subprocess.check_output(["git", "ls-files", "-z"], cwd=root).decode().split("\0")
        private = r"(?i)(?:^|/)(?:persistent-api-token\.txt|local\.properties|proxies\.txt|[^/]*\.(?:jks|keystore|token|secret))$"
        for path in files:
            require(not re.search(private, path), f"private configuration tracked: {path}")


if __name__ == "__main__":
    try:
        for check in (delivery, android, database, kotlin, assets):
            check(ROOT)
    except (OSError, ET.ParseError, ValueError, LookupError) as error:
        sys.exit(f"Contract failed: {error}")
    print("Delivery, Android, Room, Kotlin and packaged asset contracts passed")
