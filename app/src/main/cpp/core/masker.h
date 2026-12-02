// Masked screenshot planning: codes first, then text, then a check that nothing sensitive is
// still readable. The result is a list of opaque blocks with their colours; painting is the
// caller's (the app draws them with anti-aliasing, the test tool with paintPlan()).
#pragma once

#include "codes.h"
#include "json.h"
#include "ocr_engine.h"
#include "pii.h"

namespace oc {

struct MaskConfig {
    PiiOptions pii;
    DetOptions det;
    bool verify = true;  // re-read masked lines and extend masks that left something readable
    static MaskConfig fromJson(const std::string& json);
};

struct Mask {
    Box box;
    int kind = K_PHONE;
    uint8_t fill[3] = {128, 128, 128};
    uint8_t fill2[3] = {128, 128, 128};  // right-hand colour of a horizontal gradient
    bool gradient = false;
    int radius = 0;
};

struct MaskStats {
    double codesMs = 0, ocrMs = 0, findMs = 0, verifyMs = 0, totalMs = 0;
    int lines = 0, codes = 0, verifyLines = 0, verifyAdded = 0;
};

struct MaskPlan {
    std::vector<Mask> masks;
    std::vector<OcrLine> lines;
    std::vector<CodeRegion> codes;
    MaskStats stats;
    void writeJson(Json& j, bool withText = true) const;
};

MaskPlan planMasks(OcrEngine& eng, const Image& im, const MaskConfig& cfg, const Cancel* cancel);

/** solid fill (no anti-aliasing) of the plan's blocks, rounded corners included */
void paintPlan(Canvas& c, const MaskPlan& plan);
void fillRoundRect(Canvas& c, const Box& b, int radius, const uint8_t* rgb, const uint8_t* rgb2, bool gradient);

}  // namespace oc
