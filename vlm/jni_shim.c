/* Qwen 3.5-4B — Java(NativeQwen) ↔ Rust(qwen35_vlm) 다리.
 *
 * Rust 는 C ABI 로만 말한다. 여기서 하는 일은 세 가지뿐이다.
 *   1) jstring → UTF-8 포인터 (Rust 가 받는 형태)
 *   2) Rust 가 넘긴 UTF-8 바이트 → jstring (다 쓴 뒤 Rust 쪽 q35_free 로 해제)
 *   3) byte[](RGBA 픽셀) → 그대로 넘기기
 *
 * UTF-8 → UTF-16 변환을 직접 하는 이유: NewStringUTF 는 수정된 UTF-8 을 기대해서
 * 한글·이모지가 섞이면 깨질 수 있다. 여기서는 표준 UTF-8 을 코드포인트로 풀어
 * UTF-16(서로게이트 포함)으로 만든다. Diagram Brain v2.0 의 같은 다리를 그대로 쓴다.
 */
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>

int32_t q35_version(void);
int32_t q35_init_android(void *env, void *context);
int32_t q35_set_log(const char *path);
uint8_t *q35_stage(const char *model, const char *mmproj, const char *dir, int32_t *out_len);
int32_t q35_load(const char *dir, int32_t ctx, int32_t edge);
uint8_t *q35_status(int32_t *out_len);
uint8_t *q35_chat(const uint8_t *rgba, int32_t w, int32_t h, const char *turns, int32_t *out_len);
uint8_t *q35_mem(int32_t *out_len);
uint8_t *q35_last_error(int32_t *out_len);
void q35_free(uint8_t *ptr, int32_t len);

static jstring utf8_string(JNIEnv *env, uint8_t *data, int32_t len) {
    if (data == NULL) return (*env)->NewStringUTF(env, "");
    jstring out;
    if (len == 0) {
        out = (*env)->NewStringUTF(env, "");
    } else {
        jchar *u16 = (jchar *) malloc(sizeof(jchar) * (size_t) len);
        int32_t n = 0, i = 0;
        while (i < len) {
            uint32_t cp;
            unsigned char c = data[i];
            if (c < 0x80) { cp = c; i += 1; }
            else if ((c >> 5) == 0x6 && i + 1 < len) { cp = ((c & 0x1F) << 6) | (data[i + 1] & 0x3F); i += 2; }
            else if ((c >> 4) == 0xE && i + 2 < len) { cp = ((c & 0x0F) << 12) | ((data[i + 1] & 0x3F) << 6) | (data[i + 2] & 0x3F); i += 3; }
            else if ((c >> 3) == 0x1E && i + 3 < len) { cp = ((c & 0x07) << 18) | ((data[i + 1] & 0x3F) << 12) | ((data[i + 2] & 0x3F) << 6) | (data[i + 3] & 0x3F); i += 4; }
            else { cp = 0xFFFD; i += 1; }
            if (cp >= 0x10000) {
                cp -= 0x10000;
                u16[n++] = (jchar) (0xD800 + (cp >> 10));
                u16[n++] = (jchar) (0xDC00 + (cp & 0x3FF));
            } else {
                u16[n++] = (jchar) cp;
            }
        }
        out = (*env)->NewString(env, u16, n);
        free(u16);
    }
    q35_free(data, len);
    return out;
}

JNIEXPORT jint JNICALL
Java_com_hsh_qwen35_NativeQwen_version(JNIEnv *env, jclass cls) {
    (void) env; (void) cls;
    return (jint) q35_version();
}

/* 안드로이드 인증서 검증(rustls-platform-verifier)을 켜는 문.
 * 0 = 성공, -1 = 실패(까닭은 lastError()). */
JNIEXPORT jint JNICALL
Java_com_hsh_qwen35_NativeQwen_initContext(JNIEnv *env, jclass cls, jobject context) {
    (void) cls;
    return (jint) q35_init_android((void *) env, (void *) context);
}

