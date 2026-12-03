#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
FRAMEWORKS_DIR="${REPO_ROOT}/iosApp/Frameworks"
BASE_URL="https://buildbot.libretro.com/nightly/apple/ios-arm64/latest"

# Curated iOS arm64 Libretro cores (NES, SNES, PS1, N64, PS2)
CORES=(
    "fceumm"
    "snes9x"
    "pcsx_rearmed"
    "mupen64plus_next"
    "play"
)

mkdir -p "${FRAMEWORKS_DIR}"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "${TMP_DIR}"' EXIT

for core in "${CORES[@]}"; do
    fw_name="${core}_libretro_ios.framework"
    bin_name="${core}_libretro_ios"
    fw_dir="${FRAMEWORKS_DIR}/${fw_name}"
    zip_path="${TMP_DIR}/${bin_name}.dylib.zip"
    url="${BASE_URL}/${bin_name}.dylib.zip"

    echo "==> Fetching ${core} (${url})..."
    curl -fsSL -o "${zip_path}" "${url}"

    rm -rf "${TMP_DIR}/unzip"
    mkdir -p "${TMP_DIR}/unzip"
    unzip -qo "${zip_path}" -d "${TMP_DIR}/unzip"

    dylib_path="$(find "${TMP_DIR}/unzip" -maxdepth 2 -name "*.dylib" | head -n 1)"
    if [[ -z "${dylib_path}" || ! -f "${dylib_path}" ]]; then
        echo "Error: no .dylib found inside ${zip_path}" >&2
        exit 1
    fi

    rm -rf "${fw_dir}"
    mkdir -p "${fw_dir}"
    cp "${dylib_path}" "${fw_dir}/${bin_name}"
    chmod 755 "${fw_dir}/${bin_name}"

    if command -v install_name_tool >/dev/null 2>&1; then
        install_name_tool -id "@rpath/${fw_name}/${bin_name}" "${fw_dir}/${bin_name}" || true
    fi

    bundle_id="com.nxredux.mobile.core.${core//_/-}"
    cat > "${fw_dir}/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleDevelopmentRegion</key>
    <string>en</string>
    <key>CFBundleExecutable</key>
    <string>${bin_name}</string>
    <key>CFBundleIdentifier</key>
    <string>${bundle_id}</string>
    <key>CFBundleInfoDictionaryVersion</key>
    <string>6.0</string>
    <key>CFBundleName</key>
    <string>${bin_name}</string>
    <key>CFBundlePackageType</key>
    <string>FMWK</string>
    <key>CFBundleShortVersionString</key>
    <string>1.0</string>
    <key>CFBundleVersion</key>
    <string>1</string>
    <key>MinimumOSVersion</key>
    <string>15.0</string>
</dict>
</plist>
EOF
done

echo "Done: bundled ${#CORES[@]} iOS Libretro frameworks in ${FRAMEWORKS_DIR}"
