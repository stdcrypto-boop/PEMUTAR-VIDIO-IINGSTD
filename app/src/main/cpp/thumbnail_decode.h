#ifndef IING_THUMBNAIL_DECODE_H
#define IING_THUMBNAIL_DECODE_H

#include <stdint.h>

typedef struct {
    int width, height;
    uint32_t *pixels;
} Thumbnail;

int decode_thumbnail(int fd, int64_t start, int64_t length, Thumbnail *result);
void free_thumbnail(Thumbnail *thumbnail);

#endif
