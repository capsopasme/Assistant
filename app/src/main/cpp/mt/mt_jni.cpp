// JNI bridge for io.github.capsopasme.assistant.translate.MtNative (loaded only in the ":translate"
// process). One Handle per loaded model; create/load/translate/destroy run on the service's one
// worker thread, cancel()/abort() may come from any thread. Texts cross the boundary as UTF-16 (GetStringChars / NewString): modified UTF-8
// would mangle anything outside the BMP (emoji).
#include <android/log.h>
#include <jni.h>

#include <memory>
#include <string>

#include "mt_engine.h"

#define LOG_TAG "MtNative"

namespace {

thread_local std::string gLastError;

mt::Engine* E(jlong h) { return reinterpret_cast<mt::Engine*>(h); }

std::string utf8(JNIEnv* env, jstring s) {
    if (!s) return {};
    const jsize n = env->GetStringLength(s);
    const jchar* w = env->GetStringChars(s, nullptr);
    if (!w) return {};
    std::string out;
    out.reserve(n * 3);
    for (jsize i = 0; i < n; i++) {
        uint32_t c = w[i];
        if (c >= 0xD800 && c <= 0xDBFF && i + 1 < n && w[i + 1] >= 0xDC00 && w[i + 1] <= 0xDFFF) {
            c = 0x10000 + ((c - 0xD800) << 10) + (w[i + 1] - 0xDC00);
            i++;
        } else if (c >= 0xD800 && c <= 0xDFFF) {
            c = 0xFFFD;  // lone surrogate
        }
        if (c < 0x80) {
            out += (char)c;
        } else if (c < 0x800) {
            out += (char)(0xC0 | (c >> 6));
            out += (char)(0x80 | (c & 0x3F));
        } else if (c < 0x10000) {
            out += (char)(0xE0 | (c >> 12));
            out += (char)(0x80 | ((c >> 6) & 0x3F));
            out += (char)(0x80 | (c & 0x3F));
        } else {
            out += (char)(0xF0 | (c >> 18));
            out += (char)(0x80 | ((c >> 12) & 0x3F));
            out += (char)(0x80 | ((c >> 6) & 0x3F));
            out += (char)(0x80 | (c & 0x3F));
        }
    }
    env->ReleaseStringChars(s, w);
    return out;
}

// The engine's texts are valid UTF-8, its error messages (llama.cpp log lines) need not be: anything
// invalid becomes U+FFFD first, so the decoding below only ever sees well-formed sequences.
jstring jstr(JNIEnv* env, const std::string& in) {
    const std::string s = mt::utf8_sanitize(in);
    std::u16string w;
    w.reserve(s.size());
    const unsigned char* p = (const unsigned char*)s.data();
    size_t n = s.size(), i = 0;
    while (i < n) {
        uint32_t c = p[i];
        int len = c < 0x80 ? 1 : (c >> 5) == 0x6 ? 2 : (c >> 4) == 0xE ? 3 : (c >> 3) == 0x1E ? 4 : 1;
        if (i + len > n) len = 1;
        if (len > 1) {
            c &= 0xFF >> (len + 1);
            for (int k = 1; k < len; k++) c = (c << 6) | (p[i + k] & 0x3F);
        } else if (c >= 0x80) {
            c = 0xFFFD;
        }
        i += len;
        if (c < 0x10000) {
            w.push_back((char16_t)c);
        } else {
            c -= 0x10000;
            w.push_back((char16_t)(0xD800 + (c >> 10)));
            w.push_back((char16_t)(0xDC00 + (c & 0x3FF)));
        }
    }
    return env->NewString(reinterpret_cast<const jchar*>(w.data()), (jsize)w.size());
}

}  // namespace

