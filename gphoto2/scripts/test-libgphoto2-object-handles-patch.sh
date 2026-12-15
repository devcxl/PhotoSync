#!/usr/bin/env bash
#
# Reproducibility and rejection test for the pinned libgphoto2 object-handle patch.
#
# Usage: test-libgphoto2-object-handles-patch.sh [libgphoto2-2.5.34.tar.bz2]
set -euo pipefail
export LC_ALL=C

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TARBALL="${1:-${ROOT}/.cache/native-sources/libgphoto2-2.5.34.tar.bz2}"
APPLY="${ROOT}/scripts/apply-libgphoto2-object-handles.sh"
[ -f "${TARBALL}" ] || {
    echo "error: missing libgphoto2 tarball: ${TARBALL}" >&2
    exit 2
}
[ -f "${APPLY}" ] || {
    echo "error: missing apply script: ${APPLY}" >&2
    exit 2
}

TMP="$(mktemp -d)"
cleanup() {
    rm -rf "${TMP}"
}
trap cleanup EXIT

mkdir -p "${TMP}/reject" "${TMP}/apply-a" "${TMP}/apply-b"
tar -xf "${TARBALL}" -C "${TMP}/reject"
tar -xf "${TARBALL}" -C "${TMP}/apply-a"
tar -xf "${TARBALL}" -C "${TMP}/apply-b"

# An unpatched tree must be rejected by the check mode.
if bash "${APPLY}" --check "${TMP}/reject/libgphoto2-2.5.34" >/dev/null 2>&1; then
    echo "error: unpatched source unexpectedly passed the object-handle check" >&2
    exit 1
fi
echo "unpatched source rejected: OK"

bash "${APPLY}" "${TMP}/apply-a/libgphoto2-2.5.34" >/dev/null
bash "${APPLY}" "${TMP}/apply-b/libgphoto2-2.5.34" >/dev/null
bash "${APPLY}" "${TMP}/apply-a/libgphoto2-2.5.34" | grep -q "already applied"
bash "${APPLY}" --check "${TMP}/apply-a/libgphoto2-2.5.34" >/dev/null
echo "patch applied and idempotent: OK"

# Applying the same patch to two pristine trees must produce byte-identical files.
for rel in \
    gphoto2/gphoto2-camera.h \
    libgphoto2/gphoto2-camera.c \
    camlibs/ptp2/library.c \
    libgphoto2/libgphoto2.sym
do
    a="$(sha256sum "${TMP}/apply-a/libgphoto2-2.5.34/${rel}" | cut -d' ' -f1)"
    b="$(sha256sum "${TMP}/apply-b/libgphoto2-2.5.34/${rel}" | cut -d' ' -f1)"
    [ "${a}" = "${b}" ] || {
        echo "error: non-reproducible patch output for ${rel}" >&2
        exit 1
    }
done
echo "patch output reproducible: OK"

# The CHECK_INIT/CAMERA_UNUSED contract must reject a tree where an exit path leaks pc->used.
mkdir -p "${TMP}/leaky"
cp -a "${TMP}/apply-a/libgphoto2-2.5.34/." "${TMP}/leaky/"
awk '
NR == 1 { prev = $0; next }
{
    if (prev ~ /CAMERA_UNUSED \(camera, context\);/ && $0 ~ /return \(GP_ERROR_NOT_SUPPORTED\);/) {
        prev = $0
        next
    }
    print prev
    prev = $0
}
END { print prev }
' "${TMP}/leaky/libgphoto2/gphoto2-camera.c" > "${TMP}/leaky-camera.c"
mv "${TMP}/leaky-camera.c" "${TMP}/leaky/libgphoto2/gphoto2-camera.c"
if bash "${APPLY}" --check "${TMP}/leaky" >"${TMP}/leaky.out" 2>&1; then
    echo "error: a leaked pc->used exit path passed the contract check" >&2
    exit 1
fi
grep -q "CAMERA_UNUSED" "${TMP}/leaky.out" || {
    echo "error: the leak was rejected without reporting the CAMERA_UNUSED pairing" >&2
    exit 1
}
echo "unpaired CAMERA_UNUSED rejected: OK"

