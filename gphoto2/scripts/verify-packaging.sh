#!/usr/bin/env bash
#
# Host-side packaging gate for the debug-only libgphoto2 driver package.
#
#   verify-packaging.sh debug             <app-debug.apk>
#   verify-packaging.sh debug-no-drivers  <app-debug.apk>
#   verify-packaging.sh release           <app-release.apk>
#
# debug: each ABI must carry exactly the seven approved modules, with bytes identical to the
# independently built files, the expected SONAME/NEEDED graph, no non-empty RUNPATH and no host
# build path or username embedded in any module.
# debug-no-drivers / release: no libgphoto2, libusb-1.0 or libltdl entry may appear at all.
set -euo pipefail
export LC_ALL=C

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
REPO_ROOT="$(cd "${ROOT}/.." && pwd)"
JNI_ROOT="${ROOT}/src/main/jniLibs"

fail() {
    echo "error: $*" >&2
    exit 1
}

usage() {
    echo "usage: $0 debug|debug-no-drivers|release <apk>" >&2
    exit 2
}

[ "$#" -eq 2 ] || usage
MODE="$1"
APK="$2"
[ -f "${APK}" ] || fail "APK not found: ${APK}"
"${ROOT}/scripts/verify-file-api-boundary.sh"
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
EXPECTED_DRIVER_MODULES="$(printf '%s\n' "${DRIVER_MODULES[@]}" | sort)"

entries="$(unzip -Z1 "${APK}")"

check_no_drivers() {
    local leaked
    leaked="$(printf '%s\n' "${entries}" | grep -E '(^|/)(libgphoto2|libusb-1\.0|libltdl)' || true)"
    if [ -n "${leaked}" ]; then
        fail "APK unexpectedly contains driver entries:\n${leaked}"
    fi
    echo "${MODE} APK has no libgphoto2, libusb-1.0 or libltdl entries: OK"
}

resolve_readelf() {
    command -v llvm-readelf >/dev/null 2>&1 && { command -v llvm-readelf; return; }
    local ndk_version ndk sdk_dir
    ndk_version="$(sed -n -E 's/^android\.ndkVersion[[:space:]]*=[[:space:]]*([^[:space:]]+).*/\1/p' \
        "${REPO_ROOT}/gradle.properties" | head -n 1)"
    [ -n "${ndk_version}" ] || fail "android.ndkVersion is missing"
    if [ -n "${ANDROID_NDK_HOME:-}" ]; then
        ndk="${ANDROID_NDK_HOME}"
    elif [ -n "${ANDROID_NDK:-}" ]; then
        ndk="${ANDROID_NDK}"
    elif [ -n "${ANDROID_HOME:-}" ]; then
        ndk="${ANDROID_HOME}/ndk/${ndk_version}"
    elif [ -f "${REPO_ROOT}/local.properties" ]; then
        sdk_dir="$(sed -n -E 's/^sdk\.dir[[:space:]]*=[[:space:]]*(.+)$/\1/p' \
            "${REPO_ROOT}/local.properties" | head -n 1)"
        ndk="${sdk_dir}/ndk/${ndk_version}"
    else
        ndk="${HOME}/Android/Sdk/ndk/${ndk_version}"
    fi
    printf '%s\n' "${ndk}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"
}

sha_of_entry() {
    unzip -p "${APK}" "$1" | sha256sum | cut -d' ' -f1
}

expected_needed() {
    case "$1" in
        libgphoto2.so) printf '%s' "libc.so libdl.so libgphoto2_port.so libltdl.so libm.so" ;;
        libgphoto2_port.so) printf '%s' "libc.so libdl.so libltdl.so" ;;
        libltdl.so|libusb-1.0.so) printf '%s' "libc.so libdl.so" ;;
        libgphoto2_camlib_ptp2.so) printf '%s' "libc.so libdl.so libgphoto2.so libgphoto2_port.so libltdl.so libm.so" ;;
        libgphoto2_iolib_usb1.so) printf '%s' "libc.so libdl.so libgphoto2_port.so libltdl.so libusb-1.0.so" ;;
        libgphoto2_driver_probe.so) printf '%s' "libc.so libdl.so libgphoto2.so libgphoto2_port.so libusb-1.0.so" ;;
        *) fail "no expected dependency set for $1" ;;
    esac
}

expected_soname() {
    case "$1" in
        libgphoto2.so|libgphoto2_port.so|libltdl.so|libusb-1.0.so) printf '%s' "$1" ;;
        libgphoto2_camlib_ptp2.so) printf '%s' "ptp2.so" ;;
        libgphoto2_iolib_usb1.so) printf '%s' "usb1.so" ;;
        libgphoto2_driver_probe.so) printf '%s' "libgphoto2_driver_probe.so" ;;
        *) fail "no expected SONAME for $1" ;;
    esac
}

