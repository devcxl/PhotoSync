/*
 * Android fd handoff for the gphoto2 camera session.
 *
 * The Kotlin layer owns UsbManager authorization and keeps UsbDeviceConnection alive until
 * sessionClose() returns. This file only performs the serial libgphoto2 calls and reports
 * typed frames; it never downloads, deletes, triggers the shutter or changes configuration.
 */
#include <jni.h>

#include <gphoto2/gphoto2.h>
#include <gphoto2/gphoto2-port.h>

#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define MAX_STORAGES 16

typedef struct {
    char *data;
    size_t length;
    size_t capacity;
    int failed;
} text_buffer;

typedef struct {
    char label[256];
    char description[256];
    int read_only;
    uint64_t capacity_kb;
    uint64_t free_kb;
} storage_info;

typedef struct {
    char model[128];
    int storage_supported;
    int storage_count;
    storage_info storages[MAX_STORAGES];
} session_info;

static Camera *session_camera = NULL;
static GPContext *session_context = NULL;
static session_info session_details;
static int session_details_valid = 0;
static int external_fd_consumed = 0;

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

static void copy_sanitized(char *destination, size_t size, const char *source)
{
    size_t index = 0;

    if (source == NULL || size == 0) {
        if (size > 0) destination[0] = '\0';
        return;
    }
    for (; source[index] != '\0' && index + 1 < size; index++) {
        unsigned char value = (unsigned char)source[index];
        destination[index] = (value == '\n' || value == '\r' || value == '\t' || value == '|' ||
                              value < 0x20)
                                ? ' '
                                : (char)value;
    }
    destination[index] = '\0';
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
    buffer_append(output, "OK\n");
    buffer_append_sanitized(output, "model=", session_details.model);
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
        buffer_append(output, "|%d|%llu|%llu\n", storage->read_only,
                      (unsigned long long)storage->capacity_kb,
                      (unsigned long long)storage->free_kb);
    }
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

    (void)clazz;
    if (j_fd < 0) {
        return (*env)->NewStringUTF(env, "ERROR\ncode=-1\nreason=invalid USB file descriptor\n");
    }
    if (session_camera != NULL) {
        return (*env)->NewStringUTF(env, "ERROR\ncode=-1\nreason=a camera session is already open\n");
    }
    if (external_fd_consumed) {
        return (*env)->NewStringUTF(
            env,
            "ERROR\ncode=-1000\nreason=libgphoto2 external fd cannot be replaced in-process; restart the app\n");
    }
    if (j_camlib_directory == NULL) {
        return (*env)->NewStringUTF(env, "ERROR\ncode=-1\nreason=native library directory is missing\n");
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
        append_error(&output, result, gp_result_as_string(result));
        goto done;
    }
    external_fd_consumed = 1;

    session_context = gp_context_new();
    if (session_context == NULL) {
        append_error(&output, GP_ERROR, "could not create libgphoto2 context");
        goto done;
    }
    result = gp_camera_new(&session_camera);
    if (result < GP_OK) {
        append_error(&output, result, gp_result_as_string(result));
        cleanup_session();
        goto done;
    }
    result = gp_camera_init(session_camera, session_context);
    if (result < GP_OK) {
        append_error(&output, result, gp_result_as_string(result));
        cleanup_session();
        goto done;
    }
    if (!load_session_details(&output)) {
        cleanup_session();
        goto done;
    }
    session_details_valid = 1;
    write_session_info(&output);

done:
    if (home_directory != NULL) {
        (*env)->ReleaseStringUTFChars(env, j_home_directory, home_directory);
    }
    (*env)->ReleaseStringUTFChars(env, j_camlib_directory, camlib_directory);
    return result_string(env, &output);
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

JNIEXPORT jstring JNICALL
Java_cn_devcxl_photosync_gphoto_Gphoto2Native_sessionClose(JNIEnv *env, jclass clazz)
{
    text_buffer output = { NULL, 0, 0, 0 };
    int result;

    (void)clazz;
    if (session_camera == NULL) {
        return (*env)->NewStringUTF(env, "OK\n");
    }
    result = gp_camera_exit(session_camera, session_context);
    cleanup_session();
    if (result < GP_OK) {
        append_error(&output, result, gp_result_as_string(result));
    } else {
        buffer_append(&output, "OK\n");
    }
    return result_string(env, &output);
}
