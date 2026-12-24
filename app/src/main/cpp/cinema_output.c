#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <android/native_window_jni.h>
#include <jni.h>
#include <stdint.h>

// EGL14's Java bridge rejects EGL_NO_CONFIG_KHR (null). A configless context
// lets one decoder and all GL objects survive a 10:10:10:2 -> 8:8:8:8 fallback.
// The caller checks the extensions and owns the context via eglGetCurrentContext.
JNIEXPORT jboolean JNICALL
Java_com_qiaokes_fntv_spatial_ui_player_stereo2d3d_CinemaWindow_createFlexibleContext(
        JNIEnv *env, jobject self, jlong display, jlong pbuffer, jboolean low_priority) {
    EGLDisplay d = (EGLDisplay)(uintptr_t)display;
    EGLSurface surface = (EGLSurface)(uintptr_t)pbuffer;
    const EGLint attrs[] = {
        EGL_CONTEXT_CLIENT_VERSION, 3,
        low_priority ? EGL_CONTEXT_PRIORITY_LEVEL_IMG : EGL_NONE, EGL_CONTEXT_PRIORITY_LOW_IMG,
        EGL_NONE
    };
    EGLContext context = eglCreateContext(d, EGL_NO_CONFIG_KHR, EGL_NO_CONTEXT, attrs);
    if (context == EGL_NO_CONTEXT) return JNI_FALSE;
    if (eglMakeCurrent(d, surface, surface, context)) return JNI_TRUE;
    eglDestroyContext(d, context);
    return JNI_FALSE;
}

// Query the actual producer after eglCreateWindowSurface has negotiated the
// buffer format and dataspace. No references to the SDK's surface are retained.
JNIEXPORT jlong JNICALL
Java_com_qiaokes_fntv_spatial_ui_player_stereo2d3d_CinemaWindow_bufferInfo(
        JNIEnv *env, jobject self, jobject surface) {
    ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
    if (!window) return -1;
    int32_t format = ANativeWindow_getFormat(window);
    int32_t space = ANativeWindow_getBuffersDataSpace(window);
    ANativeWindow_release(window);
    return ((jlong)(uint32_t)format << 32) | (uint32_t)space;
}
