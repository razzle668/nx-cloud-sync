#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

ARCHIVE_DIR="${REPO_ROOT}/build/ios"
ARCHIVE_PATH="${ARCHIVE_DIR}/nx-cloud-sync.xcarchive"
PAYLOAD_ROOT="${ARCHIVE_DIR}/ipa-staging"
DIST_DIR="${REPO_ROOT}/dist"
IPA_PATH="${DIST_DIR}/nx-cloud-sync-unsigned.ipa"
APP_NAME="nx-cloud-sync.app"

if [[ "$(uname -s)" != "Darwin" ]] || ! command -v xcodebuild >/dev/null 2>&1; then
    echo "Error: scripts/build_ios_ipa.sh requires macOS with Xcode (xcodebuild) installed." >&2
    exit 1
fi

cd "${REPO_ROOT}"

echo "==> [1/4] Building :shared:linkReleaseFrameworkIosArm64..."
./gradlew -Dorg.gradle.jvmargs="-Xmx10g -XX:MaxMetaspaceSize=1g" -Dkotlin.daemon.jvmargs="-Xmx10g" :shared:linkReleaseFrameworkIosArm64 \
    --no-daemon \
    --max-workers=2 \
    -Dorg.gradle.jvmargs="-Xmx1536m -Dfile.encoding=UTF-8"

echo "==> [2/4] Archiving iosApp (unsigned)..."
rm -rf "${ARCHIVE_PATH}" "${PAYLOAD_ROOT}"
mkdir -p "${ARCHIVE_DIR}" "${DIST_DIR}"

xcodebuild archive \
    -project "${REPO_ROOT}/iosApp/iosApp.xcodeproj" \
    -scheme "iosApp" \
    -configuration "Release" \
    -sdk "iphoneos" \
    -destination "generic/platform=iOS" \
    -archivePath "${ARCHIVE_PATH}" \
    CODE_SIGNING_ALLOWED=NO \
    CODE_SIGNING_REQUIRED=NO \
    CODE_SIGN_IDENTITY="" \
    ENABLE_BITCODE=NO

APP_SRC="${ARCHIVE_PATH}/Products/Applications/${APP_NAME}"
if [[ ! -d "${APP_SRC}" ]]; then
    echo "Error: Expected app bundle not found at ${APP_SRC}" >&2
    exit 1
fi

echo "==> [3/4] Staging Payload/${APP_NAME}..."
mkdir -p "${PAYLOAD_ROOT}/Payload"
cp -R "${APP_SRC}" "${PAYLOAD_ROOT}/Payload/${APP_NAME}"

# Embed any bundled Libretro .framework cores from iosApp/Frameworks/
if compgen -G "${REPO_ROOT}/iosApp/Frameworks/*.framework" >/dev/null 2>&1; then
    mkdir -p "${PAYLOAD_ROOT}/Payload/${APP_NAME}/Frameworks"
    for fw in "${REPO_ROOT}/iosApp/Frameworks/"*.framework; do
        cp -R "${fw}" "${PAYLOAD_ROOT}/Payload/${APP_NAME}/Frameworks/"
    done
fi

echo "==> [4/4] Packaging ${IPA_PATH}..."
rm -f "${IPA_PATH}"
(
    cd "${PAYLOAD_ROOT}"
    zip -qr "${IPA_PATH}" "Payload"
)

echo "Done: ${IPA_PATH}"
