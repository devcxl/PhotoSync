#!/usr/bin/env bash
#
# Static boundary gate for the read-only file API.
#
# The native session may enumerate folders, stream one original to a caller-owned staging
# file, and delete one exact handle through the versioned safe-delete extension. It must never
# use the path-based upstream delete, trigger the shutter, upload, or change camera
# configuration, and the download must use the fd-backed CameraFile API instead of buffering
# the image in memory.
set -euo pipefail
export LC_ALL=C

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SESSION_C="${ROOT}/src/main/cpp/gphoto2_session.c"

fail() {
    echo "error: $*" >&2
    exit 1
}

[ -f "${SESSION_C}" ] || fail "missing ${SESSION_C}"

forbidden=(
    gp_camera_capture
    gp_camera_capture_preview
    gp_camera_trigger_capture
    gp_camera_file_delete
    gp_camera_file_set_info
    gp_camera_folder_delete_all
    gp_camera_folder_remove_dir
    gp_camera_folder_make_dir
    gp_camera_folder_put_file
    gp_camera_set_config
    gp_camera_set_single_config
)

for symbol in "${forbidden[@]}"; do
    if grep -nE "\\b${symbol}[[:space:]]*\(" "${SESSION_C}"; then
        fail "gphoto2_session.c calls forbidden camera-mutating API ${symbol}"
    fi
done

grep -qE '\bgp_camera_file_get[[:space:]]*\(' "${SESSION_C}" \
    || fail "gphoto2_session.c is missing the original download call"
grep -qE '\bgp_camera_folder_list_files[[:space:]]*\(' "${SESSION_C}" \
    || fail "gphoto2_session.c is missing folder file enumeration"
grep -qE '\bgp_camera_folder_list_folders[[:space:]]*\(' "${SESSION_C}" \
    || fail "gphoto2_session.c is missing folder enumeration"
grep -q 'REFRESH_UNAVAILABLE' "${SESSION_C}" \
    || fail "gphoto2_session.c must report refresh unavailability explicitly"
if grep -nE '\bgp_filesystem_reset[[:space:]]*\(' "${SESSION_C}"; then
    fail "gp_filesystem_reset only clears the frontend view; ptp2 still caches folder handles"
fi
grep -qE '\bgp_file_new_from_fd[[:space:]]*\(' "${SESSION_C}" \
    || fail "gphoto2_session.c must stream through gp_file_new_from_fd"
grep -q 'O_CREAT' "${SESSION_C}" || fail "staging target is not created explicitly"
grep -q 'O_EXCL' "${SESSION_C}" || fail "staging target is not opened with O_EXCL"
grep -q 'O_NOFOLLOW' "${SESSION_C}" || fail "staging target is not opened with O_NOFOLLOW"

if grep -nE '\bgp_file_new[[:space:]]*\(' "${SESSION_C}"; then
    fail "gphoto2_session.c allocates an in-memory CameraFile; use the fd-backed constructor"
fi
if grep -nE '\bgp_file_(get|set)_data_and_size[[:space:]]*\(' "${SESSION_C}"; then
    fail "gphoto2_session.c buffers image bytes through gp_file data accessors"
fi

grep -q 'Java_cn_devcxl_photosync_gphoto_Gphoto2Native_sessionEnumerate' "${SESSION_C}" \
    || fail "missing sessionEnumerate JNI entry point"
grep -q 'Java_cn_devcxl_photosync_gphoto_Gphoto2Native_sessionDownload' "${SESSION_C}" \
    || fail "missing sessionDownload JNI entry point"
grep -q 'Java_cn_devcxl_photosync_gphoto_Gphoto2Native_sessionCancelDownload' "${SESSION_C}" \
    || fail "missing sessionCancelDownload JNI entry point"
grep -q 'Java_cn_devcxl_photosync_gphoto_Gphoto2Native_sessionDeleteObjectByHandle' "${SESSION_C}" \
    || fail "missing sessionDeleteObjectByHandle JNI entry point"
grep -qE '\bgp_camera_file_delete_by_handle[[:space:]]*\(' "${SESSION_C}" \
    || fail "gphoto2_session.c is missing the exact-handle delete call"
grep -q 'Java_cn_devcxl_photosync_gphoto_Gphoto2Native_sessionListObjectHandleRefs' "${SESSION_C}" \
    || fail "missing sessionListObjectHandleRefs JNI entry point"
grep -q 'Java_cn_devcxl_photosync_gphoto_Gphoto2Native_sessionGetObjectHandleDetail' "${SESSION_C}" \
    || fail "missing sessionGetObjectHandleDetail JNI entry point"
if grep -nE '\bgp_camera_get_object_handle_detail[[:space:]]*\(' "${SESSION_C}" >/dev/null; then
    grep -q 'gp_camera_object_handle_detail_free' "${SESSION_C}" \
        || fail "sessionGetObjectHandleDetail leaks the detail allocation"
fi

echo "native file boundary: read-only enumeration/download and exact-handle delete checks passed"
