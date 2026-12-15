#!/usr/bin/env bash
#
# Apply the versioned PTP object-handle extension to the pinned libgphoto2 source.
#
# Modes:
#   apply <source-root>   apply once, or verify an already-patched tree
#   --check <source-root> verify only; fails when the patch is absent or incomplete
#
# The patch is deliberately small and public-frontend-only: it adds a versioned
# GPObjectHandleList API plus a CameraFunctions callback, and implements that callback in
# ptp2 using the already-present GetObjectHandles cache. It does not expose private ptp.h
# structures to the application.
set -euo pipefail
export LC_ALL=C

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PATCH="${ROOT}/patches/libgphoto2-2.5.34-object-handles.patch"

mode="apply"
if [ "${1:-}" = "--check" ]; then
    mode="check"
    shift
fi
source_root="${1:-}"
[ -n "${source_root}" ] || {
    echo "usage: $0 [--check] <libgphoto2-source-root>" >&2
    exit 2
}
[ -d "${source_root}/gphoto2" ] || {
    echo "error: not a libgphoto2 source root: ${source_root}" >&2
    exit 2
}
[ -f "${PATCH}" ] || {
    echo "error: missing object-handle patch: ${PATCH}" >&2
    exit 1
}

# CHECK_INIT() bumps pc->used, so every exit path of a frontend entry must decrement it exactly
# once with CAMERA_UNUSED(). A missed decrement leaves the camera permanently busy and every
# later gp_camera_* call fails with GP_ERROR_CAMERA_BUSY ("I/O in progress"). CHECK_OPEN() and
# CHECK_CLOSE() already release on their own failure paths, so the source-level contract is:
# exactly one CHECK_INIT, every CHECK_CLOSE followed by CAMERA_UNUSED, every return preceded by
# CAMERA_UNUSED, and as many CAMERA_UNUSED as CHECK_CLOSE (no double decrement).
verify_used_pairing() {
    awk '
    function trim(s) { sub(/^[ \t]+/, "", s); sub(/[ \t]+$/, "", s); return s }
    function pair_fail() {
        if (!failed)
            printf "error: %s does not pair CHECK_INIT with exactly one CAMERA_UNUSED on every exit path\n", name > "/dev/stderr"
        failed = 1
    }
    function analyze(   i, j, line, prv, nxt) {
        for (i = 1; i <= n; i++) {
            line = trim(body[i])
            if (line ~ /^CHECK_INIT \(camera, context\);/) inits++
            if (line ~ /^CHECK_CLOSE \(camera, context\);/) {
                closes++
                nxt = ""
                for (j = i + 1; j <= n && nxt == ""; j++) nxt = trim(body[j])
                if (nxt !~ /^CAMERA_UNUSED \(camera, context\);/) pair_fail()
            }
            if (line ~ /^CAMERA_UNUSED \(camera, context\);/) unuses++
            if (line ~ /^return \(/) {
                prv = ""
                for (j = i - 1; j >= 1 && prv == ""; j--) prv = trim(body[j])
                if (prv !~ /^CAMERA_UNUSED \(camera, context\);/) pair_fail()
            }
        }
        if (inits != 1) pair_fail()
        if (unuses != closes) pair_fail()
        inits = 0; closes = 0; unuses = 0
    }
    /^(gp_camera_list_object_handles|gp_camera_list_object_handle_refs|gp_camera_file_get_by_handle|gp_camera_get_device_serial|gp_camera_get_object_handle_detail|gp_camera_file_delete_by_handle) \(/ {
        name = $1
        seen[name]++
        n = 0; inits = 0; closes = 0; unuses = 0
        delete body
        infunc = 1
        next
    }
    infunc && /^}/ { analyze(); infunc = 0; next }
    infunc { body[++n] = $0 }
    END {
        if (seen["gp_camera_list_object_handles"] != 1 ||
            seen["gp_camera_list_object_handle_refs"] != 1 ||
            seen["gp_camera_file_get_by_handle"] != 1 ||
            seen["gp_camera_get_device_serial"] != 1 ||
            seen["gp_camera_get_object_handle_detail"] != 1 ||
            seen["gp_camera_file_delete_by_handle"] != 1) {
            printf "error: the handle/serial frontend entries are missing or duplicated\n" > "/dev/stderr"
            failed = 1
        }
        if (failed) exit 1
    }
    ' "${source_root}/libgphoto2/gphoto2-camera.c" || return 1
}

# The ptp2 callbacks run while the frontend already holds pc->used, so calling any gp_camera_*
# entry from inside them would re-enter CHECK_INIT and fail with GP_ERROR_CAMERA_BUSY.
verify_no_nested_frontend_calls() {
    local nested
    nested="$(awk '
    /^(camera_list_object_handles|camera_list_object_handle_refs|camera_get_object_handle_detail|collect_storage_object_handle_refs|get_file_by_handle_func|delete_file_by_handle_func|get_file_data|camera_get_device_serial) \(/ { infunc = 1; next }
    infunc && /^}/ { infunc = 0; next }
    infunc { print FNR ": " $0 }
    ' "${source_root}/camlibs/ptp2/library.c" | grep -E 'gp_camera_[a-z_]+[[:space:]]*\(' || true)"
    if [ -n "${nested}" ]; then
        echo "error: camlib callback re-enters the gp_camera_* frontend (would hit GP_ERROR_CAMERA_BUSY):" >&2
        printf '%s\n' "${nested}" >&2
        return 1
    fi
}

# The serial callback must only borrow the already-cached PTP DeviceInfo.SerialNumber. It
# must not go through config (Canon can prepare capture) or nested gp_camera_* entries.
verify_serial_callback_readonly() {
    local body
    body="$(awk '
    /^camera_get_device_serial \(/ { infunc = 1; next }
    infunc && /^}/ { infunc = 0; next }
    infunc { print FNR ": " $0 }
    ' "${source_root}/camlibs/ptp2/library.c")"
    if ! printf '%s\n' "${body}" | grep -q 'params->deviceinfo.SerialNumber'; then
        echo "error: ptp2 serial callback does not read cached DeviceInfo.SerialNumber" >&2
        return 1
    fi
    if printf '%s\n' "${body}" | grep -E 'camera_prepare_capture|gp_camera_get_config|gp_camera_list_config|gp_camera_get_single_config|gp_camera_set_config'; then
        echo "error: ptp2 serial callback reads config or prepares capture" >&2
        return 1
    fi
}

verify_lightweight_listing_readonly() {
    local library="${source_root}/camlibs/ptp2/library.c"
    local body
    body="$(awk '
    /^collect_storage_object_handle_refs \(/ { infunc = 1; next }
    infunc && /^}/ { infunc = 0; next }
    infunc { print FNR ": " $0 }
    ' "${library}")"
    if printf '%s\n' "${body}" | grep -E 'ptp_object_want|ptp_object_refresh|find_object_path|GetObjectInfo'; then
        echo "error: lightweight handle listing must not fetch per-object metadata" >&2
        return 1
    fi
    local detail_body
    detail_body="$(awk '
    /^camera_get_object_handle_detail \(/ { infunc = 1; next }
    infunc && /^}/ { infunc = 0; next }
    infunc { print FNR ": " $0 }
    ' "${library}")"
    if ! printf '%s\n' "${detail_body}" | grep -q 'ptp_object_refresh'; then
        echo "error: object detail must refresh the exact handle ObjectInfo" >&2
        return 1
    fi
    if ! printf '%s\n' "${detail_body}" | grep -q 'find_object_path'; then
        echo "error: object detail must resolve its real folder/name" >&2
        return 1
    fi
    if printf '%s\n' "${detail_body}" | grep -E 'get_file_data|gp_camera_file_get|ptp_canon_setobjectarchive|DeleteObject'; then
        echo "error: object detail must not download or write the camera" >&2
        return 1
    fi
}

verify_delete_callback() {
    local library="${source_root}/camlibs/ptp2/library.c"
    local body
    body="$(awk '
    /^delete_file_by_handle_func \(/ { infunc = 1; next }
    infunc && /^}/ { infunc = 0; next }
    infunc { print FNR ": " $0 }
    ' "${library}")"
    if [ -z "${body}" ]; then
        echo "error: ptp2 delete_file_by_handle callback is missing" >&2
        return 1
    fi
    for marker in \
        'PTP_ST_RemovableRAM' \
        'PTP_AC_ReadWrite' \
        'PTP_OC_DeleteObject' \
        'ptp_object_refresh' \
        'ob->oi.Handle != expected->handle' \
        'ob->oi.StorageID != expected->storage_id' \
        'ob->oi.ObjectFormat != expected->object_format' \
        'ob->oi.ObjectSize != expected->size' \
        'strcmp (ob->oi.Filename, expected->name)' \
        'ob->oi.ProtectionStatus != PTP_PS_NoProtection' \
        'PTP_OFC_Association' \
        'expected->mtime <= 0' \
        'find_object_path (camera, &ob, &path)' \
        'strcmp (path.folder, expected->folder) != 0' \
        'strcmp (path.name, expected->name) != 0' \
        'ptp_deleteobject (params, expected->handle, 0)' \
        'ptp_remove_object_from_cache'; do
        printf '%s\n' "${body}" | grep -qF "${marker}" || {
            echo "error: exact-handle delete callback is missing required check: ${marker}" >&2
            return 1
        }
    done
    if printf '%s\n' "${body}" | grep -E 'find_storage_and_handle_from_path|find_child|ptp_deleteobject \(params, 0|gp_camera_[a-z_]+[[:space:]]*\('; then
        echo "error: exact-handle delete must delete by explicit handle only and never re-enter the frontend" >&2
        return 1
    fi
    local frontend
    frontend="$(awk '
    /^gp_camera_file_delete_by_handle \(/ { infunc = 1; next }
    infunc && /^}/ { infunc = 0; next }
    infunc { print FNR ": " $0 }
    ' "${source_root}/libgphoto2/gphoto2-camera.c")"
    printf '%s\n' "${frontend}" | grep -qF 'camera->functions->delete_file_by_handle' || {
        echo "error: delete frontend does not dispatch the driver callback" >&2
        return 1
    }
}

verify() {
    local header="${source_root}/gphoto2/gphoto2-camera.h"
    local symbols="${source_root}/libgphoto2/libgphoto2.sym"
    local library="${source_root}/camlibs/ptp2/library.c"
    grep -q 'GP_OBJECT_HANDLE_API_VERSION' "${header}" || {
        echo "error: GP_OBJECT_HANDLE_API_VERSION is missing" >&2
        return 1
    }
    grep -q 'gp_camera_list_object_handles' "${header}" || {
        echo "error: gp_camera_list_object_handles declaration is missing" >&2
        return 1
    }
    grep -q 'gp_camera_file_get_by_handle' "${header}" || {
        echo "error: gp_camera_file_get_by_handle declaration is missing" >&2
        return 1
    }
    grep -q 'GP_DEVICE_SERIAL_API_VERSION' "${header}" || {
        echo "error: GP_DEVICE_SERIAL_API_VERSION is missing" >&2
        return 1
    }
    grep -q 'gp_camera_get_device_serial' "${header}" || {
        echo "error: gp_camera_get_device_serial declaration is missing" >&2
        return 1
    }
    grep -q 'CameraGetDeviceSerialFunc get_device_serial;' "${header}" || {
        echo "error: CameraFunctions serial reserved slot is missing" >&2
        return 1
    }
    grep -q 'GP_OBJECT_HANDLE_REFS_API_VERSION' "${header}" || {
        echo "error: GP_OBJECT_HANDLE_REFS_API_VERSION is missing" >&2
        return 1
    }
    grep -q 'gp_camera_list_object_handle_refs' "${header}" || {
        echo "error: gp_camera_list_object_handle_refs declaration is missing" >&2
        return 1
    }
    grep -q 'gp_camera_get_object_handle_detail' "${header}" || {
        echo "error: gp_camera_get_object_handle_detail declaration is missing" >&2
        return 1
    }
    grep -q 'GP_OBJECT_HANDLE_DELETE_RESULT_DELETED' "${header}" || {
        echo "error: exact-handle delete result codes are missing" >&2
        return 1
    }
    grep -q 'gp_camera_file_delete_by_handle' "${header}" || {
        echo "error: gp_camera_file_delete_by_handle declaration is missing" >&2
        return 1
    }
    grep -q 'CameraFileDeleteByHandleFunc delete_file_by_handle;' "${header}" || {
        echo "error: CameraFunctions delete-by-handle slot is missing" >&2
        return 1
    }
    grep -q 'CameraListObjectHandleRefsFunc list_object_handle_refs;' "${header}" || {
        echo "error: CameraFunctions lightweight handle-ref slot is missing" >&2
        return 1
    }
    grep -q 'CameraGetObjectHandleDetailFunc get_object_handle_detail;' "${header}" || {
        echo "error: CameraFunctions object-detail slot is missing" >&2
        return 1
    }
    grep -q 'gp_camera_list_object_handles' "${symbols}" || {
        echo "error: gp_camera_list_object_handles is not exported" >&2
        return 1
    }
    grep -q 'gp_camera_object_handle_list_free' "${symbols}" || {
        echo "error: gp_camera_object_handle_list_free is not exported" >&2
        return 1
    }
    local symbol
    for symbol in gp_camera_list_object_handles gp_camera_object_handle_list_free gp_camera_file_get_by_handle gp_camera_get_device_serial gp_camera_list_object_handle_refs gp_camera_object_handle_ref_list_free gp_camera_get_object_handle_detail gp_camera_object_handle_detail_free gp_camera_file_delete_by_handle; do
        grep -q "^${symbol} (" "${source_root}/libgphoto2/gphoto2-camera.c" || {
            echo "error: ${symbol} has no frontend definition" >&2
            return 1
        }
        grep -q "^${symbol}\$" "${symbols}" || {
            echo "error: ${symbol} is not exported" >&2
            return 1
        }
    done
    grep -q 'gp_camera_file_get_by_handle' "${symbols}" || {
        echo "error: gp_camera_file_get_by_handle is not exported" >&2
        return 1
    }
    grep -q '^gp_camera_get_device_serial$' "${symbols}" || {
        echo "error: gp_camera_get_device_serial is not exported" >&2
        return 1
    }
    grep -q 'camera_list_object_handles' "${library}" || {
        echo "error: ptp2 list_object_handles callback is missing" >&2
        return 1
    }
    grep -q 'get_file_by_handle_func' "${library}" || {
        echo "error: ptp2 get_file_by_handle callback is missing" >&2
        return 1
    }
    grep -q 'camera_get_device_serial' "${library}" || {
        echo "error: ptp2 get_device_serial callback is missing" >&2
        return 1
    }
    grep -q 'camera_list_object_handle_refs' "${library}" || {
        echo "error: ptp2 lightweight handle-ref callback is missing" >&2
        return 1
    }
    grep -q 'camera_get_object_handle_detail' "${library}" || {
        echo "error: ptp2 object-detail callback is missing" >&2
        return 1
    }
    grep -q 'camera->functions->list_object_handle_refs = camera_list_object_handle_refs;' "${library}" || {
        echo "error: ptp2 lightweight handle-ref callback is not installed" >&2
        return 1
    }
    grep -q 'camera->functions->get_object_handle_detail = camera_get_object_handle_detail;' "${library}" || {
        echo "error: ptp2 object-detail callback is not installed" >&2
        return 1
    }
    grep -q 'delete_file_by_handle_func' "${library}" || {
        echo "error: ptp2 exact-handle delete callback is missing" >&2
        return 1
    }
    grep -q 'camera->functions->delete_file_by_handle = delete_file_by_handle_func;' "${library}" || {
        echo "error: ptp2 exact-handle delete callback is not installed" >&2
        return 1
    }
    verify_delete_callback || return 1
    verify_lightweight_listing_readonly || return 1
    grep -q 'camera->functions->get_device_serial = camera_get_device_serial;' "${library}" || {
        echo "error: ptp2 get_device_serial callback is not installed" >&2
        return 1
    }
    verify_serial_callback_readonly || return 1
    grep -q 'ptp_object_refresh' "${source_root}/camlibs/ptp2/ptp.c" || {
        echo "error: ptp_object_refresh is missing" >&2
        return 1
    }
    verify_used_pairing || return 1
    verify_no_nested_frontend_calls || return 1
}

if [ "${mode}" = "check" ]; then
    verify
    echo "object-handle patch verified"
    exit 0
fi

if grep -q 'gp_camera_list_object_handles' "${source_root}/gphoto2/gphoto2-camera.h"; then
    verify
    echo "object-handle patch already applied"
    exit 0
fi

patch -d "${source_root}" -p1 --dry-run < "${PATCH}" >/dev/null
patch -d "${source_root}" -p1 < "${PATCH}"
verify
echo "object-handle patch applied"
