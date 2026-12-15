#!/usr/bin/env bash
#
# Host-executable contract for the new gp_camera_* frontend entry points.
#
# The patched libgphoto2 frontend must pair CHECK_INIT's pc->used increment with exactly one
# CAMERA_UNUSED on every exit: success, NOT_SUPPORTED early return, callback error, and the
# CHECK_CLOSE/post_func failure path. A missing decrement leaves the camera permanently busy;
# a duplicate decrement underflows the counter. The upstream frontend keeps both invariants
# only by convention, so this script extracts the real function bodies from the patched source,
# compiles them against a mock Camera, and executes every exit path.
#
# Usage: test-libgphoto2-camera-refcount.sh <patched-libgphoto2-source-root>
set -euo pipefail
export LC_ALL=C

SOURCE_ROOT="${1:-}"
[ -n "${SOURCE_ROOT}" ] || {
    echo "usage: $0 <patched-libgphoto2-source-root>" >&2
    exit 2
}
CAMERA_C="${SOURCE_ROOT}/libgphoto2/gphoto2-camera.c"
[ -f "${CAMERA_C}" ] || {
    echo "error: missing ${CAMERA_C}" >&2
    exit 2
}

CC_BIN="${CC:-cc}"
command -v "${CC_BIN}" >/dev/null 2>&1 || {
    echo "error: host C compiler '${CC_BIN}' is required for the refcount contract" >&2
    exit 2
}

TMP="$(mktemp -d)"
cleanup() {
    rm -rf "${TMP}"
}
trap cleanup EXIT

python3 - "${CAMERA_C}" "${TMP}/refcount_contract.c" <<'PY'
import sys

source_path, output_path = sys.argv[1], sys.argv[2]
with open(source_path, "r", encoding="utf-8") as handle:
    source = handle.read()


def extract_function(text, name):
    marker = "\n" + name + " ("
    start = text.find(marker)
    if start < 0:
        raise SystemExit(f"error: missing function {name} in {source_path}")
    start += 1
    brace = text.find("{", start)
    if brace < 0:
        raise SystemExit(f"error: missing body for {name}")
    depth = 0
    for index in range(brace, len(text)):
        char = text[index]
        if char == "{":
            depth += 1
        elif char == "}":
            depth -= 1
            if depth == 0:
                return text[start : index + 1]
    raise SystemExit(f"error: unterminated function {name}")


list_body = extract_function(source, "gp_camera_list_object_handles")
refs_body = extract_function(source, "gp_camera_list_object_handle_refs")
detail_body = extract_function(source, "gp_camera_get_object_handle_detail")
get_body = extract_function(source, "gp_camera_file_get_by_handle")
delete_body = extract_function(source, "gp_camera_file_delete_by_handle")
serial_body = extract_function(source, "gp_camera_get_device_serial")

harness = r'''
#include <stdint.h>
#include <stdio.h>

enum {
    GP_OK = 0,
    GP_ERROR = -1,
    GP_ERROR_BAD_PARAMETERS = -2,
    GP_ERROR_NOT_SUPPORTED = -6,
    GP_ERROR_IO = -7,
    GP_ERROR_CAMERA_BUSY = -109
};

typedef struct _GPContext GPContext;
typedef struct _Camera Camera;
typedef struct _GPObjectHandleList GPObjectHandleList;
typedef struct _GPObjectHandle { char opaque; } GPObjectHandle;
typedef struct _GPObjectHandleRef { uint32_t handle; uint32_t storage_id; } GPObjectHandleRef;
typedef struct _GPObjectHandleRefList GPObjectHandleRefList;
#define GP_DEVICE_SERIAL_API_VERSION 1u
#define GP_OBJECT_HANDLE_DELETE_RESULT_DELETED 0
#define GP_OBJECT_HANDLE_DELETE_RESULT_PROTECTED 2
#define GP_OBJECT_HANDLE_DELETE_RESULT_UNKNOWN 5
typedef struct _GPDeviceSerial {
    uint32_t struct_size;
    uint32_t api_version;
    const char *buf;
    uint32_t len;
} GPDeviceSerial;
typedef struct _CameraFile { char opaque; } CameraFile;
typedef enum { GP_FILE_TYPE_NORMAL = 0 } CameraFileType;

typedef struct _MockPrivate {
    int used;
    int underflows;
} MockPrivate;

typedef struct _MockFunctions {
    int (*list_object_handles) (Camera *, const char *, GPObjectHandleList **, GPContext *);
    int (*get_file_by_handle) (Camera *, const GPObjectHandle *, CameraFileType, CameraFile *, GPContext *);
    int (*delete_file_by_handle) (Camera *, const GPObjectHandle *, GPContext *);
    int (*get_device_serial) (Camera *, GPDeviceSerial *, GPContext *);
    int (*list_object_handle_refs) (Camera *, const char *, GPObjectHandleRefList **, GPContext *);
    int (*get_object_handle_detail) (Camera *, uint32_t, uint32_t, GPObjectHandle **, GPContext *);
    int (*pre_func) (Camera *, GPContext *);
    int (*post_func) (Camera *, GPContext *);
} MockFunctions;

struct _Camera {
    MockPrivate *pc;
    MockFunctions *functions;
};

#define C_PARAMS(cond) do { if (!(cond)) return GP_ERROR_BAD_PARAMETERS; } while (0)

/* The real macro also exits/frees at zero; for this contract only the balance matters. */
#define CAMERA_UNUSED(c, ctx) do { \
    if ((c)->pc->used <= 0) \
        (c)->pc->underflows++; \
    (c)->pc->used--; \
} while (0)

#define CHECK_INIT(c, ctx) do { \
    if ((c)->pc->used) \
        return GP_ERROR_CAMERA_BUSY; \
    (c)->pc->used++; \
} while (0)

#define CHECK_OPEN(c, ctx) do { \
    if ((c)->functions->pre_func) { \
        int r2 = (c)->functions->pre_func ((c), (ctx)); \
        if (r2 < 0) { \
            CAMERA_UNUSED ((c), (ctx)); \
            return (r2); \
        } \
    } \
} while (0)

#define CHECK_CLOSE(c, ctx) do { \
    if ((c)->functions->post_func) { \
        int r3 = (c)->functions->post_func ((c), (ctx)); \
        if (r3 < 0) { \
            CAMERA_UNUSED ((c), (ctx)); \
            return (r3); \
        } \
    } \
} while (0)
'''

