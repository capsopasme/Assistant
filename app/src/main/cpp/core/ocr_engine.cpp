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
    recTmp_.clear();
    recTmp_.shrink_to_fit();
    detW_ = detH_ = recW_ = 0;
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
    MNN::ScheduleConfig sc;
    sc.type = MNN_FORWARD_CPU;
    sc.numThread = std::max(1, cfg.threads);
    MNN::BackendConfig bc;
    bc.precision = cfg.fp16 ? MNN::BackendConfig::Precision_Low : MNN::BackendConfig::Precision_Normal;
    bc.power = cfg.bigCores ? MNN::BackendConfig::Power_High : MNN::BackendConfig::Power_Normal;
    bc.memory = MNN::BackendConfig::Memory_Normal;
    sc.backendConfig = &bc;
    // one runtime (one thread pool) for both networks
    auto rt = MNN::Interpreter::createRuntime({sc});
    detS_ = det_->createSession(sc, rt);
    recS_ = rec_->createSession(sc, rt);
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
    auto check = [cancel](const std::vector<MNN::Tensor*>&, const std::string&) { return !cancelled(cancel); };
    auto code = net->runSessionWithCallBack(s, check, [](const std::vector<MNN::Tensor*>&, const std::string&) { return true; }, true);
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
    MNN::Tensor host(out, MNN::Tensor::CAFFE);
    out->copyToHostTensor(&host);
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

RecText OcrEngine::recOnce(const Image& im, const Quad& q, const Cancel* cancel) {
    RecText none;
    const int rw = cropWidth(q);
    if (rw <= 0) return none;
    const int W = bucketWidth(rw);
    MNN::Tensor* input = rec_->getSessionInput(recS_, nullptr);
    if (W != recW_) {
        rec_->resizeTensor(input, {1, 3, kRecH, W});
        rec_->resizeSession(recS_);
        recW_ = W;
        recHost_.reset(MNN::Tensor::create<float>({1, kRecH, W, 3}, nullptr, MNN::Tensor::TENSORFLOW));
        stats.resizes++;
    }
    // network pixel (x, y) -> image point: (0,0) -> p0, (rw,0) -> p1, (0,48) -> p3
    MNN::CV::Point dst[3] = {{0, 0}, {(float)rw, 0}, {0, (float)kRecH}};
    MNN::CV::Point src[3] = {{q.p[0].x, q.p[0].y}, {q.p[1].x, q.p[1].y}, {q.p[3].x, q.p[3].y}};
    MNN::CV::Matrix m;
    m.setPolyToPoly(dst, src, 3);
    recProc_->setMatrix(m);
    recTmp_.resize((size_t)rw * kRecH * 3);
    recProc_->convert(im.px, im.w, im.h, im.stride, recTmp_.data(), rw, kRecH, 3, 0, halide_type_of<float>());
    float* hp = recHost_->host<float>();
    std::memset(hp, 0, sizeof(float) * (size_t)W * kRecH * 3);  // padding = 0 after normalisation
    for (int y = 0; y < kRecH; y++) std::memcpy(hp + (size_t)y * W * 3, recTmp_.data() + (size_t)y * rw * 3, sizeof(float) * rw * 3);
    input->copyFromHostTensor(recHost_.get());
    if (cancelled(cancel)) throw Cancelled();
    if (!runSession(rec_.get(), recS_, cancel)) {
        if (cancelled(cancel)) throw Cancelled();
        return none;
    }
    MNN::Tensor* out = rec_->getSessionOutput(recS_, nullptr);
    MNN::Tensor host(out, MNN::Tensor::CAFFE);
    out->copyToHostTensor(&host);
    const auto shape = host.shape();  // [1, T, C]
    if (shape.size() < 3) return none;
    const int T = shape[shape.size() - 2], C = shape[shape.size() - 1];
    return ctcDecode(host.host<float>(), T, C, dict_, (float)rw / W);
}

OcrLine OcrEngine::recognize(const Image& im, const Quad& q, const Cancel* cancel) {
    double t0 = nowMs();
    OcrLine line;
    line.quad = q;
    line.box = q.bounds();
    if (!loaded()) return line;
    const float cw = q.width(), ch = q.height();
    line.rec = recOnce(im, q, cancel);
    if (ch >= 1.5f * cw) {
        // PaddleOCR turns such crops a quarter (vertical text); a short horizontal word in a narrow
        // box looks the same, so both readings are tried and the more confident one wins
        Quad rot;
        rot.p[0] = q.p[1]; rot.p[1] = q.p[2]; rot.p[2] = q.p[3]; rot.p[3] = q.p[0];
        RecText r2 = recOnce(im, rot, cancel);
        if (r2.conf > line.rec.conf && !r2.text.empty()) {
            line.rec = r2;
            line.quad = rot;
        }
    }
    stats.recLines++;
    stats.recMs = (stats.recMs < 0 ? 0 : stats.recMs) + (nowMs() - t0);
    return line;
}

}  // namespace oc
