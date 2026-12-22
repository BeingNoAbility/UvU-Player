#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

SKIP_GRADLE="false"
for arg in "$@"; do
    case "$arg" in
        --skip-gradle) SKIP_GRADLE="true" ;;
        -h|--help)
            echo "Usage: $0 [--skip-gradle]"
            echo "  Validates 9-module zero-coupling boundaries, spec/schemas/*.json, spec/fixtures/*.json (zero orphans), and canonical projections."
            exit 0
            ;;
        *)
            echo "Unknown option: $arg" >&2
            exit 2
            ;;
    esac
done

echo "[1/4] Checking 9-module compile-time zero-coupling boundaries..."
python3 - <<'PY'
import glob, os, re, sys

def read_text(path):
    with open(path, "r", encoding="utf-8") as fh:
        return fh.read()

def scan_files(root_dir):
    out = []
    for base, dirs, files in os.walk(root_dir):
        dirs[:] = [d for d in dirs if d != "build"]
        for f in files:
            if f.endswith((".kt", ".java", ".xml", ".kts", ".pro")):
                out.append(os.path.join(base, f))
    return out

errors = []

# 0. Legacy monolith directories MUST NOT exist
for legacy in ("plugin-anime-core", "plugin-anime"):
    if os.path.exists(legacy):
        errors.append(f"Legacy monolith directory still exists: {legacy}")

# 1. Core modules MUST NOT depend on any :ext-* or :source-* module
for core_mod in ("player-core-spi", "player-core-ui-kit", "player-core"):
    gradle_txt = read_text(f"{core_mod}/build.gradle.kts")
    for forbidden in (":ext-", ":source-", ":plugin-anime"):
        if forbidden in gradle_txt:
            errors.append(f"{core_mod}/build.gradle.kts must not depend on {forbidden}")

# 2. :ext-source-spi MUST be pure JVM and platform-agnostic (zero Android, Compose, ktor-okhttp, dandanplay, bangumi)
spi_gradle = read_text("ext-source-spi/build.gradle.kts")
for forbidden in ("android", "compose", "ktor.okhttp", "dandanplay", "bangumi"):
    if forbidden in spi_gradle.lower():
        errors.append(f"ext-source-spi/build.gradle.kts must not reference '{forbidden}'")
for path in scan_files("ext-source-spi/src/main"):
    txt = read_text(path)
    for pat in (
        r"\bdandanplay\b",
        r"\bBangumi[A-Z_]",
        r"bgm\.tv",
        r"source\.bangumi",
        r"source\.dandanplay",
        r"\bandroid\.",
        r"\bandroidx\.",
        r"ktor\.client\.engine\.okhttp",
    ):
        if re.search(pat, txt):
            errors.append(f"{path} violates :ext-source-spi purity (matched {pat})")

# 3. :ext-danmaku & :ext-comment MUST NOT depend on :source-* or each other, and src/main has ZERO dandanplay/bangumi symbols
for host_mod, sibling in (("ext-danmaku", ":ext-comment"), ("ext-comment", ":ext-danmaku")):
    g = read_text(f"{host_mod}/build.gradle.kts")
    for forbidden in (":source-", sibling, ":plugin-anime"):
        if forbidden in g:
            errors.append(f"{host_mod}/build.gradle.kts must not depend on {forbidden}")
    for path in scan_files(f"{host_mod}/src/main"):
        txt = read_text(path)
        for pat in (r"dandanplay", r"bangumi"):
            if re.search(pat, txt, re.IGNORECASE):
                errors.append(f"{path} violates zero-coupling boundary (matched '{pat}')")

# 4. :source-dandanplay & :source-bangumi MUST be pure JVM without production ktor-okhttp or Android plugins
for src_mod in ("source-dandanplay", "source-bangumi"):
    g = read_text(f"{src_mod}/build.gradle.kts")
    if "com.android" in g or "android.library" in g:
        errors.append(f"{src_mod}/build.gradle.kts must be pure JVM")
    for line in g.splitlines():
        if "implementation(" in line and "ktor.okhttp" in line and "testImplementation" not in line:
            errors.append(f"{src_mod}/build.gradle.kts must not declare production ktor.okhttp dependency")

# 5. :player-core-spi interface @Composable methods MUST NOT declare default parameter values
#    (avoids Kotlin/Compose cross-module 6-param vs 7-param virtual dispatch mismatch under R8).
for path in scan_files("player-core-spi/src/main"):
    if not path.endswith(".kt"):
        continue
    lines = read_text(path).splitlines()
    for i, line in enumerate(lines):
        if "@Composable" in line:
            sig = "\n".join(lines[i:min(i + 24, len(lines))])
            open_idx = sig.find("(")
            if open_idx < 0:
                continue
            depth = 0
            close_idx = -1
            for pos in range(open_idx, len(sig)):
                ch = sig[pos]
                if ch == "(":
                    depth += 1
                elif ch == ")":
                    depth -= 1
                    if depth == 0:
                        close_idx = pos
                        break
            param_block = sig[open_idx + 1:close_idx] if close_idx > open_idx else ""
            if "=" in param_block:
                errors.append(f"{path}:{i+1} @Composable SPI interface method must not declare default parameter values")

