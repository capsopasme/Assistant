// Host test tool: runs the very same core as the app on a raw RGBA image and prints JSON.
//
//   ocr_cli --models DIR --image FILE.rgba --size WxH [--max-side N] [--threads N] [--mask CONFIG.json]
//           [--masked-out FILE.rgba]
//
// DIR holds det.mnn, rec.mnn and keys.txt. A raw RGBA file is width*height*4 bytes.
#include <chrono>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <iostream>
#include <sstream>

#include "../core/json.h"
#ifndef OCR_ONLY
#include "../core/masker.h"
#endif
#include "../core/ocr_engine.h"
#include "../core/text.h"

using namespace oc;
namespace oc { extern bool gMaskDebug; }

static std::string readFile(const std::string& p) {
    std::ifstream f(p, std::ios::binary);
    std::stringstream ss;
    ss << f.rdbuf();
    return ss.str();
}

int main(int argc, char** argv) {
    std::string models, image, maskCfg, maskedOut;
    int w = 0, h = 0, maxSide = 0, threads = 2;
    bool ocrOnly = true;
    for (int i = 1; i < argc; i++) {
        std::string a = argv[i];
        auto next = [&]() { return i + 1 < argc ? std::string(argv[++i]) : std::string(); };
        if (a == "--models") models = next();
        else if (a == "--image") image = next();
        else if (a == "--size") { std::string s = next(); std::sscanf(s.c_str(), "%dx%d", &w, &h); }
        else if (a == "--max-side") maxSide = std::stoi(next());
        else if (a == "--threads") threads = std::stoi(next());
        else if (a == "--mask") { maskCfg = next(); ocrOnly = false; }
        else if (a == "--masked-out") maskedOut = next();
#ifndef OCR_ONLY
        else if (a == "--debug") gMaskDebug = true;
#endif
    }
    std::string px = readFile(image);
    if (w <= 0 || h <= 0 || px.size() < (size_t)w * h * 4) {
        std::cerr << "bad image / size\n";
        return 2;
    }
    std::string det = readFile(models + "/det.mnn"), rec = readFile(models + "/rec.mnn"), keys = readFile(models + "/keys.txt");
    OcrEngine eng;
    EngineConfig cfg;
    cfg.detThreads = cfg.recThreads = threads;
    std::string err;
    if (!eng.load(det.data(), det.size(), rec.data(), rec.size(), parseDict(keys), cfg, &err)) {
        std::cerr << "load failed: " << err << "\n";
        return 3;
    }
    Image im{(const uint8_t*)px.data(), w, h, w * 4};
    Json j;
    j.beginObject();
    if (ocrOnly) {
        DetOptions o;
        o.maxSide = maxSide;
        auto boxes = eng.detect(im, o, nullptr);
        std::vector<Quad> qs;
        for (auto& b : boxes) qs.push_back(b.quad);
        auto lines = eng.recognizeLines(im, qs, nullptr);
        j.key("lines").beginArray();
        for (auto& l : lines) {
            j.beginObject();
            j.key("text").str(toUtf8(l.rec.text));
            j.key("conf").num(l.rec.conf);
            j.key("box").beginArray().num(l.box.l).num(l.box.t).num(l.box.r).num(l.box.b).endArray();
            j.endObject();
        }
        j.endArray();
    } else {
#ifndef OCR_ONLY
        MaskConfig mc = MaskConfig::fromJson(readFile(maskCfg));
        mc.det.maxSide = maxSide;
        Canvas work = Canvas::copyOf(im);
        MaskPlan plan = planMasks(eng, im, mc, nullptr);
        plan.writeJson(j);
        if (!maskedOut.empty()) {
            Canvas out = Canvas::copyOf(im);
            paintPlan(out, plan);
            std::ofstream f(maskedOut, std::ios::binary);
            f.write((const char*)out.data.data(), out.data.size());
        }
#endif
    }
    j.key("stats").beginObject();
    j.key("loadMs").num(eng.stats.loadMs).key("detMs").num(eng.stats.detMs).key("recMs").num(eng.stats.recMs);
    j.key("detW").num(eng.stats.detW).key("detH").num(eng.stats.detH).key("recLines").num(eng.stats.recLines);
    j.key("resizes").num(eng.stats.resizes);
    j.endObject();
    j.endObject();
    std::cout << j.str() << "\n";
    return 0;
}
