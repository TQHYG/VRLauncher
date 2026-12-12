#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CARDBOARD_TAG="${CARDBOARD_TAG:-v1.36.0}"
CARDBOARD_DIR="${ROOT_DIR}/third_party/cardboard"
AAR_OUT="${ROOT_DIR}/app/libs/cardboard-sdk.aar"
CPP_CARDBOARD_DIR="${ROOT_DIR}/app/src/main/cpp/cardboard"

echo "==> Preparing Google Cardboard OSS SDK (${CARDBOARD_TAG})"

if [ ! -d "${CARDBOARD_DIR}/.git" ]; then
  mkdir -p "$(dirname "${CARDBOARD_DIR}")"
  git clone --depth 1 --branch "${CARDBOARD_TAG}" https://github.com/googlevr/cardboard.git "${CARDBOARD_DIR}"
fi

pushd "${CARDBOARD_DIR}" >/dev/null
chmod +x ./gradlew
./gradlew :sdk:assembleRelease --no-daemon
popd >/dev/null

AAR_BUILT="${CARDBOARD_DIR}/sdk/build/outputs/aar/sdk-release.aar"
if [ ! -f "${AAR_BUILT}" ]; then
  echo "ERROR: Cardboard SDK AAR not found at ${AAR_BUILT}" >&2
  exit 1
fi

mkdir -p "${ROOT_DIR}/app/libs"
cp -f "${AAR_BUILT}" "${AAR_OUT}"

rm -rf "${CPP_CARDBOARD_DIR}"
mkdir -p "${CPP_CARDBOARD_DIR}"
cp -f "${CARDBOARD_DIR}/sdk/include/cardboard.h" "${CPP_CARDBOARD_DIR}/cardboard.h"
unzip -o "${AAR_OUT}" "jni/*/libGfxPluginCardboard.so" -d "${CPP_CARDBOARD_DIR}" >/dev/null

echo "==> Cardboard OSS SDK ready:"
echo "    AAR:    ${AAR_OUT}"
echo "    Header: ${CPP_CARDBOARD_DIR}/cardboard.h"
find "${CPP_CARDBOARD_DIR}/jni" -name "libGfxPluginCardboard.so"
