#include <jni.h>
#include <stdint.h>
#include <freerdp/freerdp.h>
#include <freerdp/graphics.h>
#include <freerdp/gdi/gdi.h>
#include <freerdp/codec/color.h>

static JavaVM* vm;
static jclass display_class;
static jmethodID on_cursor;

JNIEXPORT void JNICALL
Java_com_undatech_opaque_RdpDisplayControl_initCursorCallbacks(JNIEnv* env, jclass cls) {
    on_cursor = (*env)->GetStaticMethodID(env, cls, "onCursor", "(J[IIIIIZ)V");
    if (!on_cursor) return;
    display_class = (*env)->NewGlobalRef(env, cls);
    (*env)->GetJavaVM(env, &vm);
}

static BOOL publish_cursor(rdpContext* context, const rdpPointer* pointer, BOOL hidden) {
    if (!vm || !display_class || !context) return TRUE;
    JNIEnv* env = NULL;
    jint status = (*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6);
    BOOL attached = status == JNI_EDETACHED;
    if (attached) status = (*vm)->AttachCurrentThread(vm, &env, NULL);
    if (status != JNI_OK) return TRUE;

    jintArray image = NULL;
    UINT32 w = 0, h = 0, x = 0, y = 0;
    if (pointer && pointer->width && pointer->width <= 384 &&
        pointer->height && pointer->height <= 384 && context->gdi) {
        w = pointer->width;
        h = pointer->height;
        x = pointer->xPos;
        y = pointer->yPos;
        image = (*env)->NewIntArray(env, (jsize)(w * h));
        if (!image) goto done;
        jint* pixels = (*env)->GetIntArrayElements(env, image, NULL);
        if (!pixels) goto done;
        // Little-endian BGRA bytes are Java ARGB color integers.
        BOOL ok = freerdp_image_copy_from_pointer_data((BYTE*)pixels, PIXEL_FORMAT_BGRA32,
            w * 4, 0, 0, w, h, pointer->xorMaskData, pointer->lengthXorMask,
            pointer->andMaskData, pointer->lengthAndMask, pointer->xorBpp, &context->gdi->palette);
        (*env)->ReleaseIntArrayElements(env, image, pixels, ok ? 0 : JNI_ABORT);
        if (!ok) {
            (*env)->DeleteLocalRef(env, image);
            image = NULL;
        }
    }
    (*env)->CallStaticVoidMethod(env, display_class, on_cursor, (jlong)(uintptr_t)context->instance,
        image, (jint)w, (jint)h, (jint)x, (jint)y, (jboolean)hidden);
done:
    if (image) (*env)->DeleteLocalRef(env, image);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
    if (attached) (*vm)->DetachCurrentThread(vm);
    return TRUE;
}

static BOOL set_cursor(rdpContext* context, const rdpPointer* pointer) {
    return publish_cursor(context, pointer, FALSE);
}

static BOOL hide_cursor(rdpContext* context) {
    return publish_cursor(context, NULL, TRUE);
}

static BOOL default_cursor(rdpContext* context) {
    return publish_cursor(context, NULL, FALSE);
}

void rdp_cursor_register(rdpContext* context) {
    if (!context || !context->graphics || !context->graphics->Pointer_Prototype) return;
    rdpPointer* prototype = context->graphics->Pointer_Prototype;
    prototype->Set = set_cursor;
    prototype->SetNull = hide_cursor;
    prototype->SetDefault = default_cursor;
}
