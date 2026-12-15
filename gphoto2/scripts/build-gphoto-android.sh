#!/usr/bin/env bash
#
# Cross-build the debug-only libgphoto2 camera-driver package for Android.
#
# Pinned sources (versions come from gradle/libs.versions.toml, checksums below):
#   libgphoto2 2.5.34  (LGPL-2.1-or-later)
#   libusb     1.0.30  (LGPL-2.1-or-later)
#   libtool    2.5.4   (libltdl, LGPL-2.1-or-later)
#
# The script verifies every tarball before extracting it, cross-compiles with the NDK pinned
# in gradle.properties, and stages only the approved modules into gphoto2/src/main/jniLibs.
# Nothing it produces is committed: the artifacts are build outputs.
#
# Host requirements: bash, curl, tar, make, sha256sum, find, sed, python3. The NDK supplies
# clang, llvm-strip, llvm-readelf and llvm-strings. Python 3 is mandatory because every module
# must have its build-host RUNPATH removed and the result verified before staging.
set -euo pipefail
export LC_ALL=C

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
REPO_ROOT="$(cd "${ROOT}/.." && pwd)"
CATALOG="${REPO_ROOT}/gradle/libs.versions.toml"
GRADLE_PROPERTIES="${REPO_ROOT}/gradle.properties"
JOBS="${JOBS:-$(nproc)}"
API="${ANDROID_API:-24}"
CACHE_DIR="${GPHOTO2_CACHE_DIR:-${ROOT}/.cache/native-sources}"
WORK_DIR="${GPHOTO2_WORK_DIR:-${ROOT}/build/native}"
OUTPUT_ROOT="${ROOT}/src/main/jniLibs"

fail() {
    echo "error: $*" >&2
    exit 1
}

catalog_value() {
    local key="$1"
    local value
    value="$(sed -n -E "s/^${key}[[:space:]]*=[[:space:]]*\"([^\"]+)\".*/\1/p" "${CATALOG}" | head -n 1)"
    [ -n "${value}" ] || fail "missing '${key}' in ${CATALOG}"
    printf '%s' "${value}"
}

GPHOTO_VERSION="$(catalog_value libgphoto2)"
LIBUSB_VERSION="$(catalog_value libusb)"
LIBTOOL_VERSION="$(catalog_value libtool)"

# Checksums are the GitHub/FTP release assets. A version bump without a matching entry here
# fails instead of silently trusting a new download.
checksum_for() {
    case "$1" in
        "libgphoto2:${GPHOTO_VERSION}") printf '%s' "5df9e774eb4ab6087a193afff84dcafe9f666e3443fe29e73e6779f659ff7f28" ;;
        "libusb:${LIBUSB_VERSION}") printf '%s' "fea36f34f9156400209595e300840767ab1a385ede1dc7ee893015aea9c6dbaf" ;;
        "libtool:${LIBTOOL_VERSION}") printf '%s' "f81f5860666b0bc7d84baddefa60d1cb9fa6fceb2398cc3baca6afaa60266675" ;;
        *) fail "no pinned checksum for $1; update gphoto2/scripts/build-gphoto-android.sh" ;;
    esac
}

NDK_VERSION="$(sed -n -E 's/^android\.ndkVersion[[:space:]]*=[[:space:]]*([^[:space:]]+).*/\1/p' "${GRADLE_PROPERTIES}" | head -n 1)"
[ -n "${NDK_VERSION}" ] || fail "android.ndkVersion is not set in ${GRADLE_PROPERTIES}"

if [ -n "${ANDROID_NDK_HOME:-}" ]; then
    NDK="${ANDROID_NDK_HOME}"
elif [ -n "${ANDROID_NDK:-}" ]; then
    NDK="${ANDROID_NDK}"
elif [ -n "${ANDROID_HOME:-}" ]; then
    NDK="${ANDROID_HOME}/ndk/${NDK_VERSION}"
elif [ -f "${REPO_ROOT}/local.properties" ]; then
    SDK_DIR="$(sed -n -E 's/^sdk\.dir[[:space:]]*=[[:space:]]*(.+)$/\1/p' "${REPO_ROOT}/local.properties" | head -n 1)"
    NDK="${SDK_DIR}/ndk/${NDK_VERSION}"
