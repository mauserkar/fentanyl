#!/usr/bin/env bash
set -euo pipefail

IMAGE_NAME="fentalyl-builder"
GRADLE_CACHE_VOLUME="fentalyl-gradle-cache"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

MODE="debug"
REBUILD=false

usage() {
  cat <<'EOF'
Usage: build-tools/build-apk.sh [OPTIONS]

Build or test the Fentanyl application inside a reproducible JDK 17 + Android SDK
container (no local Android SDK or NDK required).

Options:
  --debug     Build debug APK via ./gradlew assembleDebug (default)
  --release   Build release APK via ./gradlew assembleRelease
  --test      Run JVM unit tests via ./gradlew testDebugUnitTest
  --rebuild   Force rebuilding the fentalyl-builder container image
  --help, -h  Show this help message and exit
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --debug)
      MODE="debug"
      shift
      ;;
    --release)
      MODE="release"
      shift
      ;;
    --test)
      MODE="test"
      shift
      ;;
    --rebuild)
      REBUILD=true
      shift
      ;;
    --help|-h)
      usage
      exit 0
      ;;
    *)
      echo "Error: unknown option '$1'" >&2
      usage >&2
      exit 2
      ;;
  esac
done

CONTAINER_ENGINE="${CONTAINER_ENGINE:-}"
if [[ -z "${CONTAINER_ENGINE}" ]]; then
  if command -v docker >/dev/null 2>&1; then
    CONTAINER_ENGINE="docker"
  elif command -v podman >/dev/null 2>&1; then
    CONTAINER_ENGINE="podman"
  else
    echo "Error: neither docker nor podman was found in PATH." >&2
    exit 1
  fi
fi

if [[ "${REBUILD}" == true ]] || ! "${CONTAINER_ENGINE}" image inspect "${IMAGE_NAME}" >/dev/null 2>&1; then
  echo "Building container image '${IMAGE_NAME}' from ${SCRIPT_DIR}/Dockerfile..."
  "${CONTAINER_ENGINE}" build -t "${IMAGE_NAME}" "${SCRIPT_DIR}"
fi

case "${MODE}" in
  debug)
    GRADLE_TASK="assembleDebug"
    APK_DIR="${REPO_ROOT}/app/build/outputs/apk/debug"
    ;;
  release)
    GRADLE_TASK="assembleRelease"
    APK_DIR="${REPO_ROOT}/app/build/outputs/apk/release"
    ;;
  test)
    GRADLE_TASK="testDebugUnitTest"
    APK_DIR=""
    ;;
esac

echo "Running './gradlew ${GRADLE_TASK} --no-daemon' in container '${IMAGE_NAME}'..."
set +e
"${CONTAINER_ENGINE}" run --rm \
  --user "$(id -u):$(id -g)" \
  -e HOME=/tmp \
  -e GRADLE_USER_HOME=/tmp/gradle-cache \
  -v "${REPO_ROOT}:/workspace" \
  -v "${GRADLE_CACHE_VOLUME}:/tmp/gradle-cache" \
  -w /workspace \
  "${IMAGE_NAME}" \
  bash -c 'if [ ! -f gradle/wrapper/gradle-wrapper.jar ]; then gradle wrapper --gradle-version 8.9 --no-daemon; fi && ./gradlew "$1" --no-daemon' _ "${GRADLE_TASK}"
GRADLE_EXIT=$?
set -e

if [[ "${GRADLE_EXIT}" -ne 0 ]]; then
  echo "Build failed with exit code ${GRADLE_EXIT}." >&2
  exit "${GRADLE_EXIT}"
fi

if [[ -n "${APK_DIR}" ]]; then
  if compgen -G "${APK_DIR}/*.apk" >/dev/null; then
    echo "Generated APK(s):"
    for apk in "${APK_DIR}"/*.apk; do
      echo "  ${apk}"
    done
  else
    echo "Warning: Gradle succeeded but no .apk found in ${APK_DIR}." >&2
  fi
else
  echo "Unit tests passed."
fi

exit 0
