#include "ocr_engine.h"

#include <MNN/ImageProcess.hpp>
#include <MNN/Interpreter.hpp>
#include <MNN/Tensor.hpp>

#include <chrono>
#include <cstring>

#include "text.h"

namespace oc {

namespace {
constexpr int kRecH = 48;
constexpr int kRecMaxW = 3200;
constexpr int kRecBatchCols = 1280;  // lines per batch x their width, at most

double nowMs() {
    using namespace std::chrono;
    return duration<double, std::milli>(steady_clock::now().time_since_epoch()).count();
}
}  // namespace

std::u32string parseDict(const std::string& utf8) {
    std::u32string all = fromUtf8(utf8), out;
    size_t i = 0;
    while (i < all.size()) {
        size_t j = all.find(U'\n', i);
        if (j == std::u32string::npos) j = all.size();
        size_t e = j;
        if (e > i && all[e - 1] == U'\r') e--;
        if (e > i) out.push_back(all[i]);  // every PP-OCRv6 entry is one code point
        i = j + 1;
    }
    return out;
}

OcrEngine::OcrEngine() = default;
OcrEngine::~OcrEngine() { unload(); }

void OcrEngine::unload() {
    if (det_ && detS_) det_->releaseSession(detS_);
    if (rec_ && recS_) rec_->releaseSession(recS_);
    detS_ = recS_ = nullptr;
    det_.reset();
    rec_.reset();
    detProc_.reset();
    recProc_.reset();
    recHost_.reset();
    detOut_.reset();
    recOut_.reset();
    recTmp_.clear();
    recTmp_.shrink_to_fit();
    detW_ = detH_ = recW_ = recN_ = 0;
}

bool OcrEngine::load(const void* det, size_t detLen, const void* rec, size_t recLen, const std::u32string& dict,
                     const EngineConfig& cfg, std::string* err) {
    unload();
    double t0 = nowMs();
    cfg_ = cfg;
    dict_ = dict;
    det_.reset(MNN::Interpreter::createFromBuffer(det, detLen), MNN::Interpreter::destroy);
    rec_.reset(MNN::Interpreter::createFromBuffer(rec, recLen), MNN::Interpreter::destroy);
    if (!det_ || !rec_) {
        if (err) *err = "模型文件无法解析";
        unload();
        return false;
    }
    // one runtime (thread pool) per network: detection and recognition may want different threads
    auto makeSession = [](MNN::Interpreter* net, int threads, bool big, bool fp16) -> MNN::Session* {
        MNN::ScheduleConfig sc;
        sc.type = MNN_FORWARD_CPU;
        sc.numThread = std::clamp(threads, 1, 8);
        MNN::BackendConfig bc;
        bc.precision = fp16 ? MNN::BackendConfig::Precision_Low : MNN::BackendConfig::Precision_Normal;
        bc.power = big ? MNN::BackendConfig::Power_High : MNN::BackendConfig::Power_Normal;
        bc.memory = MNN::BackendConfig::Memory_Normal;
        sc.backendConfig = &bc;
        auto rt = MNN::Interpreter::createRuntime({sc});
        // planned on the first real input size, not on the model's placeholder size first
        net->setSessionMode(MNN::Interpreter::Session_Resize_Defer);
        return net->createSession(sc, rt);
    };
    detS_ = makeSession(det_.get(), cfg.detThreads, cfg.detBig, cfg.fp16);
    recS_ = makeSession(rec_.get(), cfg.recThreads, cfg.recBig, cfg.fp16);
    if (!detS_ || !recS_) {
        if (err) *err = "无法创建推理会话";
        unload();
        return false;
    }
    // (the model buffers stay: input sizes change, and MNN needs them to re-plan a session)

    MNN::CV::ImageProcess::Config dc;
    dc.filterType = MNN::CV::BILINEAR;
    dc.sourceFormat = MNN::CV::RGBA;
    dc.destFormat = MNN::CV::BGR;
    // PaddleOCR normalises the BGR image with the ImageNet mean/std listed in RGB order, applied in
    // BGR channel order: channel 0 (B) takes 0.485 / 0.229 and so on
    const float mean[3] = {0.485f * 255, 0.456f * 255, 0.406f * 255};
    const float stdv[3] = {0.229f * 255, 0.224f * 255, 0.225f * 255};
    for (int i = 0; i < 3; i++) { dc.mean[i] = mean[i]; dc.normal[i] = 1.f / stdv[i]; }
    dc.wrap = MNN::CV::CLAMP_TO_EDGE;
    detProc_.reset(MNN::CV::ImageProcess::create(dc));

    MNN::CV::ImageProcess::Config rcfg;
    rcfg.filterType = MNN::CV::BILINEAR;
    rcfg.sourceFormat = MNN::CV::RGBA;
    rcfg.destFormat = MNN::CV::BGR;
    for (int i = 0; i < 3; i++) { rcfg.mean[i] = 127.5f; rcfg.normal[i] = 1.f / 127.5f; }
    rcfg.wrap = MNN::CV::CLAMP_TO_EDGE;  // like the official crop (BORDER_REPLICATE)
    recProc_.reset(MNN::CV::ImageProcess::create(rcfg));
    stats.loadMs = nowMs() - t0;
    return true;
}

bool OcrEngine::runSession(MNN::Interpreter* net, MNN::Session* s, const Cancel* cancel) {
    if (!cancel) {
        auto code = net->runSession(s);
        if (code != MNN::NO_ERROR) { lastError = (int)code; return false; }
        return true;
    }
    // checked after each operator: false there stops the run (CALL_BACK_STOP); false before one
    // would only skip that operator and go on through the rest of the network
    auto go = [](const std::vector<MNN::Tensor*>&, const std::string&) { return true; };
    auto check = [cancel](const std::vector<MNN::Tensor*>&, const std::string&) { return !cancelled(cancel); };
    auto code = net->runSessionWithCallBack(s, go, check, true);
    if (cancelled(cancel)) return false;
    if (code != MNN::NO_ERROR) { lastError = (int)code; return false; }
    return true;
}

std::vector<DetBox> OcrEngine::detect(const Image& im, const DetOptions& o, const Cancel* cancel) {
    std::vector<DetBox> none;
    if (!loaded() || im.w < 8 || im.h < 8) return none;
    double t0 = nowMs();
    const int sMin = std::min(im.w, im.h), sMax = std::max(im.w, im.h);
    double ratio = sMin < 736 ? 736.0 / sMin : 1.0;
    if (sMax * ratio > 4000) ratio = 4000.0 / sMax;
    if (o.maxSide > 0 && sMax * ratio > o.maxSide) ratio = (double)o.maxSide / sMax;
    int dh = std::max(32, (int)std::lround(im.h * ratio / 32.0) * 32);
    int dw = std::max(32, (int)std::lround(im.w * ratio / 32.0) * 32);
    MNN::Tensor* input = det_->getSessionInput(detS_, nullptr);
    if (dw != detW_ || dh != detH_) {
        det_->resizeTensor(input, {1, 3, dh, dw});
        det_->resizeSession(detS_);
        detW_ = dw;
        detH_ = dh;
        detOut_.reset();
        stats.resizes++;
    }
    MNN::CV::Matrix m;
    m.setScale((float)im.w / dw, (float)im.h / dh);  // maps network pixels to image pixels
    detProc_->setMatrix(m);
    detProc_->convert(im.px, im.w, im.h, im.stride, input);
    if (cancelled(cancel)) throw Cancelled();
    if (!runSession(det_.get(), detS_, cancel)) {
        if (cancelled(cancel)) throw Cancelled();
        return none;
    }
    MNN::Tensor* out = det_->getSessionOutput(detS_, nullptr);
    if (!detOut_ || detOut_->shape() != out->shape()) detOut_.reset(new MNN::Tensor(out, MNN::Tensor::CAFFE));
    out->copyToHostTensor(detOut_.get());
    const MNN::Tensor& host = *detOut_;
    const int oh = host.height(), ow = host.width();
    auto boxes = dbBoxes(host.host<float>(), ow, oh, im.w, im.h, o.db);
    stats.detMs = nowMs() - t0;
    stats.detW = dw;
    stats.detH = dh;
    return boxes;
}

namespace {
/** recognition input widths come in a few sizes (fewer session re-plans), at most ~20% padding */
int bucketWidth(int rw) {
    // at least 320 like PaddleOCR (its minimum padded width)
    static const int sizes[] = {320, 384, 448, 512, 576, 640, 768, 896, 1024, 1152, 1280, 1536, 1792, 2048, 2560, 3200};
    for (int s : sizes) if (rw <= s) return s;
    return kRecMaxW;
}
int cropWidth(const Quad& q) {
    const float cw = q.width(), ch = q.height();
    if (cw < 1 || ch < 1) return 0;
    return std::clamp((int)std::ceil(kRecH * cw / ch), 1, kRecMaxW);
}
}  // namespace

int OcrEngine::recWidthFor(const Quad& q) { return bucketWidth(std::max(1, cropWidth(q))); }

int OcrEngine::batchFor(int W) const {
    // several short lines in one run: the per-run overhead and the big classifier at the end are
    // shared (measured: a third less time per line at width 320). Capped by the total width, which
    // also caps the output (steps x 18710 classes) at what one 1280-wide line makes.
    return std::clamp(kRecBatchCols / W, 1, std::max(1, cfg_.recBatch));
}

void OcrEngine::recBatch(const Image& im, const Quad* const* qs, int n, int W, RecText* out, const Cancel* cancel) {
    MNN::Tensor* input = rec_->getSessionInput(recS_, nullptr);
    if (W != recW_ || n != recN_) {
        rec_->resizeTensor(input, {n, 3, kRecH, W});
        rec_->resizeSession(recS_);
        recW_ = W;
        recN_ = n;
        recHost_.reset(MNN::Tensor::create<float>({n, kRecH, W, 3}, nullptr, MNN::Tensor::TENSORFLOW));
        recOut_.reset();
        stats.resizes++;
    }
    float* hp = recHost_->host<float>();
    const size_t plane = (size_t)W * kRecH * 3;
    std::memset(hp, 0, sizeof(float) * plane * n);  // padding = 0 after normalisation
    std::vector<int> rws(n);
    for (int b = 0; b < n; b++) {
        const Quad& q = *qs[b];
        const int rw = cropWidth(q);
        rws[b] = rw;
        // network pixel (x, y) -> image point: (0,0) -> p0, (rw,0) -> p1, (0,48) -> p3
        MNN::CV::Point dst[3] = {{0, 0}, {(float)rw, 0}, {0, (float)kRecH}};
        MNN::CV::Point src[3] = {{q.p[0].x, q.p[0].y}, {q.p[1].x, q.p[1].y}, {q.p[3].x, q.p[3].y}};
        MNN::CV::Matrix m;
        m.setPolyToPoly(dst, src, 3);
        recProc_->setMatrix(m);
        recTmp_.resize((size_t)rw * kRecH * 3);
        recProc_->convert(im.px, im.w, im.h, im.stride, recTmp_.data(), rw, kRecH, 3, 0, halide_type_of<float>());
        float* dstp = hp + plane * b;
        for (int y = 0; y < kRecH; y++)
            std::memcpy(dstp + (size_t)y * W * 3, recTmp_.data() + (size_t)y * rw * 3, sizeof(float) * rw * 3);
    }
    input->copyFromHostTensor(recHost_.get());
    if (cancelled(cancel)) throw Cancelled();
    if (!runSession(rec_.get(), recS_, cancel)) {
        if (cancelled(cancel)) throw Cancelled();
        for (int b = 0; b < n; b++) out[b] = RecText();
        return;
    }
    MNN::Tensor* o = rec_->getSessionOutput(recS_, nullptr);
    if (!recOut_ || recOut_->shape() != o->shape()) recOut_.reset(new MNN::Tensor(o, MNN::Tensor::CAFFE));
    o->copyToHostTensor(recOut_.get());
    const MNN::Tensor& host = *recOut_;
    const auto shape = host.shape();  // [n, T, C]
    if (shape.size() < 3 || shape[0] != n) {
        for (int b = 0; b < n; b++) out[b] = RecText();
        return;
    }
    const int T = shape[1], C = shape[2];
    for (int b = 0; b < n; b++)
        out[b] = ctcDecode(host.host<float>() + (size_t)b * T * C, T, C, dict_, (float)rws[b] / W);
}

std::vector<RecText> OcrEngine::recognizeQuads(const Image& im, const std::vector<Quad>& qs, const Cancel* cancel) {
    std::vector<RecText> out(qs.size());
    if (!loaded() || qs.empty()) return out;
    double t0 = nowMs();
    // grouped by network input width (fewer re-plans, and batches need one width)
    std::vector<int> order;
    order.reserve(qs.size());
    for (size_t i = 0; i < qs.size(); i++) if (cropWidth(qs[i]) > 0) order.push_back((int)i);
    std::stable_sort(order.begin(), order.end(), [&](int a, int b) { return recWidthFor(qs[a]) < recWidthFor(qs[b]); });
    std::vector<const Quad*> group;
    std::vector<RecText> res;
    size_t k = 0;
    while (k < order.size()) {
        const int W = recWidthFor(qs[order[k]]);
        const int maxN = batchFor(W);
        group.clear();
        while (k < order.size() && (int)group.size() < maxN && recWidthFor(qs[order[k]]) == W) group.push_back(&qs[order[k++]]);
        res.resize(group.size());
        recBatch(im, group.data(), (int)group.size(), W, res.data(), cancel);
        for (size_t b = 0; b < group.size(); b++) out[group[b] - qs.data()] = std::move(res[b]);
    }
    stats.recLines += (int)order.size();
    stats.recMs = (stats.recMs < 0 ? 0 : stats.recMs) + (nowMs() - t0);
    return out;
}

RecText OcrEngine::recOnce(const Image& im, const Quad& q, const Cancel* cancel) {
    RecText r;
    const int W = recWidthFor(q);
    if (cropWidth(q) <= 0) return r;
    const Quad* p = &q;
    recBatch(im, &p, 1, W, &r, cancel);
    return r;
}

namespace {
Quad turned(const Quad& q) {
    Quad rot;
    rot.p[0] = q.p[1]; rot.p[1] = q.p[2]; rot.p[2] = q.p[3]; rot.p[3] = q.p[0];
    return rot;
}
bool looksVertical(const Quad& q) { return q.height() >= 1.5f * q.width(); }
}  // namespace

std::vector<OcrLine> OcrEngine::recognizeLines(const Image& im, const std::vector<Quad>& qs, const Cancel* cancel) {
    // PaddleOCR turns tall crops a quarter (vertical text); a short horizontal word in a narrow box
    // looks the same, so both readings are tried and the more confident one wins
    std::vector<Quad> all(qs.begin(), qs.end());
    std::vector<int> alt(qs.size(), -1);
    for (size_t i = 0; i < qs.size(); i++)
        if (looksVertical(qs[i])) { alt[i] = (int)all.size(); all.push_back(turned(qs[i])); }
    auto rec = recognizeQuads(im, all, cancel);
    std::vector<OcrLine> out(qs.size());
    for (size_t i = 0; i < qs.size(); i++) {
        OcrLine& line = out[i];
        line.quad = qs[i];
        line.box = qs[i].bounds();
        line.rec = std::move(rec[i]);
        if (alt[i] >= 0 && rec[alt[i]].conf > line.rec.conf && !rec[alt[i]].text.empty()) {
            line.rec = std::move(rec[alt[i]]);
            line.quad = all[alt[i]];
        }
    }
    return out;
}

OcrLine OcrEngine::recognize(const Image& im, const Quad& q, const Cancel* cancel) {
    auto v = recognizeLines(im, {q}, cancel);
    return std::move(v[0]);
}

}  // namespace oc