if errors:
    for e in errors:
        print("BOUNDARY ERROR:", e, file=sys.stderr)
    raise SystemExit(1)

print("  OK all 9-module compile-time zero-coupling boundaries verified.")
PY

echo "[2/4] Checking spec/schemas, python3-jsonschema availability, and zero orphan fixtures..."
python3 - <<'PY'
import glob, json, os, sys

try:
    import jsonschema
except ImportError as exc:
    print(
        "ERROR: Python package 'jsonschema' is required for spec contract validation.\n"
        "Install on Ubuntu/Debian via: sudo apt-get install -y python3-jsonschema\n"
        "Or via pip: python3 -m pip install jsonschema",
        file=sys.stderr,
    )
    raise SystemExit(1) from exc

schemas = sorted(glob.glob("spec/schemas/*.json"))
fixtures = sorted(glob.glob("spec/fixtures/*.json"))
assert schemas and fixtures, "Missing spec/schemas or spec/fixtures files"

for sf in schemas:
    with open(sf, "r", encoding="utf-8") as fh:
        schema_obj = json.load(fh)
    jsonschema.Draft202012Validator.check_schema(schema_obj)
    print("  OK schema:", sf)

test_files = [
    "ext-source-spi/src/test/kotlin/io/github/beingnoability/uvuplayer/ext/ExtSourceSpiGoldenAndContractTest.kt",
    "ext-danmaku/src/test/kotlin/io/github/beingnoability/uvuplayer/ext/danmaku/android/DanmakuHostAndThirdPartySourceTest.kt",
    "source-dandanplay/src/test/kotlin/io/github/beingnoability/uvuplayer/source/dandanplay/DandanplayGoldenAndSourceTest.kt",
    "source-bangumi/src/test/kotlin/io/github/beingnoability/uvuplayer/source/bangumi/BangumiGoldenAndSourceTest.kt",
]
combined_tests = "\n".join(open(p, encoding="utf-8").read() for p in test_files)

for ff in fixtures:
    with open(ff, "r", encoding="utf-8") as fh:
        json.load(fh)
    name = os.path.basename(ff)
    assert name in combined_tests, f"Orphan fixture {ff}: not referenced in any owning golden test suite"
    print("  OK fixture (Kotlin regression consumed):", ff)
PY

if [[ "$SKIP_GRADLE" == "false" ]]; then
    echo "[3/4] Running Kotlin fixture & canonical projection tests across owning modules..."
    if [[ -d "${JAVA_HOME:-}" ]]; then
        :
    elif [[ -d "$HOME/.local/jdk21" ]]; then
        export JAVA_HOME="$HOME/.local/jdk21"
    fi
    if [[ -d "${ANDROID_HOME:-}" ]]; then
        :
    elif [[ -d "/opt/android-sdk" ]]; then
        export ANDROID_HOME="/opt/android-sdk"
    fi
    if [[ -n "${JAVA_HOME:-}" ]]; then
        export PATH="$JAVA_HOME/bin:$PATH"
    fi
    ./gradlew --no-daemon \
        :player-core-spi:testDebugUnitTest \
        :ext-source-spi:test \
        :ext-danmaku:testDebugUnitTest \
        :ext-comment:testDebugUnitTest \
        :source-dandanplay:test \
        :source-bangumi:test \
        --console=plain
else
    echo "[3/4] Skipping Gradle test run (--skip-gradle); using existing canonical projection outputs..."
fi

echo "[4/4] Validating live Android canonical projections against spec/schemas/*.json..."
python3 - <<'PY'
import json, os, jsonschema

checks = [
    (
        "player-core-spi/build/spec-parity/canonical-spi-android.json",
        "spec/schemas/plugin-spi.schema.json",
        "plugin-spi.schema.json <- :player-core-spi live SPI v1 projection",
    ),
    (
        "ext-danmaku/build/spec-parity/canonical-ext-danmaku-android.json",
        "spec/schemas/ext-danmaku.schema.json",
        "ext-danmaku.schema.json <- :ext-danmaku host projection",
    ),
    (
        "ext-comment/build/spec-parity/canonical-ext-comment-android.json",
        "spec/schemas/ext-comment.schema.json",
        "ext-comment.schema.json <- :ext-comment host projection",
    ),
]

for inst_path, schema_path, label in checks:
    assert os.path.isfile(inst_path), f"Missing {inst_path}; run without --skip-gradle first"
    schema = json.load(open(schema_path, encoding="utf-8"))
    inst = json.load(open(inst_path, encoding="utf-8"))
    jsonschema.validate(instance=inst, schema=schema)
    print(f"  OK {label} ({inst_path})")
PY

echo "9-module zero-coupling, contract & golden fixture checks PASSED!"
