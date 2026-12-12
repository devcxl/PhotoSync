#!/usr/bin/env bash
#
# Host-side packaging gate for the debug-only libgphoto2 driver package.
#
#   verify-packaging.sh debug   <app-debug.apk>
#   verify-packaging.sh release <app-release.apk>
#
# For debug it proves that each ABI carries exactly the seven approved modules and that the
# packaged bytes are identical to the independently built files (so a module can be rebuilt and
# substituted without touching app code). For release it proves that no libgphoto2 entry at all
# is present.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JNI_ROOT="${ROOT}/src/main/jniLibs"

fail() {
    echo "error: $*" >&2
    exit 1
}

usage() {
    echo "usage: $0 debug|release <apk>" >&2
    exit 2
}

[ "$#" -eq 2 ] || usage
MODE="$1"
APK="$2"
[ -f "${APK}" ] || fail "APK not found: ${APK}"
command -v unzip >/dev/null 2>&1 || fail "missing host tool: unzip"
command -v sha256sum >/dev/null 2>&1 || fail "missing host tool: sha256sum"

CORE_MODULES=(
    "libgphoto2.so"
    "libgphoto2_port.so"
    "libltdl.so"
    "libusb-1.0.so"
    "libgphoto2_driver_probe.so"
)
DRIVER_MODULES=(
    "libgphoto2_camlib_ptp2.so"
    "libgphoto2_iolib_usb1.so"
)
ABIS=("arm64-v8a" "armeabi-v7a")

entries="$(unzip -Z1 "${APK}")"

check_release() {
    local leaked
    leaked="$(printf '%s\n' "${entries}" | grep -E '(^|/)libgphoto2' || true)"
    if [ -n "${leaked}" ]; then
        fail "release APK contains libgphoto2 entries:\n${leaked}"
    fi
    if printf '%s\n' "${entries}" | grep -Eq '/libusb-1\.0\.so$'; then
        fail "release APK unexpectedly contains libusb-1.0.so"
    fi
    echo "release APK has no libgphoto2 or libusb-1.0 entries: OK"
}

sha_of_entry() {
    unzip -p "${APK}" "$1" | sha256sum | cut -d' ' -f1
}

check_debug() {
    local abi module entry expected actual count
    for abi in "${ABIS[@]}"; do
        count=0
        for module in "${CORE_MODULES[@]}" "${DRIVER_MODULES[@]}"; do
            entry="lib/${abi}/${module}"
            if ! printf '%s\n' "${entries}" | grep -qx "${entry}"; then
                fail "missing APK entry ${entry}"
            fi
            expected="$(sha256sum "${JNI_ROOT}/${abi}/${module}" | cut -d' ' -f1)"
            actual="$(sha_of_entry "${entry}")"
            [ "${actual}" = "${expected}" ] \
                || fail "${entry} bytes differ from the independently built module"
            count=$((count + 1))
        done
        [ "${count}" -eq 7 ] || fail "${abi}: expected 7 modules, checked ${count}"

        local extra
        extra="$(printf '%s\n' "${entries}" \
            | grep -E "^lib/${abi}/(libgphoto2_camlib_|libgphoto2_iolib_)" \
            | sed "s#^lib/${abi}/##" \
            | grep -v -x -F -e "${DRIVER_MODULES[0]}" -e "${DRIVER_MODULES[1]}" || true)"
        if [ -n "${extra}" ]; then
            fail "${abi}: unexpected driver modules in APK:\n${extra}"
        fi
        echo "${abi}: 7 approved modules packaged, bytes match: OK"
    done
}

case "${MODE}" in
    debug) check_debug ;;
    release) check_release ;;
    *) usage ;;
esac