# A serial callback that reads config/capture-preparation (or the frontend) must be rejected.
mkdir -p "${TMP}/config-reading"
cp -a "${TMP}/apply-a/libgphoto2-2.5.34/." "${TMP}/config-reading/"
python3 - "${TMP}/config-reading/camlibs/ptp2/library.c" <<'PYCHANGE'
import sys
path = sys.argv[1]
with open(path, "r", encoding="utf-8") as handle:
    source = handle.read()
old = "\tvalue = params->deviceinfo.SerialNumber;\n"
new = "\tvalue = params->deviceinfo.SerialNumber;\n\tif (0) camera_prepare_capture (camera, context);\n"
if old not in source:
    raise SystemExit("error: serial callback fixture marker missing")
source = source.replace(old, new, 1)
with open(path, "w", encoding="utf-8") as handle:
    handle.write(source)
PYCHANGE
if bash "${APPLY}" --check "${TMP}/config-reading" >"${TMP}/config-reading.out" 2>&1; then
    echo "error: a config-reading serial callback passed the contract check" >&2
    exit 1
fi
grep -q "config or prepares capture" "${TMP}/config-reading.out" || {
    echo "error: the config-reading callback was rejected without the serial readonly reason" >&2
    exit 1
}
echo "config-reading serial callback rejected: OK"

# A delete callback that drops the protection check must be rejected by the static contract.
mkdir -p "${TMP}/delete-unprotected"
cp -a "${TMP}/apply-a/libgphoto2-2.5.34/." "${TMP}/delete-unprotected/"
python3 - "${TMP}/delete-unprotected/camlibs/ptp2/library.c" <<'PYCHANGE'
import sys
path = sys.argv[1]
with open(path, "r", encoding="utf-8") as handle:
    source = handle.read()
needle = "\tif (ob->oi.ProtectionStatus != PTP_PS_NoProtection)\n\t\treturn GP_OBJECT_HANDLE_DELETE_RESULT_PROTECTED;\n"
if needle not in source:
    raise SystemExit("error: delete protection fixture marker missing")
source = source.replace(needle, "", 1)
with open(path, "w", encoding="utf-8") as handle:
    handle.write(source)
PYCHANGE
if bash "${APPLY}" --check "${TMP}/delete-unprotected" >"${TMP}/delete-unprotected.out" 2>&1; then
    echo "error: a delete callback without the protection check passed the static contract" >&2
    exit 1
fi
grep -q "delete callback is missing required check" "${TMP}/delete-unprotected.out" || {
    echo "error: the unprotected delete callback was rejected without the delete contract reason" >&2
    exit 1
}
echo "unprotected delete callback rejected: OK"

# Removing the native folder comparison must be rejected (same handle/name/size/mtime but
# a different parent folder is a different object).
mkdir -p "${TMP}/delete-wrong-folder"
cp -a "${TMP}/apply-a/libgphoto2-2.5.34/." "${TMP}/delete-wrong-folder/"
python3 - "${TMP}/delete-wrong-folder/camlibs/ptp2/library.c" <<'PYCHANGE'
import sys
path = sys.argv[1]
with open(path, "r", encoding="utf-8") as handle:
    source = handle.read()
old = "\t    strcmp (path.folder, expected->folder) != 0 ||\n"
if old not in source:
    raise SystemExit("error: delete folder fixture marker missing")
source = source.replace(old, "", 1)
with open(path, "w", encoding="utf-8") as handle:
    handle.write(source)
PYCHANGE
if bash "${APPLY}" --check "${TMP}/delete-wrong-folder" >"${TMP}/delete-wrong-folder.out" 2>&1; then
    echo "error: a delete callback without the folder comparison passed the static contract" >&2
    exit 1
fi
grep -q "delete callback is missing required check" "${TMP}/delete-wrong-folder.out" || {
    echo "error: the folder-less delete callback was rejected without the delete contract reason" >&2
    exit 1
}
echo "different-folder delete rejected: OK"

# Removing the non-positive mtime guard must also be rejected.
mkdir -p "${TMP}/delete-zero-mtime"
cp -a "${TMP}/apply-a/libgphoto2-2.5.34/." "${TMP}/delete-zero-mtime/"
python3 - "${TMP}/delete-zero-mtime/camlibs/ptp2/library.c" <<'PYCHANGE'
import sys
path = sys.argv[1]
with open(path, "r", encoding="utf-8") as handle:
    source = handle.read()
