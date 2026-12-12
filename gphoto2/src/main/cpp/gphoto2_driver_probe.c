/*
 * JNI probe for the debug-only libgphoto2 driver package.
 *
 * Kept deliberately small: it points libgphoto2 at the flat Android native-library directory,
 * enumerates the camera abilities and port drivers, and serialises the result into a line
 * protocol that Kotlin parses. All failure paths return text; the caller never sees an
 * exception from this layer.
 */
#include <jni.h>

#include <gphoto2/gphoto2.h>
#include <gphoto2/gphoto2-port-info-list.h>
#include <gphoto2/gphoto2-version.h>

#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define MAX_MODELS 2000

typedef struct {
    char *data;
    size_t length;
    size_t capacity;
    int failed;
} text_buffer;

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

static void buffer_append_sanitised(text_buffer *buffer, const char *prefix, const char *value)
{
    const unsigned char *cursor = (const unsigned char *)value;

    buffer_append(buffer, "%s", prefix);
    for (; cursor != NULL && *cursor != '\0'; cursor++) {
        if (*cursor == '\n' || *cursor == '\r' || *cursor == '=') {
            buffer_append(buffer, " ");
        } else if (*cursor < 0x20 || *cursor >= 0x7f) {
            buffer_append(buffer, "?");
        } else {
            buffer_append(buffer, "%c", (char)*cursor);
        }
    }
    buffer_append(buffer, "\n");
}

static void set_driver_environment(const char *directory)
{
    setenv("CAMLIBS", directory, 1);
    setenv("CAMLIBS_PREFIX", "libgphoto2_camlib_", 1);
    setenv("IOLIBS", directory, 1);
    setenv("IOLIBS_PREFIX", "libgphoto2_iolib_", 1);
}

JNIEXPORT jstring JNICALL
Java_cn_devcxl_photosync_gphoto_Gphoto2Native_probe(JNIEnv *env, jclass clazz, jstring j_directory)
{
    const char *directory;
    text_buffer output = { NULL, 0, 0, 0 };
    CameraAbilitiesList *abilities = NULL;
    GPPortInfoList *ports = NULL;
    GPContext *context = NULL;
    const char **version;
    int result;
    int count;
    int index;
    int port_count = 0;
    jstring payload;

    (void)clazz;
    if (j_directory == NULL) {
        return (*env)->NewStringUTF(env, "ERROR\nreason=no native library directory\n");
    }
    directory = (*env)->GetStringUTFChars(env, j_directory, NULL);
    if (directory == NULL) {
        return NULL;
    }

    set_driver_environment(directory);

    context = gp_context_new();
    if (context == NULL) {
        (*env)->ReleaseStringUTFChars(env, j_directory, directory);
        return (*env)->NewStringUTF(env, "ERROR\nreason=could not create libgphoto2 context\n");
    }

    result = gp_abilities_list_new(&abilities);
    if (result < GP_OK) {
        buffer_append(&output, "ERROR\ncode=%d\n", result);
        buffer_append_sanitised(&output, "reason=", gp_result_as_string(result));
        goto done;
    }
    result = gp_abilities_list_load(abilities, context);
    if (result < GP_OK) {
        buffer_append(&output, "ERROR\ncode=%d\n", result);
        buffer_append_sanitised(&output, "reason=", gp_result_as_string(result));
        goto done;
    }
    count = gp_abilities_list_count(abilities);
    if (count < GP_OK) {
        buffer_append(&output, "ERROR\ncode=%d\n", count);
        buffer_append_sanitised(&output, "reason=", gp_result_as_string(count));
        goto done;
    }

    version = gp_library_version(GP_VERSION_SHORT);
    buffer_append(&output, "OK\n");
    buffer_append_sanitised(&output, "version=",
                            (version != NULL && version[0] != NULL) ? version[0] : "unknown");
    buffer_append(&output, "camera_count=%d\n", count);

    for (index = 0; index < count && index < MAX_MODELS; index++) {
        CameraAbilities camera;
        memset(&camera, 0, sizeof(camera));
        if (gp_abilities_list_get_abilities(abilities, index, &camera) < GP_OK) {
            continue;
        }
        buffer_append_sanitised(&output, "model=", camera.model);
    }

    result = gp_port_info_list_new(&ports);
    if (result >= GP_OK) {
        result = gp_port_info_list_load(ports);
    }
    if (result >= GP_OK) {
        port_count = gp_port_info_list_count(ports);
        if (port_count < GP_OK) {
            port_count = 0;
        }
    } else {
        buffer_append(&output, "port_error=%d\n", result);
    }
    buffer_append(&output, "port_count=%d\n", port_count);

done:
    if (ports != NULL) {
        gp_port_info_list_free(ports);
    }
    if (abilities != NULL) {
        gp_abilities_list_free(abilities);
    }
    if (context != NULL) {
        gp_context_unref(context);
    }
    (*env)->ReleaseStringUTFChars(env, j_directory, directory);

    if (output.failed || output.data == NULL) {
        free(output.data);
        return (*env)->NewStringUTF(env, "ERROR\nreason=out of memory while building probe result\n");
    }
    payload = (*env)->NewStringUTF(env, output.data);
    free(output.data);
    return payload;
}