else
    NDK="${HOME}/Android/Sdk/ndk/${NDK_VERSION}"
fi

[ -d "${NDK}" ] || fail "Android NDK ${NDK_VERSION} not found at ${NDK}"
[ -f "${NDK}/source.properties" ] || fail "not an NDK directory: ${NDK}"
grep -q "Pkg.Revision[[:space:]]*=[[:space:]]*${NDK_VERSION}" "${NDK}/source.properties" \
    || fail "NDK revision at ${NDK} does not match android.ndkVersion=${NDK_VERSION}"

for tool in curl tar make sha256sum find sed python3; do
    command -v "${tool}" >/dev/null 2>&1 || fail "missing host tool: ${tool}"
done

TOOLCHAIN="${NDK}/toolchains/llvm/prebuilt/linux-x86_64/bin"
READELF="${TOOLCHAIN}/llvm-readelf"
STRIP="${TOOLCHAIN}/llvm-strip"
STRINGS="${TOOLCHAIN}/llvm-strings"
[ -x "${READELF}" ] || fail "missing llvm-readelf in ${TOOLCHAIN}"
[ -x "${STRIP}" ] || fail "missing llvm-strip in ${TOOLCHAIN}"
[ -x "${STRINGS}" ] || fail "missing llvm-strings in ${TOOLCHAIN}"

mkdir -p "${CACHE_DIR}"

fetch() {
    local name="$1" url="$2" checksum="$3"
    local target="${CACHE_DIR}/${name}"
    if [ ! -f "${target}" ]; then
        echo "downloading ${url}"
        curl -fsSL --retry 3 -o "${target}.part" "${url}"
        mv "${target}.part" "${target}"
    fi
    local actual
    actual="$(sha256sum "${target}" | cut -d' ' -f1)"
    [ "${actual}" = "${checksum}" ] \
        || fail "checksum mismatch for ${name}: expected ${checksum}, got ${actual}"
    echo "verified ${name} sha256=${actual}"
}

GPHOTO_TARBALL="libgphoto2-${GPHOTO_VERSION}.tar.bz2"
LIBUSB_TARBALL="libusb-${LIBUSB_VERSION}.tar.bz2"
LIBTOOL_TARBALL="libtool-${LIBTOOL_VERSION}.tar.xz"

fetch "${GPHOTO_TARBALL}" \
    "https://github.com/gphoto/libgphoto2/releases/download/v${GPHOTO_VERSION}/${GPHOTO_TARBALL}" \
    "$(checksum_for "libgphoto2:${GPHOTO_VERSION}")"
fetch "${LIBUSB_TARBALL}" \
    "https://github.com/libusb/libusb/releases/download/v${LIBUSB_VERSION}/${LIBUSB_TARBALL}" \
    "$(checksum_for "libusb:${LIBUSB_VERSION}")"
fetch "${LIBTOOL_TARBALL}" \
    "https://ftp.gnu.org/gnu/libtool/${LIBTOOL_TARBALL}" \
    "$(checksum_for "libtool:${LIBTOOL_VERSION}")"

scrub_build_root() {
    local file="$1" prefix="$2"
    python3 - "${file}" "${prefix}" <<'PY'
import sys

file_path, prefix = sys.argv[1], sys.argv[2].encode()
with open(file_path, "rb") as handle:
    data = handle.read()
count = data.count(prefix)
if count == 0:
    sys.exit(0)
with open(file_path, "wb") as handle:
    handle.write(data.replace(prefix, b"\0" * len(prefix)))
print(f"scrubbed {count} build-root occurrence(s) from {file_path}")
PY
}

assert_no_host_strings() {
    local module="$1"
    local hits
    hits="$("${STRINGS}" "${module}" | grep -F \
        -e "${REPO_ROOT}" \
        -e "${WORK_DIR}" \
        -e "${CACHE_DIR}" \
        -e "${NDK}" \
        -e "${HOME}" \
        -e "/home/" \
        -e "/Users/" \
        -e "/home/${USER:-__no_user__}" || true)"
    if [ -n "${hits}" ]; then
        fail "$(basename "${module}") embeds a host build path: $(printf '%s' "${hits}" | head -n 1)"
    fi
}

