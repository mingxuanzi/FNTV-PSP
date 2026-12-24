// Profile 0 SDR only. FFmpeg owns the planes until releaseFrame, including across seeks.
#include <jni.h>
#include <libavcodec/avcodec.h>
#include <string.h>

#define JNI_METHOD(name) JNIEXPORT JNICALL Java_com_qiaokes_fntv_spatial_ui_player_stereo2d3d_Vp9Native_##name

jlong JNI_METHOD(open)(JNIEnv *env, jobject self, jint threads) {
    const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_VP9);
    if (!codec) return 0;
    AVCodecContext *ctx = avcodec_alloc_context3(codec);
    if (!ctx) return 0;
    ctx->thread_count = threads;
    ctx->thread_type = FF_THREAD_FRAME;
    // FFmpeg aligns coded dimensions before checking this limit.
    ctx->max_pixels = 6208LL * 3136;
    if (avcodec_open2(ctx, codec, NULL) < 0) {
        avcodec_free_context(&ctx);
        return 0;
    }
    return (jlong)ctx;
}

void JNI_METHOD(close)(JNIEnv *env, jobject self, jlong id) {
    AVCodecContext *ctx = (AVCodecContext *)id;
    avcodec_free_context(&ctx);
}

void JNI_METHOD(flush)(JNIEnv *env, jobject self, jlong id) {
    avcodec_flush_buffers((AVCodecContext *)id);
}

jint JNI_METHOD(send)(JNIEnv *env, jobject self, jlong id, jobject data, jint size, jlong pts) {
    AVCodecContext *ctx = (AVCodecContext *)id;
    if (!data) return avcodec_send_packet(ctx, NULL);
    const void *src = (*env)->GetDirectBufferAddress(env, data);
    if (!src || size <= 0 || size > (*env)->GetDirectBufferCapacity(env, data))
        return AVERROR(EINVAL);
    AVPacket *packet = av_packet_alloc();
    if (!packet) return AVERROR(ENOMEM);
    int result = av_new_packet(packet, size);
    if (result == 0) {
        // av_new_packet also supplies the zero tail required by the bit reader.
        memcpy(packet->data, src, size);
        packet->pts = pts;
        result = avcodec_send_packet(ctx, packet);
    }
    av_packet_free(&packet);
    return result;
}

// Return status separately. A tagged Android pointer may be a negative jlong.
jint JNI_METHOD(receive)(JNIEnv *env, jobject self, jlong id, jobjectArray planes,
                          jintArray strides, jlongArray info) {
    if ((*env)->GetArrayLength(env, planes) != 3 || (*env)->GetArrayLength(env, strides) != 3 ||
        (*env)->GetArrayLength(env, info) != 5)
        return AVERROR(EINVAL);
    AVFrame *frame = av_frame_alloc();
    if (!frame) return AVERROR(ENOMEM);
    int result = avcodec_receive_frame((AVCodecContext *)id, frame);
    if (result < 0) {
        av_frame_free(&frame);
        return result == AVERROR(EAGAIN) || result == AVERROR_EOF ? 0 : result;
    }
    if (frame->format != AV_PIX_FMT_YUV420P || frame->pts == AV_NOPTS_VALUE ||
        frame->width <= 0 || frame->height <= 0 || frame->width > 8192 || frame->height > 8192 ||
        (int64_t)frame->width * frame->height > 6144LL * 3072)
        goto invalid;
    for (int i = 0; i < 3; ++i) {
        int w = i ? (frame->width + 1) / 2 : frame->width;
        int h = i ? (frame->height + 1) / 2 : frame->height;
        int stride = frame->linesize[i];
        if (stride < w || !frame->data[i]) goto invalid;
        // Expose active pixels only. GLES unpacks the row stride directly.
        jobject plane = (*env)->NewDirectByteBuffer(env, frame->data[i], (jlong)(h - 1) * stride + w);
        if (!plane) goto invalid;
        (*env)->SetObjectArrayElement(env, planes, i, plane);
        if ((*env)->ExceptionCheck(env)) goto invalid;
    }
    jlong meta[] = {frame->pts, frame->width, frame->height, frame->colorspace, (jlong)frame};
    (*env)->SetLongArrayRegion(env, info, 0, 5, meta);
    (*env)->SetIntArrayRegion(env, strides, 0, 3, frame->linesize);
    if (!(*env)->ExceptionCheck(env)) return 1;
invalid:
    av_frame_free(&frame);
    return AVERROR_INVALIDDATA;
}

void JNI_METHOD(releaseFrame)(JNIEnv *env, jobject self, jlong id) {
    AVFrame *frame = (AVFrame *)id;
    av_frame_free(&frame);
}