extern "C" {

JNIEXPORT jint JNI_OnLoad(JavaVM*, void*) {
    mt::set_log_sink([](int level, const char* text) {
        // ggml_log_level: 2 info, 3 warn, 4 error; info is one line per tensor group: not logged
        if (level == 3) __android_log_write(ANDROID_LOG_WARN, LOG_TAG, text);
        else if (level == 4) __android_log_write(ANDROID_LOG_ERROR, LOG_TAG, text);
    });
    return JNI_VERSION_1_6;
}

JNIEXPORT jlong JNICALL Java_io_github_capsopasme_assistant_translate_MtNative_create(
    JNIEnv* env, jobject, jint threads, jintArray cpus, jint nCtx, jboolean warmup) {
    mt::Config cfg;
    cfg.nice = 0;  // the worker thread's own priority (set in Kotlin) carries over to the compute threads
    if (threads > 0) cfg.n_threads = threads;
    if (nCtx >= 256) cfg.n_ctx = nCtx;
    cfg.warmup = warmup;
    if (cpus) {
        jsize n = env->GetArrayLength(cpus);
        jint* c = env->GetIntArrayElements(cpus, nullptr);
        for (jsize i = 0; c && i < n; i++) cfg.cpus.push_back(c[i]);
        if (c) env->ReleaseIntArrayElements(cpus, c, JNI_ABORT);
    }
    return reinterpret_cast<jlong>(new mt::Engine(cfg));
}

JNIEXPORT jstring JNICALL Java_io_github_capsopasme_assistant_translate_MtNative_load(
    JNIEnv* env, jobject, jlong h, jstring path) {
    if (!h) return jstr(env, "no engine");
    if (E(h)->load(utf8(env, path))) return nullptr;
    return jstr(env, E(h)->error());
}

// stats (optional, >= 8): status, prompt tokens, reused tokens, generated tokens, prompt ms,
// generation ms, stopped by EOS, loop cut. Returns null unless status is ok; see lastError().
JNIEXPORT jstring JNICALL Java_io_github_capsopasme_assistant_translate_MtNative_translate(
    JNIEnv* env, jobject, jlong h, jlong id, jstring text, jstring target, jstring source, jstring context,
    jboolean greedy, jint timeoutMs, jobject listener, jint partialMs, jlongArray stats) {
    gLastError.clear();
    if (!h) {
        gLastError = "no engine";
        return nullptr;
    }
    mt::Request req;
    req.text = utf8(env, text);
    req.target = utf8(env, target);
    req.source = utf8(env, source);
    req.context = utf8(env, context);
    req.greedy = greedy;
    req.timeout_ms = timeoutMs;
    req.id = (uint64_t)id;

    mt::PartialFn partial;
    jmethodID onPartial = nullptr;
    if (listener) {
        jclass cls = env->GetObjectClass(listener);
        onPartial = env->GetMethodID(cls, "onPartial", "(Ljava/lang/String;)V");
        env->DeleteLocalRef(cls);
        if (!onPartial) env->ExceptionClear();
    }
    if (listener && onPartial) {
        partial = [env, listener, onPartial](const std::string& s) {
            jstring js = jstr(env, s);
            env->CallVoidMethod(listener, onPartial, js);
            if (env->ExceptionCheck()) env->ExceptionClear();  // a listener bug must not break the translation
            env->DeleteLocalRef(js);
        };
    }

    mt::Result r = E(h)->translate(req, partial, partialMs > 0 ? partialMs : 150);
    if (stats && env->GetArrayLength(stats) >= 8) {
        jlong v[8] = {(jlong)r.status, r.prompt_tokens, r.reused_tokens, r.gen_tokens,
                      (jlong)r.prompt_ms, (jlong)r.gen_ms, r.stopped_by_eos ? 1 : 0, r.loop_cut ? 1 : 0};
        env->SetLongArrayRegion(stats, 0, 8, v);
    }
    if (r.status != mt::Status::ok) {
        gLastError = r.error;
        return nullptr;
    }
    return jstr(env, r.text);
}

JNIEXPORT jstring JNICALL Java_io_github_capsopasme_assistant_translate_MtNative_lastError(JNIEnv* env, jobject) {
    return gLastError.empty() ? nullptr : jstr(env, gLastError);
}

JNIEXPORT void JNICALL Java_io_github_capsopasme_assistant_translate_MtNative_cancel(JNIEnv*, jobject, jlong h, jlong id) {
    if (h) E(h)->cancel((uint64_t)id);
}

JNIEXPORT void JNICALL Java_io_github_capsopasme_assistant_translate_MtNative_abort(JNIEnv*, jobject, jlong h) {
    if (h) E(h)->abort();
}

JNIEXPORT void JNICALL Java_io_github_capsopasme_assistant_translate_MtNative_clearCache(JNIEnv*, jobject, jlong h) {
    if (h) E(h)->clear_cache();
}

JNIEXPORT jstring JNICALL Java_io_github_capsopasme_assistant_translate_MtNative_describe(JNIEnv* env, jobject, jlong h) {
    return jstr(env, h ? E(h)->describe() : std::string());
}

JNIEXPORT void JNICALL Java_io_github_capsopasme_assistant_translate_MtNative_destroy(JNIEnv*, jobject, jlong h) {
    delete E(h);
}

}  // extern "C"
