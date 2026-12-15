/*
 * Android fd handoff for the gphoto2 camera session.
 *
 * The Kotlin layer owns UsbManager authorization and keeps UsbDeviceConnection alive until
 * sessionClose() returns. This file performs the serial libgphoto2 calls and reports typed
 * frames. It enumerates and downloads originals, and can delete one exact handle after the
 * caller supplies the expected row; it never triggers the shutter or changes configuration.
 */
#include <jni.h>

#include <gphoto2/gphoto2.h>
#include <gphoto2/gphoto2-port.h>

#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "gphoto2_event_codec.h"

#define MAX_STORAGES 16
#define MAX_ENUMERATION_DEPTH 32
#define MAX_EVENT_WAIT_MS 30000
#define MAX_EVENT_HEX_BYTES 1024
#define MAX_SERIAL_BYTES 512

enum {
    SERIAL_STATUS_UNAVAILABLE = 0,
    SERIAL_STATUS_PRESENT = 1,
    SERIAL_STATUS_TOO_LONG = 2,
    SERIAL_STATUS_INVALID = 3
};

typedef struct {
    char *data;
    size_t length;
    size_t capacity;
    int failed;
} text_buffer;

typedef struct {
    char label[256];
    char description[256];
    char base_directory[256];
    int read_only;
    uint64_t capacity_kb;
    uint64_t free_kb;
} storage_info;

typedef struct {
    char model[128];
    unsigned char serial[MAX_SERIAL_BYTES];
    uint32_t serial_len;
    int serial_status;
    int storage_supported;
    int storage_count;
    storage_info storages[MAX_STORAGES];
} session_info;

static Camera *session_camera = NULL;
static GPContext *session_context = NULL;
static session_info session_details;
static int session_details_valid = 0;
static int external_fd_consumed = 0;

/* Set by sessionCancelDownload() from another thread and read by the GPContext callback. */
static atomic_int transfer_cancel_requested = 0;
static float transfer_progress_target = 0.0f;
static uint64_t transfer_total_bytes = 0;
static JavaVM *cached_vm = NULL;
static jobject transfer_listener = NULL;
static jmethodID transfer_listener_progress = NULL;

static int buffer_reserve(text_buffer *buffer, size_t extra)
{
    size_t required;
    size_t capacity;
    char *grown;

    if (buffer->failed) {
        return 0;
    }
    required = buffer->length + extra + 1;
    if (required <= buffer->capacity) {
        return 1;
    }
    capacity = buffer->capacity == 0 ? 512 : buffer->capacity;
    while (capacity < required) {
        if (capacity > (size_t)-1 / 2) {
            buffer->failed = 1;
            return 0;
        }
        capacity *= 2;
    }
    grown = realloc(buffer->data, capacity);
    if (grown == NULL) {
        buffer->failed = 1;
        return 0;
    }
    buffer->data = grown;
    buffer->capacity = capacity;
    return 1;
}

static void buffer_append(text_buffer *buffer, const char *format, ...)
{
    va_list args;
    int written;
    size_t available;

    if (!buffer_reserve(buffer, 256)) {
        return;
    }
    available = buffer->capacity - buffer->length;
    va_start(args, format);
    written = vsnprintf(buffer->data + buffer->length, available, format, args);
    va_end(args);
    if (written < 0) {
        buffer->failed = 1;
        return;
    }
    if ((size_t)written >= available) {
        if (!buffer_reserve(buffer, (size_t)written + 1)) {
            return;
        }
        available = buffer->capacity - buffer->length;
        va_start(args, format);
        written = vsnprintf(buffer->data + buffer->length, available, format, args);
        va_end(args);
        if (written < 0 || (size_t)written >= available) {
            buffer->failed = 1;
            return;
        }
    }
    buffer->length += (size_t)written;
}

static void buffer_append_sanitized(text_buffer *buffer, const char *prefix, const char *value)
{
    const unsigned char *cursor = (const unsigned char *)value;

    buffer_append(buffer, "%s", prefix);
    for (; cursor != NULL && *cursor != '\0'; cursor++) {
        if (*cursor == '\n' || *cursor == '\r' || *cursor == '\t' || *cursor == '|') {
            buffer_append(buffer, " ");
        } else if (*cursor < 0x20) {
            buffer_append(buffer, "?");
        } else {
            buffer_append(buffer, "%c", (char)*cursor);
        }
    }
    buffer_append(buffer, "\n");
}

static void append_error(text_buffer *buffer, int code, const char *reason)
{
    buffer_append(buffer, "ERROR\ncode=%d\n", code);
    buffer_append_sanitized(buffer, "reason=", reason != NULL ? reason : "native session failed");
}

/*
 * Classify a failed download for the import loop without exposing a raw gphoto code map to
 * every caller. Only codes that clearly mean "retry later", "object gone" or "link unusable"
 * are promoted; everything else stays OTHER and is treated as a normal transfer failure.
 */
static const char *download_failure_kind(int code, int fsync_error)
{
    if (fsync_error != 0) {
        return "local_io";
    }
    switch (code) {
    case GP_ERROR_CAMERA_BUSY:
    case GP_ERROR_TIMEOUT:
    case GP_ERROR_IO_LOCK:
        return "busy";
    case GP_ERROR_FILE_NOT_FOUND:
    case GP_ERROR_DIRECTORY_NOT_FOUND:
        return "missing";
    case GP_ERROR_IO:
    case GP_ERROR_IO_INIT:
    case GP_ERROR_IO_READ:
    case GP_ERROR_IO_USB_CLEAR_HALT:
    case GP_ERROR_IO_USB_FIND:
    case GP_ERROR_IO_USB_CLAIM:
        return "link_lost";
    case GP_ERROR_NO_SPACE:
        return "local_io";
    default:
        return "other";
    }
}

/* Percent-encode separators and control bytes so file names cannot split the line protocol. */
static void buffer_append_hex(text_buffer *buffer, const char *value)
{
    const unsigned char *cursor = (const unsigned char *)value;

    for (; cursor != NULL && *cursor != '\0'; cursor++) {
        buffer_append(buffer, "%02X", *cursor);
    }
}

static int hex_nibble(char value)
{
    if (value >= '0' && value <= '9') return value - '0';
    if (value >= 'a' && value <= 'f') return value - 'a' + 10;
    if (value >= 'A' && value <= 'F') return value - 'A' + 10;
    return -1;
}

static char *decode_hex_string(const char *hex)
{
    size_t length;
    size_t index;
    char *decoded;

    if (hex == NULL) return NULL;
    length = strlen(hex);
    if (length == 0 || (length & 1u) != 0 || length > 8192u) return NULL;
    decoded = calloc(length / 2 + 1, 1);
    if (decoded == NULL) return NULL;
    for (index = 0; index < length; index += 2) {
        int high = hex_nibble(hex[index]);
        int low = hex_nibble(hex[index + 1]);
        if (high < 0 || low < 0) {
            free(decoded);
            return NULL;
        }
        decoded[index / 2] = (char)((high << 4) | low);
    }
    return decoded;
}

static void buffer_append_encoded(text_buffer *buffer, const char *value)
{
    const unsigned char *cursor = (const unsigned char *)value;

    for (; cursor != NULL && *cursor != '\0'; cursor++) {
        unsigned char byte = *cursor;
        if (byte == '%' || byte == '|' || byte == '\n' || byte == '\r' || byte < 0x20 ||
            byte == 0x7f) {
            buffer_append(buffer, "%%%02X", byte);
        } else {
            buffer_append(buffer, "%c", (char)byte);
        }
    }
}

static void append_failure(
    text_buffer *buffer, const char *stage, int storage_index,
    const char *folder, const char *file_name, int code, const char *reason)
{
    buffer_append(buffer, "failure=%s|%d|", stage, storage_index);
    buffer_append_encoded(buffer, folder != NULL ? folder : "");
    buffer_append(buffer, "|");
    buffer_append_encoded(buffer, file_name != NULL ? file_name : "");
    buffer_append(buffer, "|%d|", code);
    buffer_append_encoded(buffer, reason != NULL ? reason : "native gphoto2 call failed");
    buffer_append(buffer, "\n");
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved)
{
    (void)reserved;
    cached_vm = vm;
    return JNI_VERSION_1_6;
}

