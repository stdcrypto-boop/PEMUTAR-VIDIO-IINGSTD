#include <jni.h>
#include "thumbnail_decode.h"

JNIEXPORT jintArray JNICALL Java_id_std_video_NativeThumbnail_read(
    JNIEnv *env, jclass type, jint fd, jlong offset, jlong size) {
    Thumbnail frame = {0};
    if (!decode_thumbnail(fd, offset, size, &frame)) return NULL;
    jsize length = frame.width * frame.height;
    jintArray pixels = (*env)->NewIntArray(env, length + 2);
    if (pixels) {
        jint dimensions[] = {frame.width, frame.height};
        (*env)->SetIntArrayRegion(env, pixels, 0, 2, dimensions);
        (*env)->SetIntArrayRegion(env, pixels, 2, length, (const jint *)frame.pixels);
    }
    free_thumbnail(&frame);
    return pixels;
}
