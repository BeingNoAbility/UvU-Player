#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

GATE="all"
while [[ $# -gt 0 ]]; do
    case "$1" in
        --gate)
            if [[ $# -lt 2 ]]; then
                echo "ERROR: --gate requires an argument (fast|full|mutation|all)" >&2
                exit 2
            fi
            GATE="$2"
            shift 2
            ;;
        -h|--help)
            echo "Usage: $0 [--gate fast|full|mutation|all]"
            echo "  fast:     tools/arch-guard (UG-01..UG-20 + self-tests) + C11 ASan/UBSan + schema-only contracts (<15s)"
            echo "  full:     9-module zero-warning unit tests + 6-module zero-warning Lint + SQLDelight + androidTest + contracts + libmpv AAR"
            echo "  mutation: 74-mutant sandboxed 100%-Kill mutation test suite"
            echo "  all:      fast -> full -> mutation (default)"
            exit 0
            ;;
        *)
            echo "Unknown option: $1" >&2
            exit 2
            ;;
    esac
done

case "$GATE" in
    fast|full|mutation|all) ;;
    *)
        echo "ERROR: Unsupported gate '$GATE' (expected fast|full|mutation|all)" >&2
        exit 2
        ;;
esac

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

GRADLE_EXTRA_ARGS=()
if [[ -n "${UVU_GRADLE_ARGS:-}" ]]; then
    # shellcheck disable=SC2206
    GRADLE_EXTRA_ARGS=(${UVU_GRADLE_ARGS})
fi

run_fast_gate() {
    echo "=== [Gate 1: FAST] arch-guard (UG-01..UG-20) + C11 ASan/UBSan + Schema Contracts ==="
    ./gradlew -p tools/arch-guard check "${GRADLE_EXTRA_ARGS[@]}" --console=plain
    ./scripts/run-c11-host-tests.sh
    ./scripts/check-contracts.sh --schema-only
    echo "=== [Gate 1: FAST] PASSED ==="
}

run_full_gate() {
    echo "=== [Gate 2: FULL] 9-Module Tests + 6-Module Zero-Warning Lint + Migrations + Contracts + libmpv ==="
    test -f tools/libdovi/arm64-v8a/libdovi.so
    test -f tools/libdovi/armeabi-v7a/libdovi.so
    ./gradlew "${GRADLE_EXTRA_ARGS[@]}" \
        :player-core-spi:testDebugUnitTest \
        :player-core-ui-kit:testDebugUnitTest \
        :ext-source-spi:test \
        :ext-danmaku:testDebugUnitTest \
        :ext-comment:testDebugUnitTest \
        :source-dandanplay:test \
        :source-bangumi:test \
        :player-core:testDebugUnitTest \
        :androidApp:testPureDebugUnitTest \
        :androidApp:testPlayDebugUnitTest \
        :androidApp:testFullDebugUnitTest \
        :player-core-spi:lintDebug \
        :player-core-ui-kit:lintDebug \
        :ext-danmaku:lintDebug \
        :ext-comment:lintDebug \
        :player-core:lintDebug \
        :androidApp:lintDebug \
        :player-core:verifySqlDelightMigration \
        :player-core:assembleDebugAndroidTest \
        :androidApp:assembleFullDebugAndroidTest \
        --console=plain
    ./scripts/check-contracts.sh --skip-gradle
    ./scripts/verify-libmpv-aar.sh
    echo "=== [Gate 2: FULL] PASSED ==="
}

run_mutation_gate() {
    echo "=== [Gate 3: MUTATION] 74-Mutant Sandboxed 100%-Kill Suite ==="
    python3 scripts/mutation_test.py
    echo "=== [Gate 3: MUTATION] PASSED ==="
}

case "$GATE" in
    fast)
        run_fast_gate
        ;;
    full)
        run_full_gate
        ;;
    mutation)
        run_mutation_gate
        ;;
    all)
        run_fast_gate
        run_full_gate
        run_mutation_gate
        ;;
esac
