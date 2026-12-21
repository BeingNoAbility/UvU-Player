#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

TMP_PARITY_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_PARITY_DIR"' EXIT

echo "[1/6] Checking desktop-mpv-plugin tracked files contain zero compiled binaries..."
python3 - <<'PY'
import os, subprocess

tracked = subprocess.check_output(["git", "ls-files", "-z", "desktop-mpv-plugin"], text=False).split(b"\x00")
bad = []
for raw_path in tracked:
    if not raw_path:
        continue
    path = raw_path.decode("utf-8")
    if not os.path.isfile(path):
        continue
    if path.endswith((".exe", ".dll", ".so", ".dylib", ".bin", ".a", ".o", ".zip", ".tar.gz")):
        bad.append((path, "binary extension"))
        continue
    with open(path, "rb") as fh:
        head = fh.read(4)
    if head.startswith(b"\x7fELF") or head.startswith(b"MZ") or head in (b"\xcf\xfa\xed\xfe", b"\xfe\xed\xfa\xce", b"\xca\xfe\xba\xbe"):
        bad.append((path, f"binary magic {head!r}"))
assert not bad, f"Binary files must NOT be tracked in desktop-mpv-plugin: {bad}"
print(f"  OK: {len([p for p in tracked if p])} tracked files verified clean (0 binaries)")
PY

echo "[2/6] Checking spec/schemas, python3-jsonschema availability, and zero orphan fixtures..."
python3 - <<'PY'
import glob, json, os, sys

try:
    import jsonschema
except ImportError as exc:
    print(
        "ERROR: Python package 'jsonschema' is required for spec parity validation.\n"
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

kt_parity = open("plugin-anime-core/src/test/kotlin/io/github/beingnoability/uvuplayer/spec/GoldenFixtureParityTest.kt", encoding="utf-8").read()
go_parity = open("desktop-mpv-plugin/daemon/parity_test.go", encoding="utf-8").read()

for ff in fixtures:
    with open(ff, "r", encoding="utf-8") as fh:
        json.load(fh)
    name = os.path.basename(ff)
    assert name in kt_parity, f"Orphan fixture {ff}: not referenced in GoldenFixtureParityTest.kt"
    assert name in go_parity, f"Orphan fixture {ff}: not referenced in desktop-mpv-plugin/daemon/parity_test.go"
    print("  OK fixture (Kotlin + Go consumed):", ff)
PY

echo "[3/6] Running Kotlin core parity & Android plugin canonical projection tests..."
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

echo "[4/6] Validating live Go & Kotlin canonical projections against spec/schemas/*.json..."
(
    cd desktop-mpv-plugin/daemon
    go run . --dump-canonical-settings > "$TMP_PARITY_DIR/canonical-settings-go.json"
)
python3 - "$TMP_PARITY_DIR/canonical-settings-go.json" <<'PY'
import json, sys, jsonschema

go_settings_path = sys.argv[1]
android_settings_path = "plugin-anime/build/spec-parity/canonical-settings-android.json"
android_spi_path = "plugin-anime/build/spec-parity/canonical-spi-android.json"

settings_schema = json.load(open("spec/schemas/settings.schema.json", encoding="utf-8"))
spi_schema = json.load(open("spec/schemas/plugin-spi.schema.json", encoding="utf-8"))

for label, path in [("Go default config", go_settings_path), ("Kotlin AnimePluginSettings", android_settings_path)]:
    inst = json.load(open(path, encoding="utf-8"))
    jsonschema.validate(instance=inst, schema=settings_schema)
    print(f"  OK settings.schema.json <- {label} ({path})")

spi_inst = json.load(open(android_spi_path, encoding="utf-8"))
jsonschema.validate(instance=spi_inst, schema=spi_schema)
print(f"  OK plugin-spi.schema.json <- Kotlin live SPI projection ({android_spi_path})")
PY

echo "[5/6] Running Desktop Go daemon parity & IPC engine tests (go test -count=1 -race ./...)..."
(
    cd desktop-mpv-plugin/daemon
    go vet ./...
    go test -count=1 -v -race ./...
)

echo "[6/6] Running cross-platform Go vet & test compilation checks (windows/amd64 & darwin/arm64)..."
(
    cd desktop-mpv-plugin/daemon
    GOOS=windows GOARCH=amd64 go vet ./...
    GOOS=windows GOARCH=amd64 go test -c -o "$TMP_PARITY_DIR/daemon_windows_test.exe" .
    GOOS=darwin GOARCH=arm64 go vet ./...
    GOOS=darwin GOARCH=arm64 go test -c -o "$TMP_PARITY_DIR/daemon_darwin_test" .
)
echo "  OK cross-OS Go compile checks (windows/amd64, darwin/arm64)"

echo "Parity checks PASSED across Kotlin, Go, JSON Schemas, and cross-OS builds!"
