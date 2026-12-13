/*
 * Android fd handoff for the gphoto2 camera session.
 *
 * The Kotlin layer owns UsbManager authorization and keeps UsbDeviceConnection alive until
 * sessionClose() returns. This file performs the serial libgphoto2 calls and reports typed
 * frames. It enumerates and downloads originals only: it never deletes, triggers the shutter
 * or changes camera configuration.
 */
#include <jni.h>

#include <gphoto2/gphoto2.h>
#include <gphoto2/gphoto2-filesys.h>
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

#define MAX_STORAGES 16
#define MAX_ENUMERATION_DEPTH 32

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

/* Percent-encode separators and control bytes so file names cannot split the line protocol. */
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
    gp_context_set_cancel_func(session_context, transfer_cancel, NULL);
    gp_context_set_progress_funcs(session_context, transfer_progress_start,
                                  transfer_progress_update, transfer_progress_stop, NULL);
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
        if (refresh) {
            int result = gp_filesystem_reset(session_camera->fs);
            if (result < GP_OK) {
                append_failure(&output, "refresh", -1, "/", NULL, result,
                               gp_result_as_string(result));
                failed = 1;
            } else {
                /* Resetting drops cached storage pseudo-folders; list the root once so the
                   per-storage base paths can be resolved again. */
                warm_root_folder_list(&output, &failed);
            }
        }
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
        if (refresh) {
            int result = gp_filesystem_reset(session_camera->fs);
            if (result < GP_OK) {
                append_failure(&output, "refresh", -1, "/", NULL, result,
                               gp_result_as_string(result));
                failed = 1;
            }
        }
        enumerate_folder(-1, "/", 0, &visited, &output, &failed);
    }
    buffer_append(&output, "complete=%d\n", failed == 0 ? 1 : 0);
    folder_set_free(&visited);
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
        buffer_append(&output, "cleanup=ok\n");
        goto done;
    }
    created = 1;
    result = gp_file_new_from_fd(&file, fd);
    if (result < GP_OK) {
        close(fd);
        fd = -1;
        append_error(&output, result, gp_result_as_string(result));
        buffer_append(&output, "cleanup=%s\n", unlink(target) == 0 ? "ok" : "failed");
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
            buffer_append(&output, "CANCELLED\nbytes=%llu\ncleanup=%s\n",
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
            buffer_append(&output, "bytes=%llu\ncleanup=%s\n",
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
    result = gp_camera_exit(session_camera, session_context);
    cleanup_session();
    if (result < GP_OK) {
        append_error(&output, result, gp_result_as_string(result));
    } else {
        buffer_append(&output, "OK\n");
    }
    return result_string(env, &output);
}