JNIEXPORT jint JNICALL
Java_com_hsh_qwen35_NativeQwen_setLogNative(JNIEnv *env, jclass cls, jstring path) {
    (void) cls;
    const char *p = path == NULL ? "" : (*env)->GetStringUTFChars(env, path, NULL);
    jint rc = q35_set_log(p);
    if (path != NULL) (*env)->ReleaseStringUTFChars(env, path, p);
    return rc;
}

JNIEXPORT jstring JNICALL
Java_com_hsh_qwen35_NativeQwen_stageNative(JNIEnv *env, jclass cls, jstring model, jstring mmproj, jstring dir) {
    (void) cls;
    const char *m = model == NULL ? "" : (*env)->GetStringUTFChars(env, model, NULL);
    const char *p = mmproj == NULL ? "" : (*env)->GetStringUTFChars(env, mmproj, NULL);
    const char *d = dir == NULL ? "" : (*env)->GetStringUTFChars(env, dir, NULL);
    int32_t out_len = 0;
    uint8_t *out = q35_stage(m, p, d, &out_len);
    if (model != NULL) (*env)->ReleaseStringUTFChars(env, model, m);
    if (mmproj != NULL) (*env)->ReleaseStringUTFChars(env, mmproj, p);
    if (dir != NULL) (*env)->ReleaseStringUTFChars(env, dir, d);
    return utf8_string(env, out, out_len);
}

JNIEXPORT jint JNICALL
Java_com_hsh_qwen35_NativeQwen_loadNative(JNIEnv *env, jclass cls, jstring dir, jint ctx, jint edge) {
    (void) cls;
    const char *d = dir == NULL ? "" : (*env)->GetStringUTFChars(env, dir, NULL);
    jint rc = q35_load(d, (int32_t) ctx, (int32_t) edge);
    if (dir != NULL) (*env)->ReleaseStringUTFChars(env, dir, d);
    return rc;
}

JNIEXPORT jstring JNICALL
Java_com_hsh_qwen35_NativeQwen_statusNative(JNIEnv *env, jclass cls) {
    (void) cls;
    int32_t out_len = 0;
    uint8_t *out = q35_status(&out_len);
    return utf8_string(env, out, out_len);
}

JNIEXPORT jstring JNICALL
Java_com_hsh_qwen35_NativeQwen_chatNative(JNIEnv *env, jclass cls, jbyteArray rgba, jint w, jint h, jstring turns) {
    (void) cls;
    const char *t = turns == NULL ? "[]" : (*env)->GetStringUTFChars(env, turns, NULL);
    int32_t out_len = 0;
    uint8_t *out;
    if (rgba == NULL) {
        out = q35_chat(NULL, 0, 0, t, &out_len);
    } else {
        jint len = (*env)->GetArrayLength(env, rgba);
        uint8_t *buf = (uint8_t *) malloc((size_t) (len > 0 ? len : 1));
        if (buf == NULL) {
            if (turns != NULL) (*env)->ReleaseStringUTFChars(env, turns, t);
            return (*env)->NewStringUTF(env, "{\"ok\":false,\"err\":\"out of memory\"}");
        }
        (*env)->GetByteArrayRegion(env, rgba, 0, len, (jbyte *) buf);
        out = q35_chat(buf, (int32_t) w, (int32_t) h, t, &out_len);
        free(buf);
    }
    if (turns != NULL) (*env)->ReleaseStringUTFChars(env, turns, t);
    return utf8_string(env, out, out_len);
}

JNIEXPORT jstring JNICALL
Java_com_hsh_qwen35_NativeQwen_memNative(JNIEnv *env, jclass cls) {
    (void) cls;
    int32_t out_len = 0;
    uint8_t *out = q35_mem(&out_len);
    return utf8_string(env, out, out_len);
}

JNIEXPORT jstring JNICALL
Java_com_hsh_qwen35_NativeQwen_lastErrorNative(JNIEnv *env, jclass cls) {
    (void) cls;
    int32_t out_len = 0;
    uint8_t *out = q35_last_error(&out_len);
    return utf8_string(env, out, out_len);
}
