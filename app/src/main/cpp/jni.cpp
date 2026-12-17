// Thin JNI bridge to whisper.cpp: load a model, transcribe 16 kHz mono audio, free.
#include <jni.h>
#include <string>
#include "whisper.h"

extern "C" JNIEXPORT jlong JNICALL
Java_app_plainpod_Whisper_nativeInit(JNIEnv *env, jclass, jstring path) {
    const char *p = env->GetStringUTFChars(path, nullptr);
    whisper_context_params cp = whisper_context_default_params();
    whisper_context *ctx = whisper_init_from_file_with_params(p, cp);
    env->ReleaseStringUTFChars(path, p);
    return reinterpret_cast<jlong>(ctx);
}

// Returns UTF-8 lines of "t0_ms<TAB>t1_ms<TAB>text".
extern "C" JNIEXPORT jbyteArray JNICALL
Java_app_plainpod_Whisper_nativeTranscribe(JNIEnv *env, jclass, jlong handle, jfloatArray samples, jint threads) {
    auto *ctx = reinterpret_cast<whisper_context *>(handle);
    std::string out;
    if (ctx != nullptr) {
        jsize n = env->GetArrayLength(samples);
        jfloat *data = env->GetFloatArrayElements(samples, nullptr);
        whisper_full_params wp = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
        wp.n_threads = threads;
        wp.language = "en";
        wp.translate = false;
        wp.no_context = true;
        wp.print_progress = false;
        wp.print_realtime = false;
        wp.print_special = false;
        wp.print_timestamps = false;
        wp.suppress_blank = true;
        int rc = whisper_full(ctx, wp, data, n);
        env->ReleaseFloatArrayElements(samples, data, JNI_ABORT);
        if (rc == 0) {
            int ns = whisper_full_n_segments(ctx);
            for (int i = 0; i < ns; i++) {
                std::string text = whisper_full_get_segment_text(ctx, i);
                for (char &c : text) if (c == '\t' || c == '\n' || c == '\r') c = ' ';
                out += std::to_string(whisper_full_get_segment_t0(ctx, i) * 10);
                out += '\t';
                out += std::to_string(whisper_full_get_segment_t1(ctx, i) * 10);
                out += '\t';
                out += text;
                out += '\n';
            }
        }
    }
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(out.size()));
    env->SetByteArrayRegion(arr, 0, static_cast<jsize>(out.size()), reinterpret_cast<const jbyte *>(out.data()));
    return arr;
}

extern "C" JNIEXPORT void JNICALL
Java_app_plainpod_Whisper_nativeFree(JNIEnv *, jclass, jlong handle) {
    auto *ctx = reinterpret_cast<whisper_context *>(handle);
    if (ctx != nullptr) whisper_free(ctx);
}
