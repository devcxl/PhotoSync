/*
 * Byte-preserving codec for the libgphoto2 event text frame.
 *
 * Camera filenames are arbitrary bytes, not guaranteed UTF-8. The existing session frame
 * sanitises names for diagnostics, which is correct for a model/storage summary but wrong for
 * an event that must be downloaded later. Events therefore carry folder/name as lowercase
 * hex; this helper is deliberately dependency-free so it can also be exercised on the host.
 */
#ifndef PHOTOSYNC_GPHOTO2_EVENT_CODEC_H
#define PHOTOSYNC_GPHOTO2_EVENT_CODEC_H

#include <stddef.h>

/*
 * Encodes input[0..length) as lowercase hex into output, NUL-terminated.
 *
 * Returns 0 on success and -1 when the output buffer is too small or an argument is NULL.
 */
static int gphoto2_hex_encode(const unsigned char *input, size_t length,
                              char *output, size_t output_size)
{
    static const char digits[] = "0123456789abcdef";
    size_t index;

    if (input == NULL || output == NULL || output_size == 0) {
        return -1;
    }
    if (length > (output_size - 1) / 2) {
        return -1;
    }
    for (index = 0; index < length; index++) {
        output[index * 2] = digits[(input[index] >> 4) & 0x0f];
        output[index * 2 + 1] = digits[input[index] & 0x0f];
    }
    output[length * 2] = '\0';
    return 0;
}

#endif
