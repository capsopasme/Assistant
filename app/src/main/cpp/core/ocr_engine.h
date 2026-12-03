// PP-OCRv6 small (detection + recognition) on MNN, CPU.
//
// Pre-processing follows PaddleOCR exactly where it matters for accuracy (BGR channel order,
// ImageNet mean/std for detection, (v/255-0.5)/0.5 for recognition, recognition height 48 with
// zero padding to at least 320, official DB post-processing). Images are sampled straight from
// the screenshot by MNN's NEON image processor: crop, rotate, scale and normalise in one pass.
#pragma once

#include <memory>
#include <mutex>

#include "common.h"
#include "ctc.h"
#include "db_post.h"

namespace MNN {
class Interpreter;
class Session;
class Tensor;
namespace CV { class ImageProcess; }
}  // namespace MNN

namespace oc {

/** Threads and cores, separately for detection (one big image) and recognition (many small ones). */
struct EngineConfig {
    int detThreads = 4, recThreads = 4;
    bool fp16 = false;   // ARMv8.2 half-precision arithmetic (only where the CPU has it)
    // MNN Power_High: the threads are kept off the little cores (the biggest cluster first, then the
    // next one, until there are as many cores as threads); otherwise the system places them
    bool detBig = false, recBig = false;
    int recBatch = 4;    // short lines of equal input width read together, at most this many
};

struct DetOptions {
    /** 0: PaddleOCR's own rule (short side at least 736, long side at most 4000; a phone screenshot
     *  is used at full resolution); otherwise the long side is capped at this */
    int maxSide = 0;
    DbParams db;
};

/** A recognized line, in reading orientation (quad.p[0] -> p[1] is the reading direction). */
struct OcrLine {
    Quad quad;
    Box box;  // bounds of the quad
    RecText rec;
    float detScore = 0;
};

/** detMs: the last detection; rec*: summed since the models were loaded (resizes: session re-plans) */
struct EngineStats {
    double loadMs = -1, detMs = -1, recMs = -1;
    int detW = 0, detH = 0, recLines = 0, resizes = 0;
};

class OcrEngine {
public:
    OcrEngine();
    ~OcrEngine();
    OcrEngine(const OcrEngine&) = delete;
    OcrEngine& operator=(const OcrEngine&) = delete;

    /** loads both models (the buffers are copied, the caller may free them) and the dictionary */
    bool load(const void* det, size_t detLen, const void* rec, size_t recLen, const std::u32string& dict,
              const EngineConfig& cfg, std::string* err);
    void unload();
    bool loaded() const { return detS_ != nullptr && recS_ != nullptr; }
    const EngineConfig& config() const { return cfg_; }

    std::vector<DetBox> detect(const Image& im, const DetOptions& o, const Cancel* cancel);
    /** lines; vertical boxes (height >= 1.5 x width) are tried both ways, the better kept */
    std::vector<OcrLine> recognizeLines(const Image& im, const std::vector<Quad>& qs, const Cancel* cancel);
    OcrLine recognize(const Image& im, const Quad& q, const Cancel* cancel);
    /** lines read exactly along their quads (no rotation attempt), batched */
    std::vector<RecText> recognizeQuads(const Image& im, const std::vector<Quad>& qs, const Cancel* cancel);
    /** one line read exactly along [reading] (no rotation attempt) */
    RecText recognizeQuad(const Image& im, const Quad& reading, const Cancel* cancel) { return recOnce(im, reading, cancel); }
    /** the network input width a line would get (for grouping lines with equal widths) */
    static int recWidthFor(const Quad& q);

    EngineStats stats;
    int lastError = 0;  // MNN error code of the last failed run (0: none)

private:
    RecText recOnce(const Image& im, const Quad& reading, const Cancel* cancel);
    void recBatch(const Image& im, const Quad* const* qs, int n, int W, RecText* out, const Cancel* cancel);
    int batchFor(int W) const;
    bool runSession(MNN::Interpreter* net, MNN::Session* s, const Cancel* cancel);

    EngineConfig cfg_;
    std::u32string dict_;
    std::shared_ptr<MNN::Interpreter> det_, rec_;
    MNN::Session* detS_ = nullptr;
    MNN::Session* recS_ = nullptr;
    int detW_ = 0, detH_ = 0, recW_ = 0, recN_ = 0;
    std::unique_ptr<MNN::CV::ImageProcess> detProc_, recProc_;
    std::vector<float> recTmp_;
    std::unique_ptr<MNN::Tensor> recHost_;
    // host copies of the outputs (detection map ~10 MB, recognition up to ~12 MB per batch): kept
    // while the input size stays, instead of allocated and freed on every run
    std::unique_ptr<MNN::Tensor> detOut_, recOut_;
};

/** UTF-8 dictionary text (one entry per line) -> code points */
std::u32string parseDict(const std::string& utf8);

}  // namespace oc