old = "\tif (expected->mtime <= 0 || actual_mtime <= 0 ||\n\t    actual_mtime != expected->mtime)\n"
new = "\tif (actual_mtime != expected->mtime)\n"
if old not in source:
    raise SystemExit("error: delete mtime fixture marker missing")
source = source.replace(old, new, 1)
with open(path, "w", encoding="utf-8") as handle:
    handle.write(source)
PYCHANGE
if bash "${APPLY}" --check "${TMP}/delete-zero-mtime" >"${TMP}/delete-zero-mtime.out" 2>&1; then
    echo "error: a delete callback accepting zero mtime passed the static contract" >&2
    exit 1
fi
grep -q "delete callback is missing required check" "${TMP}/delete-zero-mtime.out" || {
    echo "error: the zero-mtime delete callback was rejected without the delete contract reason" >&2
    exit 1
}
echo "zero-mtime delete rejected: OK"

# The same tree, compiled against mocks, must fail the runtime refcount contract.
REFCOUNT="${ROOT}/scripts/test-libgphoto2-camera-refcount.sh"
[ -f "${REFCOUNT}" ] || {
    echo "error: missing refcount contract: ${REFCOUNT}" >&2
    exit 1
}
if bash "${REFCOUNT}" "${TMP}/leaky" >"${TMP}/refcount-leaky.out" 2>&1; then
    echo "error: a leaked pc->used exit path passed the runtime refcount contract" >&2
    exit 1
fi
grep -q "balances pc->used" "${TMP}/refcount-leaky.out" || {
    echo "error: the runtime refcount contract did not report the unbalanced exit" >&2
    exit 1
}
echo "runtime refcount contract: OK"

# Execute the real patched frontend bodies against a mock Camera. This covers success,
# NOT_SUPPORTED, driver error, pre/post_func failure and CAMERA_BUSY, and proves a repeated
# call is not reported as busy after the first one released pc->used.
bash "${ROOT}/scripts/test-libgphoto2-camera-refcount.sh" \
    "${TMP}/apply-a/libgphoto2-2.5.34"
echo "compiled frontend refcount contract: OK"

grep -q "gp_camera_list_object_handles" \
    "${TMP}/apply-a/libgphoto2-2.5.34/libgphoto2/libgphoto2.sym"
grep -q "gp_camera_file_get_by_handle" \
    "${TMP}/apply-a/libgphoto2-2.5.34/libgphoto2/libgphoto2.sym"
grep -q "^gp_camera_list_object_handle_refs$" \
    "${TMP}/apply-a/libgphoto2-2.5.34/libgphoto2/libgphoto2.sym"
grep -q "^gp_camera_object_handle_ref_list_free$" \
    "${TMP}/apply-a/libgphoto2-2.5.34/libgphoto2/libgphoto2.sym"
grep -q "^gp_camera_get_object_handle_detail$" \
    "${TMP}/apply-a/libgphoto2-2.5.34/libgphoto2/libgphoto2.sym"
grep -q "^gp_camera_object_handle_detail_free$" \
    "${TMP}/apply-a/libgphoto2-2.5.34/libgphoto2/libgphoto2.sym"
grep -q "^gp_camera_file_delete_by_handle$" \
    "${TMP}/apply-a/libgphoto2-2.5.34/libgphoto2/libgphoto2.sym"
grep -q "GP_OBJECT_HANDLE_DELETE_RESULT_PROTECTED" \
    "${TMP}/apply-a/libgphoto2-2.5.34/gphoto2/gphoto2-camera.h"
grep -q "delete_file_by_handle_func" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "camera->functions->delete_file_by_handle = delete_file_by_handle_func;" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "ptp_deleteobject (params, expected->handle, 0)" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "protection_status" \
    "${TMP}/apply-a/libgphoto2-2.5.34/gphoto2/gphoto2-camera.h"
grep -q "GP_OBJECT_HANDLE_REFS_API_VERSION" \
    "${TMP}/apply-a/libgphoto2-2.5.34/gphoto2/gphoto2-camera.h"