check_module() {
    local abi="$1" module="$2" file="$3" readelf="$4" nm="$5" strings="$6"
    local soname needed runpath aligns entry expected actual

    entry="lib/${abi}/${module}"
    expected="$(sha256sum "${JNI_ROOT}/${abi}/${module}" | cut -d' ' -f1)"
    actual="$(sha_of_entry "${entry}")"
    [ "${actual}" = "${expected}" ] || fail "${entry} bytes differ from the independently built module"

    unzip -p "${APK}" "${entry}" >"${file}"

    soname="$("${readelf}" -dW "${file}" | sed -n -E 's/.*\(SONAME\).*\[(.+)\]/\1/p')"
    [ "${soname}" = "$(expected_soname "${module}")" ] \
        || fail "${entry} has SONAME '${soname}'"

    needed="$(sed -n -E 's/.*\(NEEDED\).*\[(.+)\]/\1/p' <("${readelf}" -dW "${file}") | sort | tr '\n' ' ' | sed 's/ $//')"
    [ "${needed}" = "$(expected_needed "${module}")" ] \
        || fail "${entry} has NEEDED '${needed}', expected '$(expected_needed "${module}")'"

    runpath="$(sed -n -E 's/.*Library (runpath|rpath): \[(.*)\]/\2/p' <("${readelf}" -dW "${file}") | tr -d '[:space:]')"
    [ -z "${runpath}" ] || fail "${entry} embeds a non-empty RUNPATH/RPATH"

    local host_hits
    host_hits="$("${strings}" "${file}" | grep -F \
        -e "${REPO_ROOT}" \
        -e "${HOME}" \
        -e "/home/" \
        -e "/Users/" \
        -e "/home/${USER:-__no_user__}" || true)"
    [ -z "${host_hits}" ] || fail "${entry} embeds a host build path: $(printf '%s' "${host_hits}" | head -n 1)"

    case "${module}" in
        libgphoto2_camlib_ptp2.so)
            "${nm}" -D --defined-only "${file}" | grep -qE ' (camera_id|camera_abilities)$' \
                || fail "${entry} is missing ptp2 entry points" ;;
        libgphoto2_iolib_usb1.so)
            "${nm}" -D --defined-only "${file}" | grep -qE ' (gp_port_library_type|gp_port_library_list)$' \
                || fail "${entry} is missing usb1 entry points" ;;
        libgphoto2_driver_probe.so)
            "${nm}" -D --defined-only "${file}" | grep -q 'Java_cn_devcxl_photosync_gphoto_Gphoto2Native_probe' \
                || fail "${entry} is missing the JNI probe symbol"
            for symbol in sessionOpen sessionDescribe sessionClose sessionEnumerate \
                sessionListObjectHandles sessionListObjectHandleRefs sessionGetObjectHandleDetail \
                sessionDownload sessionDownloadByHandle sessionDeleteObjectByHandle \
                sessionCancelDownload; do
                "${nm}" -D --defined-only "${file}" \
                    | grep -q "Java_cn_devcxl_photosync_gphoto_Gphoto2Native_${symbol}" \
                    || fail "${entry} is missing the JNI ${symbol} symbol"
            done ;;
    esac

    aligns="$("${readelf}" -lW "${file}" | awk '$1 == "LOAD" {print $NF}' | sort -u | tr '\n' ' ')"
    case "${abi}" in
        arm64-v8a) [ "${aligns}" = "0x4000 " ] || fail "${entry} is not 16 KB aligned: ${aligns}" ;;
        armeabi-v7a) [ "${aligns}" = "0x1000 " ] || fail "${entry} has unexpected LOAD alignment: ${aligns}" ;;
    esac
}

verify_work=""

check_debug() {
    local readelf nm strings work abi module count extra
    readelf="$(resolve_readelf)"
    [ -x "${readelf}" ] || fail "llvm-readelf not found at ${readelf}"
    nm="${readelf%llvm-readelf}llvm-nm"
    strings="${readelf%llvm-readelf}llvm-strings"
    [ -x "${nm}" ] || fail "llvm-nm not found next to ${readelf}"
    [ -x "${strings}" ] || fail "llvm-strings not found next to ${readelf}"

    verify_work="$(mktemp -d)"
    trap 'rm -rf "${verify_work:-}"' EXIT
    work="${verify_work}"

    for abi in "${ABIS[@]}"; do
        count=0
        for module in "${CORE_MODULES[@]}" "${DRIVER_MODULES[@]}"; do
            count=$((count + 1))
            check_module "${abi}" "${module}" "${work}/${abi}-${module}" "${readelf}" "${nm}" "${strings}"
        done
        [ "${count}" -eq 7 ] || fail "${abi}: expected 7 modules, checked ${count}"

        extra="$(printf '%s\n' "${entries}" | grep -E "^lib/${abi}/(libgphoto2|libusb-1\\.0|libltdl)" \
            | sed "s#^lib/${abi}/##" | sort | grep -v -x -F \
                -e "${CORE_MODULES[0]}" \
                -e "${CORE_MODULES[1]}" \
                -e "${CORE_MODULES[2]}" \
                -e "${CORE_MODULES[3]}" \
                -e "${CORE_MODULES[4]}" \
                -e "${DRIVER_MODULES[0]}" \
                -e "${DRIVER_MODULES[1]}" || true)"
        [ -z "${extra}" ] || fail "${abi}: unexpected driver entries in APK:\n${extra}"

        local actual_drivers
        actual_drivers="$(printf '%s\n' "${entries}" \
            | grep -E "^lib/${abi}/(libgphoto2_camlib_|libgphoto2_iolib_)" \
            | sed "s#^lib/${abi}/##" | sort)"
        [ "${actual_drivers}" = "${EXPECTED_DRIVER_MODULES}" ] \
            || fail "${abi}: unexpected driver module set: ${actual_drivers}"

        echo "${abi}: 7 approved modules packaged, dependencies/SONAME/alignment/paths verified: OK"
    done
}

case "${MODE}" in
    debug) check_debug ;;
    debug-no-drivers|release) check_no_drivers ;;
    *) usage ;;
esac