tests = r'''
static int list_calls, list_used_at_call, list_result;
static int refs_calls, refs_used_at_call, refs_result;
static int detail_calls, detail_used_at_call, detail_result;
static int get_calls, get_used_at_call, get_result;
static int delete_calls, delete_used_at_call, delete_result;
static int serial_calls, serial_used_at_call, serial_result;
static const char mock_serial_value[] = "4839201137";
static int pre_calls, pre_result, post_calls, post_result;
static int failures;

static int mock_list (Camera *camera, const char *storage_folder,
                      GPObjectHandleList **handles, GPContext *context)
{
    (void) storage_folder;
    (void) handles;
    (void) context;
    list_calls++;
    list_used_at_call = camera->pc->used;
    return list_result;
}

static int mock_refs (Camera *camera, const char *storage_folder,
                      GPObjectHandleRefList **refs, GPContext *context)
{
    (void) storage_folder;
    (void) refs;
    (void) context;
    refs_calls++;
    refs_used_at_call = camera->pc->used;
    return refs_result;
}

static int mock_detail (Camera *camera, uint32_t storage_id, uint32_t handle,
                        GPObjectHandle **detail, GPContext *context)
{
    (void) storage_id;
    (void) handle;
    (void) detail;
    (void) context;
    detail_calls++;
    detail_used_at_call = camera->pc->used;
    return detail_result;
}

static int mock_get (Camera *camera, const GPObjectHandle *expected, CameraFileType type,
                     CameraFile *file, GPContext *context)
{
    (void) expected;
    (void) type;
    (void) file;
    (void) context;
    get_calls++;
    get_used_at_call = camera->pc->used;
    return get_result;
}

static int mock_delete (Camera *camera, const GPObjectHandle *expected, GPContext *context)
{
    (void) expected;
    (void) context;
    delete_calls++;
    delete_used_at_call = camera->pc->used;
    return delete_result;
}

static int mock_serial (Camera *camera, GPDeviceSerial *serial, GPContext *context)
{
    (void) context;
    serial_calls++;
    serial_used_at_call = camera->pc->used;
    if (serial != NULL) {
        serial->buf = mock_serial_value;
        serial->len = (uint32_t) (sizeof (mock_serial_value) - 1);
    }
    return serial_result;
}

static int mock_pre (Camera *camera, GPContext *context)
{
    (void) camera;
    (void) context;
    pre_calls++;
    return pre_result;
}

static int mock_post (Camera *camera, GPContext *context)
{
    (void) camera;
    (void) context;
    post_calls++;
    return post_result;
}

static void reset_mocks (MockPrivate *priv, MockFunctions *functions)
{
    priv->used = 0;
    priv->underflows = 0;
    functions->list_object_handles = mock_list;
    functions->get_file_by_handle = mock_get;
    functions->delete_file_by_handle = mock_delete;
    functions->get_device_serial = mock_serial;
    functions->list_object_handle_refs = mock_refs;
    functions->get_object_handle_detail = mock_detail;
    functions->pre_func = mock_pre;
    functions->post_func = mock_post;
    list_calls = refs_calls = detail_calls = get_calls = delete_calls = serial_calls = pre_calls = post_calls = 0;
    list_used_at_call = refs_used_at_call = detail_used_at_call = get_used_at_call = delete_used_at_call = serial_used_at_call = -1;
    list_result = refs_result = detail_result = get_result = delete_result = serial_result = GP_OK;
    pre_result = post_result = GP_OK;
}

#define CHECK(cond, label) do { \
    if (!(cond)) { \
        fprintf (stderr, "FAIL: %s\n", label); \
        failures++; \
    } \
} while (0)

static void test_list_success (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandleList *handles = (GPObjectHandleList *) 1;
    int result;

    reset_mocks (&priv, &functions);
    result = gp_camera_list_object_handles (&camera, "/", &handles, NULL);
    CHECK (result == GP_OK, "list success returns GP_OK");
    CHECK (handles == NULL, "list success clears the output pointer before the callback");
    CHECK (priv.used == 0, "list success balances pc->used");
    CHECK (priv.underflows == 0, "list success does not decrement twice");
    CHECK (list_calls == 1 && list_used_at_call == 1, "list callback runs exactly once while open");
    CHECK (pre_calls == 1 && post_calls == 1, "list success runs pre and post exactly once");
}

static void test_list_repeated (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandleList *handles = NULL;

    reset_mocks (&priv, &functions);
    CHECK (gp_camera_list_object_handles (&camera, "/", &handles, NULL) == GP_OK,
           "first list call succeeds");
    CHECK (gp_camera_list_object_handles (&camera, "/", &handles, NULL) == GP_OK,
           "second list call is not reported as CAMERA_BUSY");
    CHECK (priv.used == 0, "repeated list calls leave pc->used balanced");
    CHECK (list_calls == 2, "repeated list calls reach the driver twice");
}

static void test_list_not_supported (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandleList *handles = NULL;
    int result;

    reset_mocks (&priv, &functions);
    functions.list_object_handles = NULL;
    result = gp_camera_list_object_handles (&camera, "/", &handles, NULL);
    CHECK (result == GP_ERROR_NOT_SUPPORTED, "list without callback returns NOT_SUPPORTED");
    CHECK (priv.used == 0, "list NOT_SUPPORTED balances pc->used");
    CHECK (priv.underflows == 0, "list NOT_SUPPORTED does not decrement twice");
    CHECK (post_calls == 1, "list NOT_SUPPORTED still runs post_func");
}

static void test_list_callback_error (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandleList *handles = NULL;
    int result;

    reset_mocks (&priv, &functions);
    list_result = GP_ERROR_IO;
    result = gp_camera_list_object_handles (&camera, "/", &handles, NULL);
    CHECK (result == GP_ERROR_IO, "list propagates the driver error");
    CHECK (priv.used == 0, "list driver error balances pc->used");
    CHECK (priv.underflows == 0, "list driver error does not decrement twice");
    CHECK (post_calls == 1, "list driver error still runs post_func");
}

static void test_list_pre_failure (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandleList *handles = NULL;
    int result;

    reset_mocks (&priv, &functions);
    pre_result = GP_ERROR_IO;
    result = gp_camera_list_object_handles (&camera, "/", &handles, NULL);
    CHECK (result == GP_ERROR_IO, "list propagates the pre_func error");
    CHECK (priv.used == 0, "list pre_func error balances pc->used");
    CHECK (priv.underflows == 0, "list pre_func error does not decrement twice");
    CHECK (list_calls == 0 && post_calls == 0, "list pre_func error does not call the driver");
}

static void test_list_post_failure (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandleList *handles = NULL;
    int result;

    reset_mocks (&priv, &functions);
    post_result = GP_ERROR_IO;
    result = gp_camera_list_object_handles (&camera, "/", &handles, NULL);
    CHECK (result == GP_ERROR_IO, "list propagates the post_func error");
    CHECK (priv.used == 0, "list post_func error balances pc->used");
    CHECK (priv.underflows == 0, "list post_func error does not decrement twice");
    CHECK (list_calls == 1 && post_calls == 1, "list post_func error follows a completed driver call");
}

static void test_list_busy (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandleList *handles = NULL;
    int result;

    reset_mocks (&priv, &functions);
    priv.used = 1;
    result = gp_camera_list_object_handles (&camera, "/", &handles, NULL);
    CHECK (result == GP_ERROR_CAMERA_BUSY, "list reports CAMERA_BUSY while another operation owns the camera");
    CHECK (priv.used == 1, "list CAMERA_BUSY does not touch the owner's count");
    CHECK (priv.underflows == 0, "list CAMERA_BUSY does not decrement");
}

static void test_list_bad_params (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    int result;

    reset_mocks (&priv, &functions);
    result = gp_camera_list_object_handles (&camera, "/", NULL, NULL);
    CHECK (result == GP_ERROR_BAD_PARAMETERS, "list rejects a NULL output pointer");
    CHECK (priv.used == 0, "list bad parameters never take the pc->used reference");
    CHECK (priv.underflows == 0, "list bad parameters do not decrement");
    CHECK (pre_calls == 0 && post_calls == 0, "list bad parameters do not open the port");
}

static void test_get_success (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandle expected;
    CameraFile file;
    int result;

    reset_mocks (&priv, &functions);
    result = gp_camera_file_get_by_handle (&camera, &expected, GP_FILE_TYPE_NORMAL, &file, NULL);
    CHECK (result == GP_OK, "get_by_handle success returns GP_OK");
    CHECK (priv.used == 0, "get_by_handle success balances pc->used");
    CHECK (priv.underflows == 0, "get_by_handle success does not decrement twice");
    CHECK (get_calls == 1 && get_used_at_call == 1, "get_by_handle callback runs exactly once while open");
    CHECK (pre_calls == 1 && post_calls == 1, "get_by_handle success runs pre and post exactly once");
}

static void test_get_not_supported (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandle expected;
    CameraFile file;
    int result;

    reset_mocks (&priv, &functions);
    functions.get_file_by_handle = NULL;
    result = gp_camera_file_get_by_handle (&camera, &expected, GP_FILE_TYPE_NORMAL, &file, NULL);
    CHECK (result == GP_ERROR_NOT_SUPPORTED, "get_by_handle without callback returns NOT_SUPPORTED");
    CHECK (priv.used == 0, "get_by_handle NOT_SUPPORTED balances pc->used");
    CHECK (priv.underflows == 0, "get_by_handle NOT_SUPPORTED does not decrement twice");
    CHECK (post_calls == 1, "get_by_handle NOT_SUPPORTED still runs post_func");
}

static void test_get_callback_error (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandle expected;
    CameraFile file;
    int result;

    reset_mocks (&priv, &functions);
    get_result = GP_ERROR_IO;
    result = gp_camera_file_get_by_handle (&camera, &expected, GP_FILE_TYPE_NORMAL, &file, NULL);
    CHECK (result == GP_ERROR_IO, "get_by_handle propagates the driver error");
    CHECK (priv.used == 0, "get_by_handle driver error balances pc->used");
    CHECK (priv.underflows == 0, "get_by_handle driver error does not decrement twice");
    CHECK (post_calls == 1, "get_by_handle driver error still runs post_func");
}

static void test_get_pre_failure (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandle expected;
    CameraFile file;
    int result;

    reset_mocks (&priv, &functions);
    pre_result = GP_ERROR_IO;
    result = gp_camera_file_get_by_handle (&camera, &expected, GP_FILE_TYPE_NORMAL, &file, NULL);
    CHECK (result == GP_ERROR_IO, "get_by_handle propagates the pre_func error");
    CHECK (priv.used == 0, "get_by_handle pre_func error balances pc->used");
    CHECK (priv.underflows == 0, "get_by_handle pre_func error does not decrement twice");
    CHECK (get_calls == 0 && post_calls == 0, "get_by_handle pre_func error does not call the driver");
}

static void test_get_post_failure (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandle expected;
    CameraFile file;
    int result;

    reset_mocks (&priv, &functions);
    post_result = GP_ERROR_IO;
    result = gp_camera_file_get_by_handle (&camera, &expected, GP_FILE_TYPE_NORMAL, &file, NULL);
    CHECK (result == GP_ERROR_IO, "get_by_handle propagates the post_func error");
    CHECK (priv.used == 0, "get_by_handle post_func error balances pc->used");
    CHECK (priv.underflows == 0, "get_by_handle post_func error does not decrement twice");
    CHECK (get_calls == 1 && post_calls == 1, "get_by_handle post_func error follows a completed driver call");
}

static void test_get_busy (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandle expected;
    CameraFile file;
    int result;

    reset_mocks (&priv, &functions);
    priv.used = 1;
    result = gp_camera_file_get_by_handle (&camera, &expected, GP_FILE_TYPE_NORMAL, &file, NULL);
    CHECK (result == GP_ERROR_CAMERA_BUSY, "get_by_handle reports CAMERA_BUSY while another operation owns the camera");
    CHECK (priv.used == 1, "get_by_handle CAMERA_BUSY does not touch the owner's count");
    CHECK (priv.underflows == 0, "get_by_handle CAMERA_BUSY does not decrement");
}

static void test_get_bad_params (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    CameraFile file;
    int result;

    reset_mocks (&priv, &functions);
    result = gp_camera_file_get_by_handle (&camera, NULL, GP_FILE_TYPE_NORMAL, &file, NULL);
    CHECK (result == GP_ERROR_BAD_PARAMETERS, "get_by_handle rejects a NULL expected row");
    CHECK (priv.used == 0, "get_by_handle bad parameters never take the pc->used reference");
    CHECK (priv.underflows == 0, "get_by_handle bad parameters do not decrement");
    CHECK (pre_calls == 0 && post_calls == 0, "get_by_handle bad parameters do not open the port");
}

static void test_refs_success (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandleRefList *refs = (GPObjectHandleRefList *) 1;
    int result;

    reset_mocks (&priv, &functions);
    result = gp_camera_list_object_handle_refs (&camera, "/", &refs, NULL);
    CHECK (result == GP_OK, "refs success returns GP_OK");
    CHECK (refs == NULL, "refs success clears the output pointer before the callback");
    CHECK (priv.used == 0, "refs success balances pc->used");
    CHECK (priv.underflows == 0, "refs success does not decrement twice");
    CHECK (refs_calls == 1 && refs_used_at_call == 1, "refs callback runs exactly once while open");
    CHECK (pre_calls == 1 && post_calls == 1, "refs success runs pre and post exactly once");
}

static void test_refs_not_supported (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandleRefList *refs = NULL;
    int result;

    reset_mocks (&priv, &functions);
    functions.list_object_handle_refs = NULL;
    result = gp_camera_list_object_handle_refs (&camera, "/", &refs, NULL);
    CHECK (result == GP_ERROR_NOT_SUPPORTED, "refs without callback returns NOT_SUPPORTED");
    CHECK (priv.used == 0, "refs NOT_SUPPORTED balances pc->used");
    CHECK (priv.underflows == 0, "refs NOT_SUPPORTED does not decrement twice");
    CHECK (post_calls == 1, "refs NOT_SUPPORTED still runs post_func");
}

static void test_refs_callback_error (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandleRefList *refs = NULL;
    int result;

    reset_mocks (&priv, &functions);
    refs_result = GP_ERROR_IO;
    result = gp_camera_list_object_handle_refs (&camera, "/", &refs, NULL);
    CHECK (result == GP_ERROR_IO, "refs propagates the driver error");
    CHECK (priv.used == 0, "refs driver error balances pc->used");
    CHECK (priv.underflows == 0, "refs driver error does not decrement twice");
    CHECK (post_calls == 1, "refs driver error still runs post_func");
}

static void test_refs_pre_failure (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandleRefList *refs = NULL;
    int result;

    reset_mocks (&priv, &functions);
    pre_result = GP_ERROR_IO;
    result = gp_camera_list_object_handle_refs (&camera, "/", &refs, NULL);
    CHECK (result == GP_ERROR_IO, "refs propagates the pre_func error");
    CHECK (priv.used == 0, "refs pre_func error balances pc->used");
    CHECK (priv.underflows == 0, "refs pre_func error does not decrement twice");
    CHECK (refs_calls == 0 && post_calls == 0, "refs pre_func error does not call the driver");
}

static void test_refs_post_failure (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandleRefList *refs = NULL;
    int result;

    reset_mocks (&priv, &functions);
    post_result = GP_ERROR_IO;
    result = gp_camera_list_object_handle_refs (&camera, "/", &refs, NULL);
    CHECK (result == GP_ERROR_IO, "refs propagates the post_func error");
    CHECK (priv.used == 0, "refs post_func error balances pc->used");
    CHECK (priv.underflows == 0, "refs post_func error does not decrement twice");
    CHECK (refs_calls == 1 && post_calls == 1, "refs post_func error follows a completed driver call");
}

static void test_refs_busy (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandleRefList *refs = NULL;
    int result;

    reset_mocks (&priv, &functions);
    priv.used = 1;
    result = gp_camera_list_object_handle_refs (&camera, "/", &refs, NULL);
    CHECK (result == GP_ERROR_CAMERA_BUSY, "refs reports CAMERA_BUSY while another operation owns the camera");
    CHECK (priv.used == 1, "refs CAMERA_BUSY does not touch the owner's count");
    CHECK (priv.underflows == 0, "refs CAMERA_BUSY does not decrement");
}

static void test_refs_bad_params (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    int result;

    reset_mocks (&priv, &functions);
    result = gp_camera_list_object_handle_refs (&camera, "/", NULL, NULL);
    CHECK (result == GP_ERROR_BAD_PARAMETERS, "refs rejects a NULL output pointer");
    CHECK (priv.used == 0, "refs bad parameters never take the pc->used reference");
    CHECK (priv.underflows == 0, "refs bad parameters do not decrement");
    CHECK (pre_calls == 0 && post_calls == 0, "refs bad parameters do not open the port");
}

static void test_detail_success (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandle *detail = (GPObjectHandle *) 1;
    int result;

    reset_mocks (&priv, &functions);
    result = gp_camera_get_object_handle_detail (&camera, 1, 2, &detail, NULL);
    CHECK (result == GP_OK, "detail success returns GP_OK");
    CHECK (detail == NULL, "detail success clears the output pointer before the callback");
    CHECK (priv.used == 0, "detail success balances pc->used");
    CHECK (priv.underflows == 0, "detail success does not decrement twice");
    CHECK (detail_calls == 1 && detail_used_at_call == 1, "detail callback runs exactly once while open");
    CHECK (pre_calls == 1 && post_calls == 1, "detail success runs pre and post exactly once");
}

static void test_detail_not_supported (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandle *detail = NULL;
    int result;

    reset_mocks (&priv, &functions);
    functions.get_object_handle_detail = NULL;
    result = gp_camera_get_object_handle_detail (&camera, 1, 2, &detail, NULL);
    CHECK (result == GP_ERROR_NOT_SUPPORTED, "detail without callback returns NOT_SUPPORTED");
    CHECK (priv.used == 0, "detail NOT_SUPPORTED balances pc->used");
    CHECK (priv.underflows == 0, "detail NOT_SUPPORTED does not decrement twice");
    CHECK (post_calls == 1, "detail NOT_SUPPORTED still runs post_func");
}

static void test_detail_callback_error (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandle *detail = NULL;
    int result;

    reset_mocks (&priv, &functions);
    detail_result = GP_ERROR_IO;
    result = gp_camera_get_object_handle_detail (&camera, 1, 2, &detail, NULL);
    CHECK (result == GP_ERROR_IO, "detail propagates the driver error");
    CHECK (priv.used == 0, "detail driver error balances pc->used");
    CHECK (priv.underflows == 0, "detail driver error does not decrement twice");
    CHECK (post_calls == 1, "detail driver error still runs post_func");
}

static void test_detail_pre_failure (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandle *detail = NULL;
    int result;

    reset_mocks (&priv, &functions);
    pre_result = GP_ERROR_IO;
    result = gp_camera_get_object_handle_detail (&camera, 1, 2, &detail, NULL);
    CHECK (result == GP_ERROR_IO, "detail propagates the pre_func error");
    CHECK (priv.used == 0, "detail pre_func error balances pc->used");
    CHECK (priv.underflows == 0, "detail pre_func error does not decrement twice");
    CHECK (detail_calls == 0 && post_calls == 0, "detail pre_func error does not call the driver");
}

static void test_detail_post_failure (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandle *detail = NULL;
    int result;

    reset_mocks (&priv, &functions);
    post_result = GP_ERROR_IO;
    result = gp_camera_get_object_handle_detail (&camera, 1, 2, &detail, NULL);
    CHECK (result == GP_ERROR_IO, "detail propagates the post_func error");
    CHECK (priv.used == 0, "detail post_func error balances pc->used");
    CHECK (priv.underflows == 0, "detail post_func error does not decrement twice");
    CHECK (detail_calls == 1 && post_calls == 1, "detail post_func error follows a completed driver call");
}

static void test_detail_busy (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandle *detail = NULL;
    int result;

    reset_mocks (&priv, &functions);
    priv.used = 1;
    result = gp_camera_get_object_handle_detail (&camera, 1, 2, &detail, NULL);
    CHECK (result == GP_ERROR_CAMERA_BUSY, "detail reports CAMERA_BUSY while another operation owns the camera");
    CHECK (priv.used == 1, "detail CAMERA_BUSY does not touch the owner's count");
    CHECK (priv.underflows == 0, "detail CAMERA_BUSY does not decrement");
}

static void test_detail_bad_params (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    int result;

    reset_mocks (&priv, &functions);
    result = gp_camera_get_object_handle_detail (&camera, 1, 2, NULL, NULL);
    CHECK (result == GP_ERROR_BAD_PARAMETERS, "detail rejects a NULL output pointer");
    CHECK (priv.used == 0, "detail bad parameters never take the pc->used reference");
    CHECK (priv.underflows == 0, "detail bad parameters do not decrement");
    CHECK (pre_calls == 0 && post_calls == 0, "detail bad parameters do not open the port");
}

static void test_delete_success (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandle expected;
    int result;

    reset_mocks (&priv, &functions);
    delete_result = GP_OBJECT_HANDLE_DELETE_RESULT_DELETED;
    result = gp_camera_file_delete_by_handle (&camera, &expected, NULL);
    CHECK (result == GP_OBJECT_HANDLE_DELETE_RESULT_DELETED, "delete success returns the driver result");
    CHECK (priv.used == 0, "delete success balances pc->used");
    CHECK (priv.underflows == 0, "delete success does not decrement twice");
    CHECK (delete_calls == 1 && delete_used_at_call == 1, "delete callback runs exactly once while open");
    CHECK (pre_calls == 1 && post_calls == 1, "delete success runs pre and post exactly once");
}

static void test_delete_not_supported (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandle expected;
    int result;

    reset_mocks (&priv, &functions);
    functions.delete_file_by_handle = NULL;
    result = gp_camera_file_delete_by_handle (&camera, &expected, NULL);
    CHECK (result == GP_ERROR_NOT_SUPPORTED, "delete without callback returns NOT_SUPPORTED");
    CHECK (priv.used == 0, "delete NOT_SUPPORTED balances pc->used");
    CHECK (priv.underflows == 0, "delete NOT_SUPPORTED does not decrement twice");
    CHECK (post_calls == 1, "delete NOT_SUPPORTED still runs post_func");
}

static void test_delete_driver_result (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandle expected;
    int result;

    reset_mocks (&priv, &functions);
    delete_result = GP_OBJECT_HANDLE_DELETE_RESULT_PROTECTED;
    result = gp_camera_file_delete_by_handle (&camera, &expected, NULL);
    CHECK (result == GP_OBJECT_HANDLE_DELETE_RESULT_PROTECTED, "delete propagates a distinct driver result");
    CHECK (priv.used == 0, "delete driver result balances pc->used");
    CHECK (priv.underflows == 0, "delete driver result does not decrement twice");
    CHECK (delete_calls == 1, "delete driver result reaches the driver once");
    CHECK (post_calls == 1, "delete driver result still runs post_func");
}

static void test_delete_pre_failure (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandle expected;
    int result;

    reset_mocks (&priv, &functions);
    pre_result = GP_ERROR_IO;
    result = gp_camera_file_delete_by_handle (&camera, &expected, NULL);
    CHECK (result == GP_ERROR_IO, "delete propagates the pre_func error");
    CHECK (priv.used == 0, "delete pre_func error balances pc->used");
    CHECK (priv.underflows == 0, "delete pre_func error does not decrement twice");
    CHECK (delete_calls == 0 && post_calls == 0, "delete pre_func error does not call the driver");
}

static void test_delete_post_failure (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandle expected;
    int result;

    reset_mocks (&priv, &functions);
    post_result = GP_ERROR_IO;
    result = gp_camera_file_delete_by_handle (&camera, &expected, NULL);
    CHECK (result == GP_ERROR_IO, "delete propagates the post_func error");
    CHECK (priv.used == 0, "delete post_func error balances pc->used");
    CHECK (priv.underflows == 0, "delete post_func error does not decrement twice");
    CHECK (delete_calls == 1 && post_calls == 1, "delete post_func error follows a completed driver call");
}

static void test_delete_busy (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPObjectHandle expected;
    int result;

    reset_mocks (&priv, &functions);
    priv.used = 1;
    result = gp_camera_file_delete_by_handle (&camera, &expected, NULL);
    CHECK (result == GP_ERROR_CAMERA_BUSY, "delete reports CAMERA_BUSY while another operation owns the camera");
    CHECK (priv.used == 1, "delete CAMERA_BUSY does not touch the owner's count");
    CHECK (priv.underflows == 0, "delete CAMERA_BUSY does not decrement");
    CHECK (delete_calls == 0, "delete CAMERA_BUSY does not reach the driver");
}

static void test_delete_bad_params (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    int result;

    reset_mocks (&priv, &functions);
    result = gp_camera_file_delete_by_handle (&camera, NULL, NULL);
    CHECK (result == GP_ERROR_BAD_PARAMETERS, "delete rejects a NULL expected row");
    CHECK (priv.used == 0, "delete bad parameters never take the pc->used reference");
    CHECK (priv.underflows == 0, "delete bad parameters do not decrement");
    CHECK (pre_calls == 0 && post_calls == 0, "delete bad parameters do not open the port");
}

static void init_serial (GPDeviceSerial *serial)
{
    serial->struct_size = 0;
    serial->api_version = 0;
    serial->buf = (const char *) 1;
    serial->len = 99;
}

static void test_serial_success (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPDeviceSerial serial;
    int result;

    reset_mocks (&priv, &functions);
    init_serial (&serial);
    result = gp_camera_get_device_serial (&camera, &serial, NULL);
    CHECK (result == GP_OK, "serial success returns GP_OK");
    CHECK (priv.used == 0, "serial success balances pc->used");
    CHECK (priv.underflows == 0, "serial success does not decrement twice");
    CHECK (serial_calls == 1 && serial_used_at_call == 1, "serial callback runs exactly once while open");
    CHECK (pre_calls == 1 && post_calls == 1, "serial success runs pre and post exactly once");
    CHECK (serial.struct_size == sizeof (serial) && serial.api_version == GP_DEVICE_SERIAL_API_VERSION,
           "serial success stamps the versioned struct");
    CHECK (serial.buf == mock_serial_value, "serial success exposes the borrowed cached buffer");
    CHECK (serial.len == sizeof (mock_serial_value) - 1, "serial success reports the buffer length");
}

static void test_serial_not_supported (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPDeviceSerial serial;
    int result;

    reset_mocks (&priv, &functions);
    functions.get_device_serial = NULL;
    init_serial (&serial);
    result = gp_camera_get_device_serial (&camera, &serial, NULL);
    CHECK (result == GP_ERROR_NOT_SUPPORTED, "serial without callback returns NOT_SUPPORTED");
    CHECK (priv.used == 0, "serial NOT_SUPPORTED balances pc->used");
    CHECK (priv.underflows == 0, "serial NOT_SUPPORTED does not decrement twice");
    CHECK (post_calls == 1, "serial NOT_SUPPORTED still runs post_func");
    CHECK (serial.buf == NULL && serial.len == 0, "serial NOT_SUPPORTED leaves an empty view");
}

static void test_serial_callback_error (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPDeviceSerial serial;
    int result;

    reset_mocks (&priv, &functions);
    serial_result = GP_ERROR_IO;
    init_serial (&serial);
    result = gp_camera_get_device_serial (&camera, &serial, NULL);
    CHECK (result == GP_ERROR_IO, "serial propagates the driver error");
    CHECK (priv.used == 0, "serial driver error balances pc->used");
    CHECK (priv.underflows == 0, "serial driver error does not decrement twice");
    CHECK (post_calls == 1, "serial driver error still runs post_func");
    CHECK (serial.buf == NULL && serial.len == 0, "serial driver error clears the output view");
}

static void test_serial_pre_failure (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPDeviceSerial serial;
    int result;

    reset_mocks (&priv, &functions);
    pre_result = GP_ERROR_IO;
    init_serial (&serial);
    result = gp_camera_get_device_serial (&camera, &serial, NULL);
    CHECK (result == GP_ERROR_IO, "serial propagates the pre_func error");
    CHECK (priv.used == 0, "serial pre_func error balances pc->used");
    CHECK (priv.underflows == 0, "serial pre_func error does not decrement twice");
    CHECK (serial_calls == 0 && post_calls == 0, "serial pre_func error does not call the driver");
}

static void test_serial_post_failure (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPDeviceSerial serial;
    int result;

    reset_mocks (&priv, &functions);
    post_result = GP_ERROR_IO;
    init_serial (&serial);
    result = gp_camera_get_device_serial (&camera, &serial, NULL);
    CHECK (result == GP_ERROR_IO, "serial propagates the post_func error");
    CHECK (priv.used == 0, "serial post_func error balances pc->used");
    CHECK (priv.underflows == 0, "serial post_func error does not decrement twice");
    CHECK (serial_calls == 1 && post_calls == 1, "serial post_func error follows a completed driver call");
}

static void test_serial_busy (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    GPDeviceSerial serial;
    int result;

    reset_mocks (&priv, &functions);
    priv.used = 1;
    init_serial (&serial);
    result = gp_camera_get_device_serial (&camera, &serial, NULL);
    CHECK (result == GP_ERROR_CAMERA_BUSY, "serial reports CAMERA_BUSY while another operation owns the camera");
    CHECK (priv.used == 1, "serial CAMERA_BUSY does not touch the owner's count");
    CHECK (priv.underflows == 0, "serial CAMERA_BUSY does not decrement");
}

static void test_serial_bad_params (void)
{
    MockPrivate priv;
    MockFunctions functions;
    Camera camera = { &priv, &functions };
    int result;

    reset_mocks (&priv, &functions);
    result = gp_camera_get_device_serial (&camera, NULL, NULL);
    CHECK (result == GP_ERROR_BAD_PARAMETERS, "serial rejects a NULL output struct");
    CHECK (priv.used == 0, "serial bad parameters never take the pc->used reference");
    CHECK (priv.underflows == 0, "serial bad parameters do not decrement");
    CHECK (pre_calls == 0 && post_calls == 0, "serial bad parameters do not open the port");
}

int main (void)
{
    test_list_success ();
    test_list_repeated ();
    test_list_not_supported ();
    test_list_callback_error ();
    test_list_pre_failure ();
    test_list_post_failure ();
    test_list_busy ();
    test_list_bad_params ();
    test_refs_success ();
    test_refs_not_supported ();
    test_refs_callback_error ();
    test_refs_pre_failure ();
    test_refs_post_failure ();
    test_refs_busy ();
    test_refs_bad_params ();
    test_detail_success ();
    test_detail_not_supported ();
    test_detail_callback_error ();
    test_detail_pre_failure ();
    test_detail_post_failure ();
    test_detail_busy ();
    test_detail_bad_params ();
    test_get_success ();
    test_get_not_supported ();
    test_get_callback_error ();
    test_get_pre_failure ();
    test_get_post_failure ();
    test_get_busy ();
    test_get_bad_params ();
    test_delete_success ();
    test_delete_not_supported ();
    test_delete_driver_result ();
    test_delete_pre_failure ();
    test_delete_post_failure ();
    test_delete_busy ();
    test_delete_bad_params ();
    test_serial_success ();
    test_serial_not_supported ();
    test_serial_callback_error ();
    test_serial_pre_failure ();
    test_serial_post_failure ();
    test_serial_busy ();
    test_serial_bad_params ();

    if (failures) {
        fprintf (stderr, "%d refcount contract assertion(s) failed\n", failures);
        return 1;
    }
    printf ("camera frontend refcount contract: all exit paths balanced\n");
    return 0;
}
'''

with open(output_path, "w", encoding="utf-8") as handle:
    handle.write(harness)
    handle.write("\nstatic int\n")
    handle.write(list_body)
    handle.write("\n\nstatic int\n")
    handle.write(refs_body)
    handle.write("\n\nstatic int\n")
    handle.write(detail_body)
    handle.write("\n\nstatic int\n")
    handle.write(get_body)
    handle.write("\n\nstatic int\n")
    handle.write(delete_body)
    handle.write("\n\nstatic int\n")
    handle.write(serial_body)
    handle.write("\n")
    handle.write(tests)
PY

"${CC_BIN}" -std=c11 -Wall -Wextra -Werror -O1 \
    -o "${TMP}/refcount_contract" "${TMP}/refcount_contract.c"
"${TMP}/refcount_contract"
