// JNI bridge for io.github.capsopasme.assistant.ocr.OcrNative (loaded only in the ":ocr" process).
// Every call gets the pixels again (a direct buffer over shared memory): nothing about an image is
// kept here between calls. A cancelled call returns null.
#include <android/log.h>
#include <jni.h>

#include <memory>
#include <mutex>
#include <string>

#include "../core/masker.h"
#include "../core/ocr_engine.h"
#include "../core/text.h"

using namespace oc;

#define LOG_TAG "OcrNative"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

struct Handle {
    OcrEngine eng;
    Cancel cancel{false};
    std::mutex m;  // one network run at a time; cancel() doesn't take it
};

thread_local std::string gLastError;

Handle* H(jlong h) { return reinterpret_cast<Handle*>(h); }

bool image(JNIEnv* env, jobject buf, jint w, jint h, jint stride, Image* out) {
    if (!buf || w <= 0 || h <= 0 || stride < w * 4) return false;
    auto* p = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buf));
    jlong cap = env->GetDirectBufferCapacity(buf);
    if (!p || cap < (jlong)stride * h) return false;
    *out = Image{p, w, h, stride};
    return true;
}

std::string str(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string r(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return r;
}

jstring jstr(JNIEnv* env, const std::string& s) {
    // NewStringUTF wants modified UTF-8: go through UTF-16 for anything outside the BMP
    std::u32string u = fromUtf8(s);
    std::u16string w;
    w.reserve(u.size());
    for (char32_t c : u) {
        if (c < 0x10000) w.push_back((char16_t)c);
        else { c -= 0x10000; w.push_back((char16_t)(0xD800 + (c >> 10))); w.push_back((char16_t)(0xDC00 + (c & 0x3FF))); }
    }
    return env->NewString(reinterpret_cast<const jchar*>(w.data()), (jsize)w.size());
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_io_github_capsopasme_assistant_ocr_OcrNative_create(
    JNIEnv* env, jobject, jobject det, jobject rec, jstring dict, jint threads, jboolean fp16, jboolean bigCores) {
    gLastError.clear();
    void* d = env->GetDirectBufferAddress(det);
    void* r = env->GetDirectBufferAddress(rec);
    if (!d || !r) { gLastError = "模型缓冲无效"; return 0; }
    auto h = std::make_unique<Handle>();
    EngineConfig cfg;
    cfg.threads = threads;
    cfg.fp16 = fp16;
    cfg.bigCores = bigCores;
    std::string err;
    if (!h->eng.load(d, (size_t)env->GetDirectBufferCapacity(det), r, (size_t)env->GetDirectBufferCapacity(rec),
                     parseDict(str(env, dict)), cfg, &err)) {
        gLastError = err;
        return 0;
    }
    return reinterpret_cast<jlong>(h.release());
}

JNIEXPORT jstring JNICALL Java_io_github_capsopasme_assistant_ocr_OcrNative_lastError(JNIEnv* env, jobject) {
    return gLastError.empty() ? nullptr : jstr(env, gLastError);
}

JNIEXPORT void JNICALL Java_io_github_capsopasme_assistant_ocr_OcrNative_destroy(JNIEnv*, jobject, jlong h) {
    if (!h) return;
    H(h)->cancel = true;
    { std::lock_guard<std::mutex> g(H(h)->m); }
    delete H(h);
}

JNIEXPORT void JNICALL Java_io_github_capsopasme_assistant_ocr_OcrNative_cancel(JNIEnv*, jobject, jlong h) {
    if (h) H(h)->cancel = true;
}

/** boxes: per box l, t, r, b (bounds) then the quad's 8 coordinates */
JNIEXPORT jfloatArray JNICALL Java_io_github_capsopasme_assistant_ocr_OcrNative_detect(
    JNIEnv* env, jobject, jlong h, jobject px, jint w, jint hh, jint stride, jint maxSide) {
    if (!h) return nullptr;
    Image im;
    if (!image(env, px, w, hh, stride, &im)) return nullptr;
    std::lock_guard<std::mutex> g(H(h)->m);
    H(h)->cancel = false;
    try {
        DetOptions o;
        o.maxSide = maxSide;
        auto boxes = H(h)->eng.detect(im, o, &H(h)->cancel);
        std::vector<float> out;
        out.reserve(boxes.size() * 12);
        for (auto& b : boxes) {
            Box bb = clampBox(b.quad.bounds(), w, hh);
            out.insert(out.end(), {(float)bb.l, (float)bb.t, (float)bb.r, (float)bb.b});
            for (auto& p : b.quad.p) { out.push_back(p.x); out.push_back(p.y); }
        }
        jfloatArray arr = env->NewFloatArray((jsize)out.size());
        env->SetFloatArrayRegion(arr, 0, (jsize)out.size(), out.data());
        return arr;
    } catch (const Cancelled&) {
        return nullptr;
    } catch (const std::exception& e) {
        LOGW("detect: %s", e.what());
        return nullptr;
    }
}

/** texts for the given quads (8 floats each); a line read with less than minConf comes back "" */
JNIEXPORT jobjectArray JNICALL Java_io_github_capsopasme_assistant_ocr_OcrNative_recognize(
    JNIEnv* env, jobject, jlong h, jobject px, jint w, jint hh, jint stride, jfloatArray quads, jfloat minConf) {
    if (!h || !quads) return nullptr;
    Image im;
    if (!image(env, px, w, hh, stride, &im)) return nullptr;
    jsize n = env->GetArrayLength(quads) / 8;
    std::vector<float> q((size_t)n * 8);
    env->GetFloatArrayRegion(quads, 0, n * 8, q.data());
    std::lock_guard<std::mutex> g(H(h)->m);
    H(h)->cancel = false;
    try {
        std::vector<std::string> texts(n);
        // grouped by network input width: fewer session re-plans
        std::vector<int> order(n);
        for (int i = 0; i < n; i++) order[i] = i;
        std::vector<Quad> qs(n);
        for (int i = 0; i < n; i++)
            for (int k = 0; k < 4; k++) qs[i].p[k] = Pt{q[i * 8 + k * 2], q[i * 8 + k * 2 + 1]};
        std::stable_sort(order.begin(), order.end(), [&](int a, int b) { return OcrEngine::recWidthFor(qs[a]) < OcrEngine::recWidthFor(qs[b]); });
        for (int i : order) {
            OcrLine l = H(h)->eng.recognize(im, qs[i], &H(h)->cancel);
            if (l.rec.conf >= minConf) texts[i] = toUtf8(l.rec.text);
        }
        jobjectArray arr = env->NewObjectArray(n, env->FindClass("java/lang/String"), nullptr);
        for (int i = 0; i < n; i++) {
            jstring s = jstr(env, texts[i]);
            env->SetObjectArrayElement(arr, i, s);
            env->DeleteLocalRef(s);
        }
        return arr;
    } catch (const Cancelled&) {
        return nullptr;
    } catch (const std::exception& e) {
        LOGW("recognize: %s", e.what());
        return nullptr;
    }
}

/** the masks for a screenshot, as JSON (see MaskPlan::writeJson); withText adds the recognized lines */
JNIEXPORT jstring JNICALL Java_io_github_capsopasme_assistant_ocr_OcrNative_planMasks(
    JNIEnv* env, jobject, jlong h, jobject px, jint w, jint hh, jint stride, jstring config, jboolean withText) {
    if (!h) return nullptr;
    Image im;
    if (!image(env, px, w, hh, stride, &im)) return nullptr;
    MaskConfig cfg = MaskConfig::fromJson(str(env, config));
    std::lock_guard<std::mutex> g(H(h)->m);
    H(h)->cancel = false;
    try {
        MaskPlan plan = planMasks(H(h)->eng, im, cfg, &H(h)->cancel);
        Json j;
        j.beginObject();
        plan.writeJson(j, withText);
        j.endObject();
        return jstr(env, j.str());
    } catch (const Cancelled&) {
        return nullptr;
    } catch (const std::exception& e) {
        LOGW("planMasks: %s", e.what());
        return nullptr;
    }
}

JNIEXPORT jstring JNICALL Java_io_github_capsopasme_assistant_ocr_OcrNative_stats(JNIEnv* env, jobject, jlong h) {
    if (!h) return jstr(env, "{}");
    const EngineStats& s = H(h)->eng.stats;
    Json j;
    j.beginObject();
    j.key("loadMs").num(s.loadMs).key("detMs").num(s.detMs).key("recMs").num(s.recMs);
    j.key("detW").num(s.detW).key("detH").num(s.detH).key("recLines").num(s.recLines).key("resizes").num(s.resizes);
    j.key("threads").num(H(h)->eng.config().threads).key("fp16").boolean(H(h)->eng.config().fp16);
    j.endObject();
    return jstr(env, j.str());
}

}  // extern "C"
