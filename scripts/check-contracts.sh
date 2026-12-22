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
            echo "  Validates spec/schemas/*.json, spec/fixtures/*.json (zero orphans), and Android canonical SPI/settings projections."
            exit 0
            ;;
        *)
            echo "Unknown option: $arg" >&2
            exit 2
            ;;
    esac
done

echo "[1/3] Checking spec/schemas, python3-jsonschema availability, and zero orphan fixtures..."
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

kt_parity = open(
    "plugin-anime-core/src/test/kotlin/io/github/beingnoability/uvuplayer/spec/GoldenFixtureParityTest.kt",
    encoding="utf-8",
).read()

for ff in fixtures:
    with open(ff, "r", encoding="utf-8") as fh:
        json.load(fh)
    name = os.path.basename(ff)
    assert name in kt_parity, f"Orphan fixture {ff}: not referenced in GoldenFixtureParityTest.kt"
    print("  OK fixture (Kotlin regression consumed):", ff)
PY

if [[ "$SKIP_GRADLE" == "false" ]]; then
    echo "[2/3] Running Kotlin core fixture & Android plugin canonical projection tests..."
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
    ./gradlew --no-daemon :plugin-anime-core:test :plugin-anime:testDebugUnitTest --console=plain
else
    echo "[2/3] Skipping Gradle test run (--skip-gradle); using existing canonical projection outputs..."
fi

echo "[3/3] Validating live Android canonical projections against spec/schemas/*.json..."
python3 - <<'PY'
import json, os, jsonschema

android_settings_path = "plugin-anime/build/spec-parity/canonical-settings-android.json"
android_spi_path = "plugin-anime/build/spec-parity/canonical-spi-android.json"
android_anime_path = "plugin-anime/build/spec-parity/canonical-anime-plugin-android.json"

assert os.path.isfile(android_settings_path), f"Missing {android_settings_path}; run without --skip-gradle first"
assert os.path.isfile(android_spi_path), f"Missing {android_spi_path}; run without --skip-gradle first"
assert os.path.isfile(android_anime_path), f"Missing {android_anime_path}; run without --skip-gradle first"

settings_schema = json.load(open("spec/schemas/settings.schema.json", encoding="utf-8"))
spi_schema = json.load(open("spec/schemas/plugin-spi.schema.json", encoding="utf-8"))
anime_schema = json.load(open("spec/schemas/plugin-anime.schema.json", encoding="utf-8"))

settings_inst = json.load(open(android_settings_path, encoding="utf-8"))
jsonschema.validate(instance=settings_inst, schema=settings_schema)
print(f"  OK settings.schema.json <- Kotlin AnimePluginSettings ({android_settings_path})")

spi_inst = json.load(open(android_spi_path, encoding="utf-8"))
jsonschema.validate(instance=spi_inst, schema=spi_schema)
print(f"  OK plugin-spi.schema.json <- Kotlin live SPI v1 projection ({android_spi_path})")

anime_inst = json.load(open(android_anime_path, encoding="utf-8"))
jsonschema.validate(instance=anime_inst, schema=anime_schema)
print(f"  OK plugin-anime.schema.json <- Kotlin anime domain projection ({android_anime_path})")
PY

echo "Android contract & golden fixture checks PASSED!"
