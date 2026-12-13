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
#include <libusb-1.0/libusb.h>

#include <dlfcn.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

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

static void append_error(text_buffer *output, int code, const char *reason)
{
    buffer_append(output, "ERROR\ncode=%d\n", code);
    buffer_append_sanitised(output, "reason=", reason);
}

/*
 * Android app UIDs cannot scan /dev/bus/usb, so libusb's default discovery fails with
 * LIBUSB_ERROR_IO before the usb1 iolib can register even its generic port. Disable discovery
 * through libusb's official default-option API; the real camera session supplies a device fd
 * later. A failure here stays fatal instead of being converted into an empty port list.
 */
static int disable_usb_device_discovery(text_buffer *output)
{
    int result = libusb_set_option(NULL, LIBUSB_OPTION_NO_DEVICE_DISCOVERY, 1);
    if (result != LIBUSB_SUCCESS) {
        char message[256];
        snprintf(message, sizeof(message), "libusb no-device-discovery option failed: %s",
                 libusb_error_name(result));
        append_error(output, GP_ERROR, message);
        return 0;
    }
    return 1;
}

/*
 * gp_port_info_list_load() returning zero ports is legitimate when no camera is attached.
 * It is not evidence that usb1 loaded, so load the approved module directly and require the
 * USB port type. This keeps a successful-but-empty port list from masking a broken iolib.
 */
static int verify_usb1_module(const char *directory, text_buffer *output)
{
    char path[4096];
    void *handle;
    void *type_symbol;
    void *list_symbol;
    GPPortType (*port_type)(void);
    int written;

    written = snprintf(path, sizeof(path), "%s/libgphoto2_iolib_usb1.so", directory);
    if (written < 0 || (size_t)written >= sizeof(path)) {
        append_error(output, GP_ERROR, "usb1 module path is too long");
        return 0;
    }

    handle = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (handle == NULL) {
        const char *error = dlerror();
        append_error(output, GP_ERROR, error != NULL ? error : "usb1 module could not be loaded");
        return 0;
    }

    type_symbol = dlsym(handle, "gp_port_library_type");
    list_symbol = dlsym(handle, "gp_port_library_list");
    if (type_symbol == NULL || list_symbol == NULL) {
        dlclose(handle);
        append_error(output, GP_ERROR, "usb1 module is missing the port library entry points");
        return 0;
    }

    *(void **)(&port_type) = type_symbol;
    if (port_type() != GP_PORT_USB) {
        dlclose(handle);
        append_error(output, GP_ERROR, "usb1 module did not report the USB port type");
        return 0;
    }

    dlclose(handle);
    return 1;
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
        append_error(&output, result, gp_result_as_string(result));
        goto done;
    }
    result = gp_abilities_list_load(abilities, context);
    if (result < GP_OK) {
        append_error(&output, result, gp_result_as_string(result));
        goto done;
    }
    count = gp_abilities_list_count(abilities);
    if (count <= 0) {
        append_error(&output, count < 0 ? count : GP_ERROR,
                     count < 0 ? gp_result_as_string(count) : "camera driver table is empty");
        goto done;
    }

    version = gp_library_version(GP_VERSION_SHORT);
    if (version == NULL || version[0] == NULL || version[0][0] == '\0') {
        append_error(&output, GP_ERROR, "library version is unavailable");
        goto done;
    }
    if (!disable_usb_device_discovery(&output)) {
        goto done;
    }

    result = gp_port_info_list_new(&ports);
    if (result < GP_OK) {
        append_error(&output, result, gp_result_as_string(result));
        goto done;
    }
    result = gp_port_info_list_load(ports);
    if (result < GP_OK) {
        append_error(&output, result, gp_result_as_string(result));
        goto done;
    }
    port_count = gp_port_info_list_count(ports);
    if (port_count < 0) {
        append_error(&output, port_count, gp_result_as_string(port_count));
        goto done;
    }
    if (!verify_usb1_module(directory, &output)) {
        goto done;
    }

    buffer_append(&output, "OK\n");
    buffer_append_sanitised(&output, "version=", version[0]);
    buffer_append(&output, "camera_count=%d\n", count);
    for (index = 0; index < count; index++) {
        CameraAbilities camera;
        memset(&camera, 0, sizeof(camera));
        result = gp_abilities_list_get_abilities(abilities, index, &camera);
        if (result < GP_OK) {
            output.length = 0;
            append_error(&output, result, gp_result_as_string(result));
            goto done;
        }
        buffer_append_sanitised(&output, "model=", camera.model);
    }
    buffer_append(&output, "port_count=%d\n", port_count);
    buffer_append(&output, "iolib_loaded=usb1\n");
    buffer_append(&output, "usb_discovery=disabled\n");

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
