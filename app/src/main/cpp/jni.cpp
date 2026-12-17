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

static void clean(std::string &t) {
    for (char &c : t) if (c == '\t' || c == '\n' || c == '\r') c = ' ';
}

// Returns UTF-8 lines: "S<TAB>t0_ms<TAB>t1_ms<TAB>segment text", each followed by its
// tokens as "T<TAB>t0_ms<TAB>t1_ms<TAB>token text" (a leading space starts a new word).
extern "C" JNIEXPORT jbyteArray JNICALL
Java_app_plainpod_Whisper_nativeTranscribe(JNIEnv *env, jclass, jlong handle, jfloatArray samples, jint threads, jint careful) {
    auto *ctx = reinterpret_cast<whisper_context *>(handle);
    std::string out;
    if (ctx != nullptr) {
        jsize n = env->GetArrayLength(samples);
        jfloat *data = env->GetFloatArrayElements(samples, nullptr);
        // "Careful" is the retry pass for stretches the first pass skipped: beam search, and
        // never throw a window away as "no speech" (music beds under talk often trip that).
        whisper_full_params wp = whisper_full_default_params(careful ? WHISPER_SAMPLING_BEAM_SEARCH : WHISPER_SAMPLING_GREEDY);
        if (careful) {
            wp.beam_search.beam_size = 5;
            wp.no_speech_thold = 1.0f;
            wp.logprob_thold = -10.0f;
        }
        wp.n_threads = threads;
        wp.language = "en";
        wp.translate = false;
        wp.no_context = true;
        wp.print_progress = false;
        wp.print_realtime = false;
        wp.print_special = false;
        wp.print_timestamps = false;
        wp.suppress_blank = true;
        wp.token_timestamps = true;
        int rc = whisper_full(ctx, wp, data, n);
        env->ReleaseFloatArrayElements(samples, data, JNI_ABORT);
        if (rc == 0) {
            int ns = whisper_full_n_segments(ctx);
            const whisper_token eot = whisper_token_eot(ctx);
            for (int i = 0; i < ns; i++) {
                std::string text = whisper_full_get_segment_text(ctx, i);
                clean(text);
                out += "S\t" + std::to_string(whisper_full_get_segment_t0(ctx, i) * 10) + '\t' +
                       std::to_string(whisper_full_get_segment_t1(ctx, i) * 10) + '\t' + text + '\n';
                // Per-token timing, for highlighting the spoken word while playing.
                int nt = whisper_full_n_tokens(ctx, i);
                for (int j = 0; j < nt; j++) {
                    whisper_token_data td = whisper_full_get_token_data(ctx, i, j);
                    if (td.id >= eot) continue;
                    std::string tok = whisper_full_get_token_text(ctx, i, j);
                    clean(tok);
                    if (tok.empty()) continue;
                    out += "T\t" + std::to_string(td.t0 * 10) + '\t' + std::to_string(td.t1 * 10) + '\t' + tok + '\n';
                }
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
