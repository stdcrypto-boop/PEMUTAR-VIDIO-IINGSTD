#!/usr/bin/env bash
set -euo pipefail
source_dir="$(realpath "$1")"
compiler_dir="$(realpath "$2")"
build_dir="$(realpath -m "$3")"
output="$(realpath -m "$4")"
bridge="$(cd "$(dirname "$0")/../app/src/main/cpp" && pwd)"
mkdir -p "$build_dir" "$(dirname "$output")"
cd "$build_dir"
cc="$compiler_dir/aarch64-linux-android26-clang"
"$source_dir/configure" \
    --target-os=android --arch=aarch64 --enable-cross-compile \
    --cc="$cc" --ar="$compiler_dir/llvm-ar" --nm="$compiler_dir/llvm-nm" \
    --ranlib="$compiler_dir/llvm-ranlib" --strip="$compiler_dir/llvm-strip" \
    --disable-everything --disable-programs --disable-doc --disable-debug \
    --disable-network --disable-autodetect --disable-avdevice --disable-avfilter \
    --disable-swresample --disable-postproc --disable-shared --enable-static --enable-pic \
    --enable-avformat --enable-avcodec --enable-swscale \
    --enable-demuxer=avi,matroska,mov,mpegps,mpegts,mpegvideo,asf,flv,ogg,m4v,h264,hevc \
    --enable-decoder=h264,hevc,av1,vp8,vp9,mpeg4,mpeg1video,mpeg2video,h263,h263p,msmpeg4v1,msmpeg4v2,msmpeg4v3,mjpeg,theora,wmv1,wmv2,wmv3,vc1,rv10,rv20,rv30,rv40,flv,svq1,svq3,dvvideo,prores,ffv1 \
    --enable-parser=h264,hevc,av1,vp8,vp9,mpeg4video,mpegvideo,h263,mjpeg,vc1 \
    --enable-bsf=extract_extradata
jobs="$(getconf _NPROCESSORS_ONLN)"
if (( jobs > 6 )); then jobs=6; fi
make -j "$jobs"
"$cc" -O2 -fPIC -shared -fvisibility=hidden -I"$source_dir" -I"$build_dir" \
    "$bridge/thumbnail_decode.c" "$bridge/thumbnail_jni.c" \
    libavformat/libavformat.a libavcodec/libavcodec.a libswscale/libswscale.a libavutil/libavutil.a \
    -Wl,-z,max-page-size=16384 -Wl,--exclude-libs,ALL -Wl,--no-undefined -lm -lz -o "$output"