grep -q "camera_list_object_handle_refs" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "camera_get_object_handle_detail" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "collect_storage_object_handle_refs" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "prune_cached_objects_for_storage" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "camera->functions->list_object_handle_refs = camera_list_object_handle_refs;" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "camera->functions->get_object_handle_detail = camera_get_object_handle_detail;" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "camera_list_object_handles" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "get_file_by_handle_func" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "GP_DEVICE_SERIAL_API_VERSION" \
    "${TMP}/apply-a/libgphoto2-2.5.34/gphoto2/gphoto2-camera.h"
grep -q "gp_camera_get_device_serial" \
    "${TMP}/apply-a/libgphoto2-2.5.34/gphoto2/gphoto2-camera.h"
grep -q "CameraGetDeviceSerialFunc get_device_serial;" \
    "${TMP}/apply-a/libgphoto2-2.5.34/gphoto2/gphoto2-camera.h"
grep -q "^gp_camera_get_device_serial$" \
    "${TMP}/apply-a/libgphoto2-2.5.34/libgphoto2/libgphoto2.sym"
grep -q "camera_get_device_serial" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "params->deviceinfo.SerialNumber" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "serial->buf = value;" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "serial->len = (uint32_t) length;" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "camera->functions->get_device_serial = camera_get_device_serial;" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "gp_camera_get_device_serial" \
    "${TMP}/apply-a/libgphoto2-2.5.34/libgphoto2/gphoto2-camera.c"
grep -q "qsort (fresh" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "bsearch" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "expected->struct_size" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "%8x%n" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "ptp_object_refresh" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/ptp.c"
grep -q "get_file_data (camera, expected->handle, ob, 1" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "!read_only" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "classify_storage_card" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "PTP_ST_RemovableRAM" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "STORAGE_CARD_REAL" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "fresh_count > 1" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
grep -q "count == 0" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"
if awk '
    /^append_object_handle_row \(/ { infunc = 1; next }
    infunc && /^}/ { infunc = 0; next }
    infunc { print }
' "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c" \
    | grep -q "item->flags = GP_OBJECT_HANDLE_FLAG_CARD;"; then
    echo "error: CARD flag is still assigned unconditionally" >&2
    exit 1
fi
if grep -q "handle_in_array" \
    "${TMP}/apply-a/libgphoto2-2.5.34/camlibs/ptp2/library.c"; then
    echo "error: old O(n^2) handle_in_array still present" >&2
    exit 1
fi

JNI="${ROOT}/src/main/cpp/gphoto2_session.c"
grep -q "buffer_append_hex" "${JNI}"
grep -q "decode_hex_string" "${JNI}"
grep -q "gp_file_new_from_fd" "${JNI}"
grep -q "downloaded zero bytes" "${JNI}"
grep -q "gp_camera_get_device_serial" "${JNI}"
grep -q "sessionListObjectHandleRefs" "${JNI}"
grep -q "sessionGetObjectHandleDetail" "${JNI}"
grep -q "sessionDeleteObjectByHandle" "${JNI}"
grep -q "gp_camera_list_object_handle_refs" "${JNI}"
grep -q "gp_camera_get_object_handle_detail" "${JNI}"
grep -q "gp_camera_object_handle_detail_free" "${JNI}"
grep -q "gp_camera_file_delete_by_handle" "${JNI}"
grep -q "protection_status" "${JNI}"
grep -q "MAX_SERIAL_BYTES" "${JNI}"
grep -q "SERIAL_STATUS_TOO_LONG" "${JNI}"
grep -q 'serial_status=present' "${JNI}"
grep -q 'serial_hex=' "${JNI}"
if grep -q 'buffer_append_sanitized(output, "serial="' "${JNI}"; then
    echo "error: native serial is still written as a lossy sanitized field" >&2
    exit 1
fi
if grep -q 'copy_sanitized.*session_details.serial' "${JNI}"; then
    echo "error: native serial is still copied through the lossy sanitizer" >&2
    exit 1
fi
echo "native handle frame/stream contract markers present: OK"
echo "public symbol and ptp2 callback present: OK"