install_module() {
    local source="$1" target="$2" soname="$3"
    [ -f "${source}" ] || fail "missing build output: ${source}"
    cp -L "${source}" "${target}"
    "${STRIP}" --strip-unneeded "${target}"
    local actual
    actual="$("${READELF}" -dW "${target}" | sed -n -E 's/.*\(SONAME\).*\[(.+)\]/\1/p')"
    [ "${actual}" = "${soname}" ] || fail "$(basename "${target}") has SONAME '${actual}', expected '${soname}'"
}

build_abi() {
    local abi="$1" triple="$2"
    local build_dir="${WORK_DIR}/${abi}/build"
    local stage="${WORK_DIR}/${abi}/stage"
    local log_dir="${WORK_DIR}/${abi}/logs"
    local output="${OUTPUT_ROOT}/${abi}"

    rm -rf "${build_dir}" "${stage}" "${log_dir}" "${output}"
    mkdir -p "${build_dir}" "${stage}" "${log_dir}" "${output}"

    # Keep the compiler name path-neutral: configure records $CC in HAVE_CC, which otherwise
    # embeds the builder's NDK path (and username) into libgphoto2.so / libgphoto2_port.so.
    export PATH="${TOOLCHAIN}:${PATH}"
    export CC="${triple}${API}-clang"
    export CXX="${triple}${API}-clang++"
    export AR="llvm-ar"
    export RANLIB="llvm-ranlib"
    export NM="llvm-nm"
    export LD="ld.lld"
    export CFLAGS="-O2 -fPIC"
    export CPPFLAGS="-I${stage}/include"
    export LDFLAGS="-L${stage}/lib"
    export PKG_CONFIG_LIBDIR="${stage}/lib/pkgconfig"
    export PKG_CONFIG_PATH=""

    local host=(--host="${triple}" --prefix="${stage}" --disable-static --enable-shared)

    cd "${build_dir}"
    tar -xf "${CACHE_DIR}/${LIBTOOL_TARBALL}"
    tar -xf "${CACHE_DIR}/${LIBUSB_TARBALL}"
    tar -xf "${CACHE_DIR}/${GPHOTO_TARBALL}"
    [ -f "${ROOT}/scripts/apply-libgphoto2-object-handles.sh" ] \
        || fail "missing object-handle patch script"
    bash "${ROOT}/scripts/apply-libgphoto2-object-handles.sh" "libgphoto2-${GPHOTO_VERSION}"

    echo "[${abi}] libltdl ${LIBTOOL_VERSION}"
    (
        cd "libtool-${LIBTOOL_VERSION}/libltdl"
        ./configure "${host[@]}" --enable-ltdl-install >"${log_dir}/libltdl.log" 2>&1
        make -j"${JOBS}" >>"${log_dir}/libltdl.log" 2>&1
        make install >>"${log_dir}/libltdl.log" 2>&1
    ) || fail "[${abi}] libltdl build failed; see ${log_dir}/libltdl.log"

    echo "[${abi}] libusb ${LIBUSB_VERSION}"
    (
        cd "libusb-${LIBUSB_VERSION}"
        ./configure "${host[@]}" --disable-udev --disable-examples-build --disable-tests-build \
            >"${log_dir}/libusb.log" 2>&1
        make -j"${JOBS}" >>"${log_dir}/libusb.log" 2>&1
        make install >>"${log_dir}/libusb.log" 2>&1
    ) || fail "[${abi}] libusb build failed; see ${log_dir}/libusb.log"

    echo "[${abi}] libgphoto2 ${GPHOTO_VERSION} (camlib ptp2 only)"
    (
        cd "libgphoto2-${GPHOTO_VERSION}"
        env LTDLINCL="-I${stage}/include" LIBLTDL="-L${stage}/lib -lltdl" \
            ac_cv_func_malloc_0_nonnull=yes ac_cv_func_realloc_0_nonnull=yes \
            ./configure "${host[@]}" --disable-nls --disable-rpath --with-camlibs=ptp2 \
                --without-libexif --with-libxml-2.0=no --with-libcurl=no --with-gdlib=no --without-jpeg \
                --disable-serial --disable-lockdev --disable-ttylock --disable-disk \
                >>"${log_dir}/gphoto.log" 2>&1
        make -j"${JOBS}" >>"${log_dir}/gphoto.log" 2>&1
        make install >>"${log_dir}/gphoto.log" 2>&1
    ) || fail "[${abi}] libgphoto2 build failed; see ${log_dir}/gphoto.log"

    local ptp2 usb1
    ptp2="$(find "${stage}/lib/libgphoto2" -type f -name 'ptp2.so' | head -n 1)"
    usb1="$(find "${stage}/lib/libgphoto2_port" -type f -name 'usb1.so' | head -n 1)"
    [ -n "${ptp2}" ] || fail "[${abi}] ptp2.so was not built"
    [ -n "${usb1}" ] || fail "[${abi}] usb1.so was not built"

    local symbol count
    for symbol in gp_camera_list_object_handles gp_camera_object_handle_list_free gp_camera_list_object_handle_refs gp_camera_object_handle_ref_list_free gp_camera_get_object_handle_detail gp_camera_object_handle_detail_free gp_camera_file_get_by_handle gp_camera_file_delete_by_handle gp_camera_get_device_serial; do
        count="$("${READELF}" -Ws "${stage}/lib/libgphoto2.so" | grep -F -c "${symbol}")"
        [ "${count}" -gt 0 ] || fail "[${abi}] libgphoto2.so is missing ${symbol}"
    done

    local unexpected
    unexpected="$(find "${stage}/lib/libgphoto2" -type f -name '*.so' ! -name 'ptp2.so' -print)"
    [ -z "${unexpected}" ] || fail "[${abi}] unexpected camlib(s) built: ${unexpected}"

    echo "[${abi}] compiling JNI probe"
    "${CC}" -shared -fPIC -O2 -Wall -Wextra -Werror \
        -o "${output}/libgphoto2_driver_probe.so" \
        "${ROOT}/src/main/cpp/gphoto2_driver_probe.c" \
        "${ROOT}/src/main/cpp/gphoto2_session.c" \
        -I"${stage}/include" -L"${stage}/lib" \
        -Wl,-soname,libgphoto2_driver_probe.so \
        -lgphoto2 -lgphoto2_port -lusb-1.0 || fail "[${abi}] JNI probe failed to compile"

    install_module "${stage}/lib/libgphoto2.so" "${output}/libgphoto2.so" "libgphoto2.so"
    install_module "${stage}/lib/libgphoto2_port.so" "${output}/libgphoto2_port.so" "libgphoto2_port.so"
    install_module "${stage}/lib/libltdl.so" "${output}/libltdl.so" "libltdl.so"
    install_module "${stage}/lib/libusb-1.0.so" "${output}/libusb-1.0.so" "libusb-1.0.so"
    install_module "${ptp2}" "${output}/libgphoto2_camlib_ptp2.so" "ptp2.so"
    install_module "${usb1}" "${output}/libgphoto2_iolib_usb1.so" "usb1.so"
    "${STRIP}" --strip-unneeded "${output}/libgphoto2_driver_probe.so"

    for module in "${output}"/*.so; do
        scrub_build_root "${module}" "${stage}/"
        assert_no_host_strings "${module}"
    done

    local module_count
    module_count="$(find "${output}" -maxdepth 1 -type f -name '*.so' | wc -l)"
    [ "${module_count}" -eq 7 ] || fail "[${abi}] expected 7 modules, found ${module_count}"

    echo "[${abi}] staged modules:"
    (
        cd "${output}"
        sha256sum *.so | sort -k2
        stat -c '%n %s bytes' *.so | sort
    ) | tee "${stage}/../modules.txt"
}

build_abi arm64-v8a aarch64-linux-android
build_abi armeabi-v7a armv7a-linux-androideabi

echo
echo "libgphoto2 ${GPHOTO_VERSION} modules staged under ${OUTPUT_ROOT}"