static void notify_progress(uint64_t bytes, uint64_t total)
{
    JNIEnv *env = NULL;

    if (transfer_listener == NULL || transfer_listener_progress == NULL || cached_vm == NULL) {
        return;
    }
    if ((*cached_vm)->GetEnv(cached_vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        return;
    }
    (*env)->CallVoidMethod(env, transfer_listener, transfer_listener_progress,
                           (jlong)bytes, (jlong)total);
    if ((*env)->ExceptionCheck(env)) {
        /*
         * The listener is a reporting sink. Its exception must not abort an in-flight camera
         * transfer or escape into libgphoto2; the transfer result remains authoritative.
         */
        (*env)->ExceptionClear(env);
    }
}

static unsigned int transfer_progress_start(
    GPContext *context, float target, const char *text, void *data)
{
    (void)context;
    (void)text;
    (void)data;
    transfer_progress_target = target;
    notify_progress(0, transfer_total_bytes);
    return 1;
}

static void transfer_progress_update(
    GPContext *context, unsigned int id, float current, void *data)
{
    uint64_t bytes;

    (void)context;
    (void)id;
    (void)data;
    if (transfer_progress_target > 0.0f && transfer_total_bytes > 0) {
        bytes = (uint64_t)(((double)current / (double)transfer_progress_target) *
                           (double)transfer_total_bytes);
        if (bytes > transfer_total_bytes) {
            bytes = transfer_total_bytes;
        }
    } else {
        /* Unknown size: report 0/0 so the UI can show an indeterminate transfer. */
        bytes = 0;
    }
    notify_progress(bytes, transfer_total_bytes);
}

static void transfer_progress_stop(GPContext *context, unsigned int id, void *data)
{
    (void)context;
    (void)id;
    (void)data;
}

static GPContextFeedback transfer_cancel(GPContext *context, void *data)
{
    (void)context;
    (void)data;
    return atomic_load(&transfer_cancel_requested) != 0 ? GP_CONTEXT_FEEDBACK_CANCEL
                                                        : GP_CONTEXT_FEEDBACK_OK;
}

/*
 * Open failures must say whether the external fd may already be owned by libgphoto2.
 *
 * `fd_consumed=1` means "possibly consumed": after the fd reaches gp_port_usb_set_sys_device
 * (even if that call fails) upstream may already have cached it, so a retry could reuse a
 * stale descriptor. Only pre-injection validation failures may report 0. A frame without the
 * field is treated as possibly consumed by Kotlin, so uncertainty never reopens the fd.
 */
static void append_open_error(
    text_buffer *buffer, int code, const char *reason, int maybe_consumed)
{
    append_error(buffer, code, reason);
    buffer_append(buffer, "fd_consumed=%d\n", maybe_consumed ? 1 : 0);
}

/*
 * NewStringUTF accepts modified UTF-8 only. Camera-supplied model/storage text is copied
 * byte-for-byte, and copy_sanitized can also truncate in the middle of a sequence, so an
 * invalid or incomplete byte would otherwise reach ART verbatim and can abort the process.
 *
 * Valid 1-3 byte sequences are kept, which preserves normal non-ASCII camera text. Every
 * invalid lead byte, bad continuation, overlong form, surrogate and 4-byte sequence is
 * folded to '?'; the rewrite only shrinks the buffer, so it can run in place.
 */
static void sanitize_utf8_for_jni(char *text)
{
    unsigned char *read = (unsigned char *)text;
    unsigned char *write = (unsigned char *)text;

    while (*read != '\0') {
        unsigned char lead = *read;
        size_t length;
        unsigned int codepoint;
        size_t index;
        int valid = 1;

        if (lead < 0x80) {
            *write++ = lead;
            read++;
            continue;
        }
        if ((lead & 0xE0) == 0xC0) {
            length = 2;
            codepoint = (unsigned int)(lead & 0x1F);
        } else if ((lead & 0xF0) == 0xE0) {
            length = 3;
            codepoint = (unsigned int)(lead & 0x0F);
        } else {
            *write++ = '?';
            read++;
            continue;
        }
        for (index = 1; index < length; index++) {
            unsigned char continuation = read[index];
            if (continuation == '\0' || (continuation & 0xC0) != 0x80) {
                valid = 0;
                break;
            }
            codepoint = (codepoint << 6) | (unsigned int)(continuation & 0x3F);
        }
        if (!valid ||
            (length == 2 && codepoint < 0x80) ||
            (length == 3 && codepoint < 0x800) ||
            (codepoint >= 0xD800 && codepoint <= 0xDFFF)) {
            /* Advance one byte on failure so a truncated sequence loses only its lead here. */
            *write++ = '?';
            read++;
            continue;
        }
        /* write can be the same address as read while no byte has been dropped yet. */
        memmove(write, read, length);
        write += length;
        read += length;
    }
    *write = '\0';
}

static void cleanup_session(void)
{
    if (session_camera != NULL) {
        gp_camera_unref(session_camera);
        session_camera = NULL;
    }
    if (session_context != NULL) {
        gp_context_unref(session_context);
        session_context = NULL;
    }
    session_details_valid = 0;
    memset(&session_details, 0, sizeof(session_details));
}

static void close_open_session(void)
{
    if (session_camera != NULL) {
        /* Best effort: the caller is already getting an open failure, but the port must be
           released before the Android fd owner closes it. */
        gp_camera_exit(session_camera, session_context);
    }
    cleanup_session();
}

static void copy_sanitized_n(char *destination, size_t size, const char *source, size_t length)
{
    size_t index = 0;

    if (size == 0) {
        return;
    }
    if (source == NULL) {
        destination[0] = '\0';
        return;
    }
    for (; index < length && index + 1 < size; index++) {
        unsigned char value = (unsigned char)source[index];
        destination[index] = (value == '\n' || value == '\r' || value == '\t' || value == '|' ||
                              value < 0x20)
                                ? ' '
                                : (char)value;
    }
    destination[index] = '\0';
}

static void copy_sanitized(char *destination, size_t size, const char *source)
{
    if (size == 0) {
        return;
    }
    if (source == NULL) {
        destination[0] = '\0';
        return;
    }
    copy_sanitized_n(destination, size, source, strlen(source));
}

/*
 * Read the already-cached PTP DeviceInfo.SerialNumber through the versioned read-only
 * extension. The bytes are copied losslessly into a bounded buffer and encoded as hex in the
 * frame; an oversized, inconsistent or NUL-containing value is reported as unavailable
 * instead of being truncated or sanitized into a colliding key.
 */
static void load_device_serial(void)
{
    GPDeviceSerial serial;
    int result;

    memset(&serial, 0, sizeof(serial));
    session_details.serial_len = 0;
    session_details.serial_status = SERIAL_STATUS_UNAVAILABLE;
    result = gp_camera_get_device_serial(session_camera, &serial, session_context);
    if (result < GP_OK || serial.buf == NULL || serial.len == 0) {
        return;
    }
    if (serial.len > MAX_SERIAL_BYTES) {
        session_details.serial_status = SERIAL_STATUS_TOO_LONG;
        return;
    }
    if (memchr(serial.buf, '\0', serial.len) != NULL ||
        serial.buf[serial.len] != '\0') {
        session_details.serial_status = SERIAL_STATUS_INVALID;
        return;
    }
    memcpy(session_details.serial, serial.buf, serial.len);
    session_details.serial_len = serial.len;
    session_details.serial_status = SERIAL_STATUS_PRESENT;
}

static int load_session_details(text_buffer *output)
{
    CameraAbilities abilities;
    CameraStorageInformation *storages = NULL;
    int storage_count = 0;
    int result;
    int index;

    memset(&session_details, 0, sizeof(session_details));
    memset(&abilities, 0, sizeof(abilities));
    result = gp_camera_get_abilities(session_camera, &abilities);
    if (result < GP_OK) {
        append_error(output, result, gp_result_as_string(result));
        return 0;
    }
    copy_sanitized(session_details.model, sizeof(session_details.model), abilities.model);
    if (session_details.model[0] == '\0') {
        append_error(output, GP_ERROR, "camera model is unavailable");
        return 0;
    }
    load_device_serial();

    result = gp_camera_get_storageinfo(session_camera, &storages, &storage_count, session_context);
    if (result == GP_ERROR_NOT_SUPPORTED) {
        session_details.storage_supported = 0;
        session_details.storage_count = 0;
        return 1;
    }
    if (result < GP_OK) {
        free(storages);
        append_error(output, result, gp_result_as_string(result));
        return 0;
    }
    if (storage_count < 0 || storage_count > MAX_STORAGES) {
        free(storages);
        append_error(output, GP_ERROR, "camera reported an unsupported storage count");
        return 0;
    }
    session_details.storage_supported = 1;
    session_details.storage_count = storage_count;
    for (index = 0; index < storage_count; index++) {
        CameraStorageInformation *source = &storages[index];
        storage_info *destination = &session_details.storages[index];
        copy_sanitized(destination->label, sizeof(destination->label),
                       (source->fields & GP_STORAGEINFO_LABEL) ? source->label : "");
        copy_sanitized(destination->description, sizeof(destination->description),
                       (source->fields & GP_STORAGEINFO_DESCRIPTION) ? source->description : "");
        copy_sanitized(destination->base_directory, sizeof(destination->base_directory),
                       (source->fields & GP_STORAGEINFO_BASE) ? source->basedir : "");
        destination->read_only = ((source->fields & GP_STORAGEINFO_ACCESS) &&
                                  source->access != GP_STORAGEINFO_AC_READWRITE)
                                     ? 1
                                     : 0;
        destination->capacity_kb = (source->fields & GP_STORAGEINFO_MAXCAPACITY)
                                       ? source->capacitykbytes
                                       : 0;
        destination->free_kb = (source->fields & GP_STORAGEINFO_FREESPACEKBYTES)
                                   ? source->freekbytes
                                   : 0;
    }
    free(storages);
    return 1;
}

static void write_session_info(text_buffer *output)
{
    int index;
    uint32_t serial_index;
    buffer_append(output, "OK\n");
    buffer_append_sanitized(output, "model=", session_details.model);
    switch (session_details.serial_status) {
    case SERIAL_STATUS_PRESENT:
        buffer_append(output, "serial_status=present\n");
        buffer_append(output, "serial_length=%u\n", session_details.serial_len);
        buffer_append(output, "serial_hex=");
        for (serial_index = 0; serial_index < session_details.serial_len; serial_index++) {
            buffer_append(output, "%02X", session_details.serial[serial_index]);
        }
        buffer_append(output, "\n");
        break;
    case SERIAL_STATUS_TOO_LONG:
        buffer_append(output, "serial_status=too_long\n");
        break;
    case SERIAL_STATUS_INVALID:
        buffer_append(output, "serial_status=invalid\n");
        break;
    default:
        buffer_append(output, "serial_status=unavailable\n");
        break;
    }
    buffer_append(output, "storage_supported=%d\n", session_details.storage_supported);
    for (index = 0; index < session_details.storage_count; index++) {
        storage_info *storage = &session_details.storages[index];
        buffer_append(output, "storage=");
        buffer_append_sanitized(output, "", storage->label);
        /* replace the trailing newline from append_sanitized with the separator */
        if (output->length > 0 && output->data[output->length - 1] == '\n') {
            output->length--;
            output->data[output->length] = '\0';
        }
        buffer_append(output, "|");
        buffer_append_sanitized(output, "", storage->description);
        if (output->length > 0 && output->data[output->length - 1] == '\n') {
            output->length--;
            output->data[output->length] = '\0';
        }
        buffer_append(output, "|");
        buffer_append_sanitized(output, "", storage->base_directory);
        if (output->length > 0 && output->data[output->length - 1] == '\n') {
            output->length--;
            output->data[output->length] = '\0';
        }
        buffer_append(output, "|%d|%llu|%llu\n", storage->read_only,
                      (unsigned long long)storage->capacity_kb,
                      (unsigned long long)storage->free_kb);
    }
}

typedef struct {
    char **items;
    int count;
    int capacity;
} folder_set;

static int folder_set_add(folder_set *set, const char *path, int *added)
{
    int index;

    *added = 0;
    for (index = 0; index < set->count; index++) {
        if (strcmp(set->items[index], path) == 0) {
            return 1;
        }
    }
    if (set->count == set->capacity) {
        int capacity = set->capacity == 0 ? 16 : set->capacity * 2;
        char **grown = realloc(set->items, (size_t)capacity * sizeof(char *));
        if (grown == NULL) {
            return 0;
        }
        set->items = grown;
        set->capacity = capacity;
    }
    set->items[set->count] = strdup(path);
    if (set->items[set->count] == NULL) {
        return 0;
    }
    set->count++;
    *added = 1;
    return 1;
}

static void folder_set_free(folder_set *set)
{
    int index;

    for (index = 0; index < set->count; index++) {
        free(set->items[index]);
    }
    free(set->items);
    set->items = NULL;
    set->count = 0;
    set->capacity = 0;
}

static void append_file_row(
    text_buffer *output, int storage_index, const char *folder, const char *name,
    int have_size, uint64_t size, int have_mtime, time_t mtime, const char *mime)
{
    buffer_append(output, "file=%d|", storage_index);
    buffer_append_encoded(output, folder);
    buffer_append(output, "|");
    buffer_append_encoded(output, name);
    buffer_append(output, "|");
    if (have_size) {
        buffer_append(output, "%llu", (unsigned long long)size);
    }
    buffer_append(output, "|");
    if (have_mtime) {
        buffer_append(output, "%lld", (long long)mtime);
    }
    buffer_append(output, "|");
    if (mime != NULL) {
        buffer_append_encoded(output, mime);
    }
    buffer_append(output, "\n");
}

static void enumerate_folder(
    int storage_index, const char *folder, int depth, folder_set *visited,
    text_buffer *output, int *failed)
{
    CameraList *list = NULL;
    int result;
    int count;
    int index;
    int added;

    if (depth > MAX_ENUMERATION_DEPTH) {
        append_failure(output, "folder_files", storage_index, folder, NULL, GP_ERROR,
                       "folder nesting exceeds the safe limit");
        *failed = 1;
        return;
    }
    if (!folder_set_add(visited, folder, &added)) {
        append_failure(output, "folder_files", storage_index, folder, NULL, GP_ERROR,
                       "out of memory while tracking folders");
        *failed = 1;
        return;
    }
    if (!added) {
        return;
    }

    result = gp_list_new(&list);
    if (result < GP_OK) {
        append_failure(output, "folder_files", storage_index, folder, NULL, result,
                       gp_result_as_string(result));
        *failed = 1;
        return;
    }
    result = gp_camera_folder_list_files(session_camera, folder, list, session_context);
    if (result < GP_OK) {
        append_failure(output, "folder_files", storage_index, folder, NULL, result,
                       gp_result_as_string(result));
        *failed = 1;
    } else {
        count = gp_list_count(list);
        if (count < 0) {
            append_failure(output, "folder_files", storage_index, folder, NULL, count,
                           gp_result_as_string(count));
            *failed = 1;
        }
        for (index = 0; index < count; index++) {
            const char *name = NULL;
            CameraFileInfo info;
            char mime[64];
            int info_result;

            if (gp_list_get_name(list, index, &name) < GP_OK || name == NULL) {
                append_failure(output, "folder_files", storage_index, folder, NULL, GP_ERROR,
                               "could not read a listed file name");
                *failed = 1;
                continue;
            }
            memset(&info, 0, sizeof(info));
            memset(mime, 0, sizeof(mime));
            info_result = gp_camera_file_get_info(session_camera, folder, name, &info,
                                                  session_context);
            if (info_result < GP_OK) {
                append_failure(output, "file_info", storage_index, folder, name, info_result,
                               gp_result_as_string(info_result));
                *failed = 1;
            } else if ((info.file.fields & GP_FILE_INFO_TYPE) != 0) {
                strncpy(mime, info.file.type, sizeof(mime) - 1);
            }
            append_file_row(
                output, storage_index, folder, name,
                (info.file.fields & GP_FILE_INFO_SIZE) != 0, info.file.size,
                (info.file.fields & GP_FILE_INFO_MTIME) != 0, info.file.mtime,
                mime[0] != '\0' ? mime : NULL);
        }
    }
    gp_list_free(list);
    list = NULL;

    result = gp_list_new(&list);
    if (result < GP_OK) {
        append_failure(output, "folder_folders", storage_index, folder, NULL, result,
                       gp_result_as_string(result));
        *failed = 1;
        return;
    }
    result = gp_camera_folder_list_folders(session_camera, folder, list, session_context);
    if (result < GP_OK) {
        append_failure(output, "folder_folders", storage_index, folder, NULL, result,
                       gp_result_as_string(result));
        *failed = 1;
    } else {
        count = gp_list_count(list);
        if (count < 0) {
            append_failure(output, "folder_folders", storage_index, folder, NULL, count,
                           gp_result_as_string(count));
            *failed = 1;
        }
        for (index = 0; index < count; index++) {
            const char *child = NULL;
            char *child_path;

            if (gp_list_get_name(list, index, &child) < GP_OK || child == NULL) {
                append_failure(output, "folder_folders", storage_index, folder, NULL, GP_ERROR,
                               "could not read a listed folder name");
                *failed = 1;
                continue;
            }
            {
                size_t length = strlen(folder) + strlen(child) + 2;
                child_path = malloc(length);
                if (child_path != NULL) {
                    if (strcmp(folder, "/") == 0) {
                        snprintf(child_path, length, "/%s", child);
                    } else {
                        snprintf(child_path, length, "%s/%s", folder, child);
                    }
                }
            }
            if (child_path == NULL) {
                append_failure(output, "folder_folders", storage_index, folder, child, GP_ERROR,
                               "out of memory while building a folder path");
                *failed = 1;
                continue;
            }
            enumerate_folder(storage_index, child_path, depth + 1, visited, output, failed);
            free(child_path);
        }
    }
    gp_list_free(list);
}

static void set_driver_environment(const char *camlib_directory, const char *home_directory)
{
    setenv("CAMLIBS", camlib_directory, 1);
    setenv("CAMLIBS_PREFIX", "libgphoto2_camlib_", 1);
    setenv("IOLIBS", camlib_directory, 1);
    setenv("IOLIBS_PREFIX", "libgphoto2_iolib_", 1);
    if (home_directory != NULL && home_directory[0] != '\0') {
        setenv("HOME", home_directory, 1);
    }
}

static jstring result_string(JNIEnv *env, text_buffer *output)
{
    jstring result;

    if (output->failed || output->data == NULL) {
        free(output->data);
        return (*env)->NewStringUTF(env, "ERROR\ncode=-1\nreason=out of memory\n");
    }
    sanitize_utf8_for_jni(output->data);
    result = (*env)->NewStringUTF(env, output->data);
    free(output->data);
    return result;
}

JNIEXPORT jstring JNICALL
Java_cn_devcxl_photosync_gphoto_Gphoto2Native_sessionOpen(
    JNIEnv *env, jclass clazz, jint j_fd, jstring j_camlib_directory, jstring j_home_directory)
{
    const char *camlib_directory;
    const char *home_directory;
    text_buffer output = { NULL, 0, 0, 0 };
    int result;
    int session_opened = 0;
    jstring payload;

    (void)clazz;
    if (j_fd < 0) {
        return (*env)->NewStringUTF(
            env,
            "ERROR\ncode=-1\nreason=invalid USB file descriptor\nfd_consumed=0\n");
    }
    if (session_camera != NULL) {
        return (*env)->NewStringUTF(
            env,
            "ERROR\ncode=-1\nreason=a camera session is already open\nfd_consumed=1\n");
    }
    if (external_fd_consumed) {
        return (*env)->NewStringUTF(
            env,
            "ERROR\ncode=-1000\nreason=libgphoto2 external fd cannot be replaced in-process; restart the app\n"
            "fd_consumed=1\n");
    }
    if (j_camlib_directory == NULL) {
        return (*env)->NewStringUTF(
            env,
            "ERROR\ncode=-1\nreason=native library directory is missing\nfd_consumed=0\n");
    }
    camlib_directory = (*env)->GetStringUTFChars(env, j_camlib_directory, NULL);
    if (camlib_directory == NULL) {
        return NULL;
    }
    home_directory = j_home_directory != NULL
                         ? (*env)->GetStringUTFChars(env, j_home_directory, NULL)
                         : NULL;

    set_driver_environment(camlib_directory, home_directory);
    result = gp_port_usb_set_sys_device((int)j_fd);
    if (result < GP_OK) {
        /* The call received the fd; upstream may have cached it even on failure. */
        append_open_error(&output, result, gp_result_as_string(result), 1);
        goto done;
    }
    external_fd_consumed = 1;

    session_context = gp_context_new();
    if (session_context == NULL) {
        append_open_error(&output, GP_ERROR, "could not create libgphoto2 context", 1);
        goto done;
    }
    gp_context_set_cancel_func(session_context, transfer_cancel, NULL);
    gp_context_set_progress_funcs(session_context, transfer_progress_start,
                                  transfer_progress_update, transfer_progress_stop, NULL);
    result = gp_camera_new(&session_camera);
    if (result < GP_OK) {
        /*
         * gp_camera_new frees its partially built camera on error but leaves the caller's
         * pointer dangling. Clear it first so cleanup_session cannot unref freed memory;
         * the fd itself is already consumed, so a retry must stay blocked.
         */
        session_camera = NULL;
        append_open_error(&output, result, gp_result_as_string(result), 1);
        cleanup_session();
        goto done;
    }
    result = gp_camera_init(session_camera, session_context);
    if (result < GP_OK) {
        append_open_error(&output, result, gp_result_as_string(result), 1);
        cleanup_session();
        goto done;
    }
    if (!load_session_details(&output)) {
        buffer_append(&output, "fd_consumed=1\n");
        cleanup_session();
        goto done;
    }
    session_details_valid = 1;
    write_session_info(&output);
    if (output.failed || output.data == NULL) {
        /*
         * The camera is already open but the success frame could not be built. Release the
         * session this call created; never touch a session rejected by the "already open"
         * check above.
         */
        close_open_session();
        goto done;
    }
    session_opened = 1;

done:
    if (home_directory != NULL) {
        (*env)->ReleaseStringUTFChars(env, j_home_directory, home_directory);
    }
    (*env)->ReleaseStringUTFChars(env, j_camlib_directory, camlib_directory);
    payload = result_string(env, &output);
    if (payload == NULL && session_opened) {
        /* NewStringUTF failed with OOM while returning a successfully opened session. */
        close_open_session();
    }
    return payload;
}

JNIEXPORT jstring JNICALL
Java_cn_devcxl_photosync_gphoto_Gphoto2Native_sessionDescribe(JNIEnv *env, jclass clazz)
{
    text_buffer output = { NULL, 0, 0, 0 };

    (void)clazz;
    if (session_camera == NULL || !session_details_valid) {
        return (*env)->NewStringUTF(env, "ERROR\ncode=-1\nreason=no open camera session\n");
    }
    write_session_info(&output);
    return result_string(env, &output);
}

static void warm_root_folder_list(text_buffer *output, int *failed)
{
    CameraList *list = NULL;
    int result = gp_list_new(&list);

    if (result < GP_OK) {
        append_failure(output, "folder_folders", -1, "/", NULL, result,
                       gp_result_as_string(result));
        *failed = 1;
        return;
    }
    result = gp_camera_folder_list_folders(session_camera, "/", list, session_context);
    if (result < GP_OK) {
        append_failure(output, "folder_folders", -1, "/", NULL, result,
                       gp_result_as_string(result));
        *failed = 1;
    }
    gp_list_free(list);
}

JNIEXPORT jstring JNICALL
Java_cn_devcxl_photosync_gphoto_Gphoto2Native_sessionEnumerate(
    JNIEnv *env, jclass clazz, jboolean refresh)
{
    text_buffer output = { NULL, 0, 0, 0 };
    folder_set visited = { NULL, 0, 0 };
    int failed = 0;
    int index;

    (void)clazz;
    if (session_camera == NULL || session_context == NULL) {
        return (*env)->NewStringUTF(env, "ERROR\ncode=-1\nreason=no open camera session\n");
    }

    if (refresh) {
        /*
         * 2.5.34 exposes no side-effect-free folder-cache invalidation to a frontend:
         * gp_filesystem_reset only clears the frontend view, while ptp2's own
         * PTPOBJECT_DIRECTORY_LOADED cache keeps returning the old child list. Reopening the
         * PTP session would refresh it, but that is a session restart, not a safe poll
         * operation. Report the capability gap instead of presenting cached data as new.
         */
        return (*env)->NewStringUTF(
            env,
            "REFRESH_UNAVAILABLE\n"
            "reason=ptp2 2.5.34 has no side-effect-free public folder cache invalidation\n");
    }
    buffer_append(&output, "OK\n");
    if (session_details.storage_supported && session_details.storage_count > 0) {
        buffer_append(&output, "root_fallback=0\n");
        for (index = 0; index < session_details.storage_count; index++) {
            storage_info *storage = &session_details.storages[index];
            buffer_append(&output, "storage=%d|", index);
            buffer_append_encoded(&output, storage->label);
            buffer_append(&output, "|");
            buffer_append_encoded(&output,
                                  storage->base_directory[0] != '\0'
                                      ? storage->base_directory
                                      : "/");
            buffer_append(&output, "\n");
        }
        /* The first storage walk needs the root pseudo-folders; this only fills the frontend
           cache once and never resets an existing view. */
        warm_root_folder_list(&output, &failed);
        for (index = 0; index < session_details.storage_count; index++) {
            storage_info *storage = &session_details.storages[index];
            enumerate_folder(index,
                             storage->base_directory[0] != '\0'
                                 ? storage->base_directory
                                 : "/",
                             0, &visited, &output, &failed);
        }
    } else {
        buffer_append(&output, "root_fallback=1\n");
        enumerate_folder(-1, "/", 0, &visited, &output, &failed);
    }
    buffer_append(&output, "complete=%d\n", failed == 0 ? 1 : 0);
    folder_set_free(&visited);
    return result_string(env, &output);
}

JNIEXPORT jstring JNICALL
Java_cn_devcxl_photosync_gphoto_Gphoto2Native_sessionListObjectHandles(
    JNIEnv *env, jclass clazz, jstring j_storage_folder)
{
    const char *storage_folder = NULL;
    text_buffer output = { NULL, 0, 0, 0 };
    GPObjectHandleList *handles = NULL;
    int result;
    uint32_t index;

    (void)clazz;
    if (session_camera == NULL || session_context == NULL) {
        return (*env)->NewStringUTF(env, "ERROR\ncode=-1\nreason=no open camera session\n");
    }
    if (j_storage_folder != NULL) {
        storage_folder = (*env)->GetStringUTFChars(env, j_storage_folder, NULL);
        if (storage_folder == NULL) {
            return NULL;
        }
    }

    result = gp_camera_list_object_handles(session_camera, storage_folder, &handles,
                                           session_context);
    if (storage_folder != NULL) {
        (*env)->ReleaseStringUTFChars(env, j_storage_folder, storage_folder);
    }
    if (result == GP_ERROR_NOT_SUPPORTED) {
        return (*env)->NewStringUTF(
            env,
            "UNSUPPORTED\n"
            "reason=libgphoto2 2.5.34 lacks the object-handle extension\n");
    }
    if (result < GP_OK) {
        append_error(&output, result, gp_result_as_string(result));
        return result_string(env, &output);
    }
    if (handles == NULL) {
        return (*env)->NewStringUTF(env, "ERROR\ncode=-1\nreason=object handle list missing\n");
    }

    buffer_append(&output, "OK\n");
    buffer_append(&output, "api_version=%u\n", handles->api_version);
    buffer_append(&output, "complete=%u\n", handles->complete);
    buffer_append(&output, "count=%u\n", handles->count);
    buffer_append(&output, "failures=%u\n", handles->failures);
    buffer_append(&output, "first_error=%d\n", handles->first_error);
    for (index = 0; index < handles->count; index++) {
        GPObjectHandle *item = &handles->items[index];
        buffer_append(&output, "object=%u|%u|%u|%u|%llu|%lld|",
                      item->handle, item->storage_id, item->object_format, item->flags,
                      (unsigned long long)item->size, (long long)item->mtime);
        buffer_append_hex(&output, item->folder != NULL ? item->folder : "");
        buffer_append(&output, "|");
        buffer_append_hex(&output, item->name != NULL ? item->name : "");
        buffer_append(&output, "\n");
    }
    gp_camera_object_handle_list_free(handles);
    return result_string(env, &output);
}

JNIEXPORT jstring JNICALL
Java_cn_devcxl_photosync_gphoto_Gphoto2Native_sessionListObjectHandleRefs(
    JNIEnv *env, jclass clazz, jstring j_storage_folder)
{
    const char *storage_folder = NULL;
    text_buffer output = { NULL, 0, 0, 0 };
    GPObjectHandleRefList *refs = NULL;
    int result;
    uint32_t index;

    (void)clazz;
    if (session_camera == NULL || session_context == NULL) {
        return (*env)->NewStringUTF(env, "ERROR\ncode=-1\nreason=no open camera session\n");
    }
    if (j_storage_folder != NULL) {
        storage_folder = (*env)->GetStringUTFChars(env, j_storage_folder, NULL);
        if (storage_folder == NULL) {
            return NULL;
        }
    }

    result = gp_camera_list_object_handle_refs(session_camera, storage_folder, &refs,
                                               session_context);
    if (j_storage_folder != NULL) {
        (*env)->ReleaseStringUTFChars(env, j_storage_folder, storage_folder);
    }
    if (result == GP_ERROR_NOT_SUPPORTED) {
        return (*env)->NewStringUTF(
            env,
            "UNSUPPORTED\n"
            "reason=libgphoto2 lacks the lightweight object-handle extension\n");
    }
    if (result < GP_OK) {
        append_error(&output, result, gp_result_as_string(result));
        return result_string(env, &output);
    }
    if (refs == NULL) {
        return (*env)->NewStringUTF(env, "ERROR\ncode=-1\nreason=object handle ref list missing\n");
    }

    buffer_append(&output, "OK\n");
    buffer_append(&output, "api_version=%u\n", refs->api_version);
    buffer_append(&output, "complete=%u\n", refs->complete);
    buffer_append(&output, "count=%u\n", refs->count);
    buffer_append(&output, "failures=%u\n", refs->failures);
    buffer_append(&output, "first_error=%d\n", refs->first_error);
    for (index = 0; index < refs->count; index++) {
        GPObjectHandleRef *item = &refs->items[index];
        buffer_append(&output, "ref=%u|%u\n", item->handle, item->storage_id);
    }
    gp_camera_object_handle_ref_list_free(refs);
    return result_string(env, &output);
}

JNIEXPORT jstring JNICALL
Java_cn_devcxl_photosync_gphoto_Gphoto2Native_sessionGetObjectHandleDetail(
    JNIEnv *env, jclass clazz, jlong j_storage_id, jlong j_handle)
{
    text_buffer output = { NULL, 0, 0, 0 };
    GPObjectHandle *detail = NULL;
    int result;

    (void)clazz;
    if (session_camera == NULL || session_context == NULL) {
        return (*env)->NewStringUTF(env, "ERROR\ncode=-1\nreason=no open camera session\n");
    }
    if (j_storage_id <= 0 || j_storage_id >= 0xFFFFFFFFLL ||
        j_handle <= 0 || j_handle >= 0xFFFFFFFFLL) {
        return (*env)->NewStringUTF(
            env, "ERROR\ncode=-1\nreason=invalid handle detail request\n");
    }

    result = gp_camera_get_object_handle_detail(session_camera,
                                                (uint32_t)j_storage_id,
                                                (uint32_t)j_handle,
                                                &detail, session_context);
    if (result == GP_ERROR_NOT_SUPPORTED) {
        return (*env)->NewStringUTF(
            env,
            "UNSUPPORTED\n"
            "reason=libgphoto2 lacks the object-handle detail extension\n");
    }
    if (result < GP_OK) {
        append_error(&output, result, gp_result_as_string(result));
        return result_string(env, &output);
    }
    if (detail == NULL ||
        detail->handle != (uint32_t)j_handle ||
        detail->storage_id != (uint32_t)j_storage_id ||
        detail->folder == NULL || detail->name == NULL ||
        detail->folder[0] == '\0' || detail->name[0] == '\0') {
        gp_camera_object_handle_detail_free(detail);
        return (*env)->NewStringUTF(env, "ERROR\ncode=-1\nreason=object handle detail missing\n");
    }

    buffer_append(&output, "OK\n");
    buffer_append(&output, "api_version=%u\n", detail->api_version);
    buffer_append(&output, "handle=%u\n", detail->handle);
    buffer_append(&output, "storage_id=%u\n", detail->storage_id);
    buffer_append(&output, "object_format=%u\n", detail->object_format);
    buffer_append(&output, "flags=%u\n", detail->flags);
    buffer_append(&output, "protection_status=%u\n", detail->protection_status);
    buffer_append(&output, "size=%llu\n", (unsigned long long)detail->size);
    buffer_append(&output, "mtime=%lld\n", (long long)detail->mtime);
    buffer_append(&output, "folder_hex=");
    buffer_append_hex(&output, detail->folder);
    buffer_append(&output, "\nname_hex=");
    buffer_append_hex(&output, detail->name);
    buffer_append(&output, "\n");
    gp_camera_object_handle_detail_free(detail);
    return result_string(env, &output);
}

JNIEXPORT jstring JNICALL
Java_cn_devcxl_photosync_gphoto_Gphoto2Native_sessionDownload(
    JNIEnv *env, jclass clazz, jstring j_folder, jstring j_name, jstring j_target,
    jobject j_listener)
{
    const char *folder = NULL;
    const char *name = NULL;
    const char *target = NULL;
    text_buffer output = { NULL, 0, 0, 0 };
    CameraFile *file = NULL;
    CameraFileInfo info;
    int fd = -1;
    int fd_owned = 0;
    int created = 0;
    int result;
    int info_result;
    int fsync_error = 0;
    uint64_t total = 0;
    uint64_t bytes = 0;
    int cancelled;
    int removed = 1;
    jclass listener_class = NULL;

    (void)clazz;
    if (session_camera == NULL || session_context == NULL) {
        return (*env)->NewStringUTF(env, "ERROR\ncode=-1\nreason=no open camera session\n");
    }
    if (j_folder == NULL || j_name == NULL || j_target == NULL) {
        return (*env)->NewStringUTF(env, "ERROR\ncode=-1\nreason=download request is missing\n");
    }
    folder = (*env)->GetStringUTFChars(env, j_folder, NULL);
    name = (*env)->GetStringUTFChars(env, j_name, NULL);
    target = (*env)->GetStringUTFChars(env, j_target, NULL);
    if (folder == NULL || name == NULL || target == NULL) {
        goto done;
    }

    /*
     * O_EXCL makes "caller already wrote this staging path" a typed failure instead of an
     * overwrite; O_NOFOLLOW refuses a symlink as the final component. The fd is handed to
     * libgphoto2, so the original is streamed to disk instead of being assembled in memory.
     */
    fd = open(target, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd < 0) {
        int open_error = errno;
        append_error(&output, -open_error, strerror(open_error));
        buffer_append(&output, "kind=local_io\ncleanup=ok\n");
        goto done;
    }
    created = 1;
    result = gp_file_new_from_fd(&file, fd);
    if (result < GP_OK) {
        close(fd);
        fd = -1;
        append_error(&output, result, gp_result_as_string(result));
        buffer_append(&output, "kind=other\ncleanup=%s\n", unlink(target) == 0 ? "ok" : "failed");
        goto done;
    }
    fd_owned = 1; /* CameraFile closes the descriptor when it is unref'd. */

    atomic_store(&transfer_cancel_requested, 0);
    transfer_progress_target = 0.0f;
    transfer_total_bytes = 0;
    transfer_listener = NULL;
    transfer_listener_progress = NULL;
    if (j_listener != NULL) {
        listener_class = (*env)->GetObjectClass(env, j_listener);
        transfer_listener_progress =
            (*env)->GetMethodID(env, listener_class, "onProgress", "(JJ)V");
        if (transfer_listener_progress == NULL) {
            (*env)->ExceptionClear(env);
        } else {
            transfer_listener = (*env)->NewGlobalRef(env, j_listener);
        }
    }

    memset(&info, 0, sizeof(info));
    info_result = gp_camera_file_get_info(session_camera, folder, name, &info, session_context);
    if (info_result >= GP_OK && (info.file.fields & GP_FILE_INFO_SIZE) != 0) {
        total = info.file.size;
    }
    transfer_total_bytes = total;
    notify_progress(0, total);

    result = gp_camera_file_get(session_camera, folder, name, GP_FILE_TYPE_NORMAL, file,
                                session_context);
    {
        off_t position = lseek(fd, 0, SEEK_CUR);
        if (position > 0) {
            bytes = (uint64_t)position;
        }
    }
    if (result >= GP_OK && fsync(fd) != 0) {
        fsync_error = errno;
    }
    gp_file_unref(file);
    file = NULL;

    cancelled = atomic_load(&transfer_cancel_requested) != 0;
    if (result >= GP_OK && fsync_error == 0 && (total == 0 || bytes == total)) {
        notify_progress(bytes, total);
        buffer_append(&output, "OK\nbytes=%llu\ntotal=%llu\n",
                      (unsigned long long)bytes, (unsigned long long)total);
    } else {
        if (created && unlink(target) != 0) {
            removed = 0;
        }
        if (cancelled) {
            buffer_append(&output, "CANCELLED\nkind=cancelled\nbytes=%llu\ncleanup=%s\n",
                          (unsigned long long)bytes, removed ? "ok" : "failed");
        } else {
            int size_mismatch = result >= GP_OK && total > 0 && bytes != total;
            int code = fsync_error != 0 ? GP_ERROR_IO_WRITE
                                        : (size_mismatch ? GP_ERROR_IO_READ : result);
            const char *reason =
                fsync_error != 0
                    ? strerror(fsync_error)
                    : (size_mismatch ? "downloaded byte count does not match reported size"
                                     : gp_result_as_string(result));
            append_error(&output, code, reason);
            buffer_append(&output, "kind=%s\nbytes=%llu\ncleanup=%s\n",
                          size_mismatch ? "local_io" : download_failure_kind(code, fsync_error),
                          (unsigned long long)bytes, removed ? "ok" : "failed");
        }
    }

done:
    if (file != NULL) {
        gp_file_unref(file);
    }
    if (fd >= 0 && !fd_owned) {
        close(fd);
    }
    if (transfer_listener != NULL) {
        (*env)->DeleteGlobalRef(env, transfer_listener);
        transfer_listener = NULL;
    }
    transfer_listener_progress = NULL;
    transfer_total_bytes = 0;
    transfer_progress_target = 0.0f;
    if (listener_class != NULL) {
        (*env)->DeleteLocalRef(env, listener_class);
    }
    if (folder != NULL) {
        (*env)->ReleaseStringUTFChars(env, j_folder, folder);
    }
    if (name != NULL) {
        (*env)->ReleaseStringUTFChars(env, j_name, name);
    }
    if (target != NULL) {
        (*env)->ReleaseStringUTFChars(env, j_target, target);
    }
    return result_string(env, &output);
}

JNIEXPORT jstring JNICALL
Java_cn_devcxl_photosync_gphoto_Gphoto2Native_sessionDownloadByHandle(
    JNIEnv *env, jclass clazz, jlong j_handle, jlong j_storage_id, jint j_object_format,
    jlong j_size, jlong j_mtime, jstring j_name_hex, jstring j_target, jobject j_listener)
{
    const char *name_hex = NULL;
    char *name = NULL;
    const char *target = NULL;
    text_buffer output = { NULL, 0, 0, 0 };
    CameraFile *file = NULL;
    GPObjectHandle expected;
    int fd = -1;
    int fd_owned = 0;
    int created = 0;
    int result;
    int fsync_error = 0;
    uint64_t total = 0;
    uint64_t bytes = 0;
    int cancelled;
    int removed = 1;
    jclass listener_class = NULL;

    (void)clazz;
    if (session_camera == NULL || session_context == NULL) {
        return (*env)->NewStringUTF(env, "ERROR\ncode=-1\nreason=no open camera session\n");
    }
    if (j_handle <= 0 || j_handle > 0xFFFFFFFFLL ||
        j_storage_id <= 0 || j_storage_id > 0xFFFFFFFFLL ||
        j_object_format < 0 || j_object_format > 0xFFFF ||
        j_size < 0 || j_name_hex == NULL || j_target == NULL) {
        return (*env)->NewStringUTF(
            env, "ERROR\ncode=-1\nreason=invalid handle download request\n");
    }
    name_hex = (*env)->GetStringUTFChars(env, j_name_hex, NULL);
    target = (*env)->GetStringUTFChars(env, j_target, NULL);
    name = decode_hex_string(name_hex);
    if (name_hex == NULL || target == NULL || name == NULL) {
        if (name_hex != NULL) {
            (*env)->ReleaseStringUTFChars(env, j_name_hex, name_hex);
            name_hex = NULL;
        }
        if (target != NULL) {
            (*env)->ReleaseStringUTFChars(env, j_target, target);
            target = NULL;
        }
        free(name);
        name = NULL;
        return (*env)->NewStringUTF(
            env, "ERROR\ncode=-1\nreason=invalid handle name encoding\n");
    }

    fd = open(target, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd < 0) {
        int open_error = errno;
        append_error(&output, -open_error, strerror(open_error));
        buffer_append(&output, "kind=local_io\ncleanup=ok\n");
        goto done;
    }
    created = 1;
    result = gp_file_new_from_fd(&file, fd);
    if (result < GP_OK) {
        close(fd);
        fd = -1;
        append_error(&output, result, gp_result_as_string(result));
        buffer_append(&output, "kind=other\ncleanup=%s\n", unlink(target) == 0 ? "ok" : "failed");
        goto done;
    }
    fd_owned = 1;

    atomic_store(&transfer_cancel_requested, 0);
    transfer_progress_target = 0.0f;
    transfer_total_bytes = 0;
    transfer_listener = NULL;
    transfer_listener_progress = NULL;
    if (j_listener != NULL) {
        listener_class = (*env)->GetObjectClass(env, j_listener);
        transfer_listener_progress =
            (*env)->GetMethodID(env, listener_class, "onProgress", "(JJ)V");
        if (transfer_listener_progress == NULL) {
            (*env)->ExceptionClear(env);
        } else {
            transfer_listener = (*env)->NewGlobalRef(env, j_listener);
        }
    }

    memset(&expected, 0, sizeof(expected));
    expected.struct_size = sizeof(expected);
    expected.api_version = GP_OBJECT_HANDLE_API_VERSION;
    expected.handle = (uint32_t)j_handle;
    expected.storage_id = (uint32_t)j_storage_id;
    expected.object_format = (uint32_t)j_object_format;
    expected.size = (uint64_t)j_size;
    expected.mtime = (int64_t)j_mtime;
    expected.name = (char *)name;
    total = j_size > 0 ? (uint64_t)j_size : 0;
    transfer_total_bytes = total;
    notify_progress(0, total);

    result = gp_camera_file_get_by_handle(session_camera, &expected, GP_FILE_TYPE_NORMAL,
                                          file, session_context);
    {
        off_t position = lseek(fd, 0, SEEK_CUR);
        if (position > 0) {
            bytes = (uint64_t)position;
        }
    }
    if (result >= GP_OK && fsync(fd) != 0) {
        fsync_error = errno;
    }
    gp_file_unref(file);
    file = NULL;

    cancelled = atomic_load(&transfer_cancel_requested) != 0;
    if (result >= GP_OK && fsync_error == 0 && bytes > 0 &&
        (total == 0 || bytes == total)) {
        notify_progress(bytes, total);
        buffer_append(&output, "OK\nbytes=%llu\ntotal=%llu\n",
                      (unsigned long long)bytes, (unsigned long long)total);
    } else {
        if (created && unlink(target) != 0) {
            removed = 0;
        }
        if (cancelled) {
            buffer_append(&output, "CANCELLED\nkind=cancelled\nbytes=%llu\ncleanup=%s\n",
                          (unsigned long long)bytes, removed ? "ok" : "failed");
        } else {
            int zero_bytes = result >= GP_OK && bytes == 0;
            int size_mismatch = result >= GP_OK &&
                (zero_bytes || (total > 0 && bytes != total));
            int code = fsync_error != 0 ? GP_ERROR_IO_WRITE
                                        : (size_mismatch ? GP_ERROR_IO_READ : result);
            const char *reason =
                fsync_error != 0
                    ? strerror(fsync_error)
                    : (size_mismatch
                        ? (zero_bytes ? "downloaded zero bytes"
                                      : "downloaded byte count does not match reported size")
                        : gp_result_as_string(result));
            append_error(&output, code, reason);
            buffer_append(&output, "kind=%s\nbytes=%llu\ncleanup=%s\n",
                          size_mismatch ? "local_io" : download_failure_kind(code, fsync_error),
                          (unsigned long long)bytes, removed ? "ok" : "failed");
        }
    }

done:
    if (file != NULL) {
        gp_file_unref(file);
    }
    if (fd >= 0 && !fd_owned) {
        close(fd);
    }
    if (transfer_listener != NULL) {
        (*env)->DeleteGlobalRef(env, transfer_listener);
        transfer_listener = NULL;
    }
    transfer_listener_progress = NULL;
    transfer_total_bytes = 0;
    transfer_progress_target = 0.0f;
    if (listener_class != NULL) {
        (*env)->DeleteLocalRef(env, listener_class);
    }
    if (name_hex != NULL) {
        (*env)->ReleaseStringUTFChars(env, j_name_hex, name_hex);
    }
    free(name);
    if (target != NULL) {
        (*env)->ReleaseStringUTFChars(env, j_target, target);
    }
    return result_string(env, &output);
}

static const char *delete_result_name(int result)
{
    switch (result) {
    case GP_OBJECT_HANDLE_DELETE_RESULT_DELETED:
        return "deleted";
    case GP_OBJECT_HANDLE_DELETE_RESULT_NOT_FOUND:
        return "not_found";
    case GP_OBJECT_HANDLE_DELETE_RESULT_PROTECTED:
        return "protected";
    case GP_OBJECT_HANDLE_DELETE_RESULT_READ_ONLY:
        return "read_only";
    case GP_OBJECT_HANDLE_DELETE_RESULT_NOT_SUPPORTED:
        return "not_supported";
    case GP_OBJECT_HANDLE_DELETE_RESULT_IDENTITY_MISMATCH:
        return "identity_mismatch";
    case GP_OBJECT_HANDLE_DELETE_RESULT_FOLDER:
        return "folder";
    default:
        return "unknown";
    }
}

JNIEXPORT jstring JNICALL
Java_cn_devcxl_photosync_gphoto_Gphoto2Native_sessionDeleteObjectByHandle(
    JNIEnv *env, jclass clazz, jlong j_handle, jlong j_storage_id, jint j_object_format,
    jlong j_size, jlong j_mtime, jstring j_name_hex, jstring j_folder_hex)
{
    const char *name_hex = NULL;
    const char *folder_hex = NULL;
    char *name = NULL;
    char *folder = NULL;
    text_buffer output = { NULL, 0, 0, 0 };
    GPObjectHandle expected;
    int result;

    (void)clazz;
    if (session_camera == NULL || session_context == NULL) {
        return (*env)->NewStringUTF(env, "ERROR\ncode=-1\nreason=no open camera session\n");
    }
    if (j_handle <= 0 || j_handle > 0xFFFFFFFFLL ||
        j_storage_id <= 0 || j_storage_id > 0xFFFFFFFFLL ||
        j_object_format < 0 || j_object_format > 0xFFFF ||
        j_size <= 0 || j_name_hex == NULL || j_folder_hex == NULL) {
        return (*env)->NewStringUTF(
            env, "ERROR\ncode=-1\nreason=invalid handle delete request\n");
    }
    name_hex = (*env)->GetStringUTFChars(env, j_name_hex, NULL);
    folder_hex = (*env)->GetStringUTFChars(env, j_folder_hex, NULL);
    if (name_hex == NULL || folder_hex == NULL) {
        if (name_hex != NULL) {
            (*env)->ReleaseStringUTFChars(env, j_name_hex, name_hex);
        }
        if (folder_hex != NULL) {
            (*env)->ReleaseStringUTFChars(env, j_folder_hex, folder_hex);
        }
        return NULL;
    }
    name = decode_hex_string(name_hex);
    folder = decode_hex_string(folder_hex);
    (*env)->ReleaseStringUTFChars(env, j_name_hex, name_hex);
    (*env)->ReleaseStringUTFChars(env, j_folder_hex, folder_hex);
    if (name == NULL || folder == NULL || folder[0] != '/' || name[0] == '\0') {
        free(name);
        free(folder);
        return (*env)->NewStringUTF(
            env, "ERROR\ncode=-1\nreason=invalid handle path encoding\n");
    }

    memset(&expected, 0, sizeof(expected));
    expected.struct_size = sizeof(expected);
    expected.api_version = GP_OBJECT_HANDLE_API_VERSION;
    expected.handle = (uint32_t)j_handle;
    expected.storage_id = (uint32_t)j_storage_id;
    expected.object_format = (uint32_t)j_object_format;
    expected.size = (uint64_t)j_size;
    expected.mtime = (int64_t)j_mtime;
    expected.name = name;
    expected.folder = folder;

    result = gp_camera_file_delete_by_handle(session_camera, &expected, session_context);
    free(name);
    free(folder);
    if (result == GP_ERROR_NOT_SUPPORTED) {
        return (*env)->NewStringUTF(
            env, "UNSUPPORTED\nreason=libgphoto2 lacks exact-handle delete extension\n");
    }
    if (result < GP_OK) {
        /* The frontend error can happen after a post_func failure, so the camera result is
         * unknown. Never report it as deleted and never retry it automatically. */
        buffer_append(&output, "OK\nresult=unknown\ncode=%d\n", result);
        return result_string(env, &output);
    }
    buffer_append(&output, "OK\nresult=%s\n", delete_result_name(result));
    return result_string(env, &output);
}

JNIEXPORT jstring JNICALL
Java_cn_devcxl_photosync_gphoto_Gphoto2Native_sessionCancelDownload(
    JNIEnv *env, jclass clazz)
{
    (void)clazz;
    atomic_store(&transfer_cancel_requested, 1);
    return (*env)->NewStringUTF(env, "OK\n");
}

JNIEXPORT jstring JNICALL
Java_cn_devcxl_photosync_gphoto_Gphoto2Native_sessionClose(JNIEnv *env, jclass clazz)
{
    text_buffer output = { NULL, 0, 0, 0 };
    int result;

    (void)clazz;
    if (session_camera == NULL) {
        return (*env)->NewStringUTF(env, "OK\n");
    }
    /*
     * Exit explicitly before unref: the driver call closes the port (the Android fd owner
     * waits for this), and gp_camera_exit nulls pc->lh so the implicit exit inside
     * gp_camera_unref/gp_camera_free does not run the driver a second time. cleanup_session
     * owns the unref, so the camera and context are released exactly once.
     */
    result = gp_camera_exit(session_camera, session_context);
    cleanup_session();
    if (result < GP_OK) {
        append_error(&output, result, gp_result_as_string(result));
    } else {
        buffer_append(&output, "OK\n");
    }
    return result_string(env, &output);
}

static size_t bounded_string_length(const char *value, size_t capacity)
{
    size_t length = 0;

    if (value == NULL) {
        return 0;
    }
    while (length < capacity && value[length] != '\0') {
        length++;
    }
    return length;
}

static int append_hex_field(text_buffer *output, const char *prefix,
                            const char *value, size_t length)
{
    char encoded[MAX_EVENT_HEX_BYTES * 2 + 1];

    if (length > MAX_EVENT_HEX_BYTES) {
        return 0;
    }
    if (gphoto2_hex_encode((const unsigned char *)value, length,
                           encoded, sizeof(encoded)) != 0) {
        return 0;
    }
    buffer_append(output, "%s%s\n", prefix, encoded);
    return !output->failed;
}

static const char *event_type_name(CameraEventType event_type)
{
    switch (event_type) {
    case GP_EVENT_FILE_ADDED:
        return "file_added";
    case GP_EVENT_FOLDER_ADDED:
        return "folder_added";
    case GP_EVENT_FILE_CHANGED:
        return "file_changed";
    case GP_EVENT_CAPTURE_COMPLETE:
        return "capture_complete";
    case GP_EVENT_UNKNOWN:
        return "unknown";
    case GP_EVENT_TIMEOUT:
    default:
        return "timeout";
    }
}

static void write_event_frame(text_buffer *output, CameraEventType event_type, void *event_data)
{
    const CameraFilePath *path;
    size_t folder_length;
    size_t name_length;
    int transient;

    buffer_append(output, "OK\n");
    switch (event_type) {
    case GP_EVENT_TIMEOUT:
        buffer_append(output, "type=timeout\n");
        return;
    case GP_EVENT_CAPTURE_COMPLETE:
        buffer_append(output, "type=capture_complete\n");
        return;
    case GP_EVENT_FILE_ADDED:
    case GP_EVENT_FILE_CHANGED:
        path = (const CameraFilePath *)event_data;
        if (path == NULL) {
            output->length = 0;
            append_error(output, GP_ERROR, "camera event omitted its path");
            return;
        }
        folder_length = bounded_string_length(path->folder, sizeof(path->folder));
        name_length = bounded_string_length(path->name, sizeof(path->name));
        if (folder_length == 0 || name_length == 0) {
            /*
             * Upstream path events come from add_object_to_fs_and_path() or explicitly set
             * folder "/" with a non-empty camera name. An empty component is not evidence of
             * the root/transient case, so fail closed instead of guessing.
             */
            output->length = 0;
            append_error(output, GP_ERROR, "camera event returned an empty path");
            return;
        }
        /* The ptp2 driver uses "/" for synthetic capture/transfer objects and "/store_*"
         * for real card objects. Only the former is transient. */
        transient = folder_length == 1 && path->folder[0] == '/';
        buffer_append(output, "type=%s\n", event_type_name(event_type));
        buffer_append(output, "kind=%s\n", transient ? "transient" : "storage");
        if (!append_hex_field(output, "folder_hex=", path->folder, folder_length)) {
            output->length = 0;
            append_error(output, GP_ERROR, "could not encode the event folder");
            return;
        }
        if (!append_hex_field(output, "name_hex=", path->name, name_length)) {
            output->length = 0;
            append_error(output, GP_ERROR, "could not encode the event name");
        }
        return;
    case GP_EVENT_FOLDER_ADDED:
        path = (const CameraFilePath *)event_data;
        if (path == NULL) {
            output->length = 0;
            append_error(output, GP_ERROR, "camera event omitted its path");
            return;
        }
        folder_length = bounded_string_length(path->folder, sizeof(path->folder));
        name_length = bounded_string_length(path->name, sizeof(path->name));
        if (folder_length == 0 || name_length == 0) {
            output->length = 0;
            append_error(output, GP_ERROR, "camera event returned an empty path");
            return;
        }
        /* A folder event is never a transient capture photo, even under the "/" root. */
        buffer_append(output, "type=folder_added\nkind=folder\n");
        if (!append_hex_field(output, "folder_hex=", path->folder, folder_length)) {
            output->length = 0;
            append_error(output, GP_ERROR, "could not encode the event folder");
            return;
        }
        if (!append_hex_field(output, "name_hex=", path->name, name_length)) {
            output->length = 0;
            append_error(output, GP_ERROR, "could not encode the event name");
        }
        return;
    case GP_EVENT_UNKNOWN: {
        const char *detail = (const char *)event_data;
        size_t detail_length;

        buffer_append(output, "type=unknown\n");
        if (detail != NULL) {
            detail_length = bounded_string_length(detail, MAX_EVENT_HEX_BYTES);
            if (detail_length > 0 &&
                !append_hex_field(output, "detail_hex=", detail, detail_length)) {
                output->length = 0;
                append_error(output, GP_ERROR, "could not encode the unknown event detail");
            }
        }
        return;
    }
    default:
        output->length = 0;
        append_error(output, GP_ERROR, "camera returned an unsupported event type");
        return;
    }
}

/*
 * One bounded gp_camera_wait_for_event read.
 *
 * The public API allocates eventdata for path and UNKNOWN events; examples/sample-tether.c
 * frees it in every branch, so this function frees it exactly once after copying.
 *
 * timeout_ms is only the wait parameter. It does not bound the whole call: upstream may
 * transfer a capture object into its virtual filesystem and may change the camera mode before
 * returning. Callers must treat event polling as an explicit tethered mode, not a pure read.
 *
 * Upstream side effects we intentionally do not duplicate or fight:
 * - Sony PC Remote (library.c:7306-7413) downloads the fixed 0xffffc001 transfer object into
 *   its virtual filesystem before returning FILE_ADDED. This JNI layer never exposes or
 *   requests an object handle; only the CameraFilePath is returned, marked transient.
 * - Nikon SDRAM and Canon EOS object transfer use the same in-memory pattern
 *   (library.c:7237-7284, 6916-6995), so they are transient too.
 * - The first Canon EOS wait may call camera_prepare_capture and write remote/event mode
 *   (library.c:6897-6904, config.c:496-550). This layer never calls a camera config API;
 *   callers must treat event polling as an explicit tethered mode and serialise it.
 *
 * Names travel as hex so arbitrary bytes survive the text frame. A folder event is sent as
 * kind=folder and is never treated as a transient photo. Empty path components fail closed
 * because upstream does not use an empty component to mean the root/transient case.
 */
JNIEXPORT jstring JNICALL
Java_cn_devcxl_photosync_gphoto_Gphoto2EventNative_sessionWaitEvent(
    JNIEnv *env, jclass clazz, jint timeout_ms)
{
    text_buffer output = { NULL, 0, 0, 0 };
    CameraEventType event_type = GP_EVENT_TIMEOUT;
    void *event_data = NULL;
    int result;

    (void)clazz;
    if (session_camera == NULL || session_context == NULL) {
        return (*env)->NewStringUTF(env, "ERROR\ncode=-1\nreason=no open camera session\n");
    }
    if (timeout_ms < 0 || timeout_ms > MAX_EVENT_WAIT_MS) {
        return (*env)->NewStringUTF(
            env,
            "ERROR\ncode=-1\nreason=event wait timeout is outside the finite range\n");
    }

    result = gp_camera_wait_for_event(
        session_camera, (int)timeout_ms, &event_type, &event_data, session_context);
    if (result < GP_OK) {
        free(event_data);
        event_data = NULL;
        append_error(&output, result, gp_result_as_string(result));
        return result_string(env, &output);
    }

    write_event_frame(&output, event_type, event_data);
    free(event_data);
    return result_string(env, &output);
}
