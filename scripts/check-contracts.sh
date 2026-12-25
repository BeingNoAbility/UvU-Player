#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

SKIP_GRADLE="false"
SCHEMA_ONLY="false"
for arg in "$@"; do
    case "$arg" in
        --skip-gradle) SKIP_GRADLE="true" ;;
        --schema-only) SCHEMA_ONLY="true" ;;
        -h|--help)
            echo "Usage: $0 [--schema-only] [--skip-gradle]"
            echo "  Validates spec/schemas/*.json (Draft 2020-12), spec/fixtures/*.json (zero orphans),"
            echo "  and live canonical Android projections. Module boundary & SPI checks live in tools/arch-guard (UG-05/UG-06)."
            exit 0
            ;;
        *)
            echo "Unknown option: $arg" >&2
            exit 2
            ;;
    esac
done

ensure_toolchain() {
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
}

echo "[1/3] Checking spec/schemas (Draft 2020-12) and zero orphan fixtures..."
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

if [[ "$SCHEMA_ONLY" == "true" ]]; then
    echo "Schema & orphan-fixture checks PASSED (--schema-only)!"
    exit 0
fi

if [[ "$SKIP_GRADLE" == "false" ]]; then
    ensure_toolchain
    echo "[2/3] Running arch-guard boundary rules (UG-05/UG-06) & Kotlin canonical projection tests..."
    ./gradlew -p tools/arch-guard verifyRepo -ParchGuard.rules=UG-05,UG-06 --console=plain
    ./gradlew \
        :player-core-spi:testDebugUnitTest \
        :ext-source-spi:test \
        :ext-danmaku:testDebugUnitTest \
        :ext-comment:testDebugUnitTest \
        :source-dandanplay:test \
        :source-bangumi:test \
        --console=plain
else
    echo "[2/3] Skipping Gradle test run (--skip-gradle); using existing canonical projection outputs..."
fi

echo "[3/3] Validating live Android canonical projections against spec/schemas/*.json..."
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

echo "Spec schema, golden fixture & canonical projection checks PASSED!"
