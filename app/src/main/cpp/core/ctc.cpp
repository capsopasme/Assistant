#include "ctc.h"

#include <cmath>

namespace oc {

static char32_t classChar(int c, const std::u32string& dict) {
    if (c <= 0) return 0;
    if (c - 1 < (int)dict.size()) return dict[c - 1];
    return U' ';
}

RecText ctcDecode(const float* probs, int steps, int classes, const std::u32string& dict, float usedFrac) {
    RecText r;
    if (steps <= 0 || classes <= 1) return r;
    const float stepFrac = usedFrac > 0 ? 1.f / (steps * usedFrac) : 1.f / steps;  // one step, as a fraction of the crop
    int prev = -1;
    double confSum = 0;
    int peakIdx = -1;  // char whose run is open
    float peakP = 0;
    int peakStep = -1;
    int peakClass = 0;
    auto closePeak = [&]() {
        if (peakIdx < 0) return;
        // runner-up at the strongest step of the run
        const float* row = probs + (size_t)peakStep * classes;
        const int chosen = peakClass;
        int best = 0;
        float bv = -1;
        for (int c = 1; c < classes; c++) {
            if (c == chosen) continue;
            if (row[c] > bv) { bv = row[c]; best = c; }
        }
        r.alt[peakIdx] = classChar(best, dict);
        r.altConf[peakIdx] = bv < 0 ? 0 : bv;
        peakIdx = -1;
    };
    // The rows are softmax probabilities (they sum to 1): a blank above 0.55 is then the largest of
    // all 18,710 classes without looking at the others (they share less than 0.46 even with the
    // rounding of fp16 arithmetic), and most steps are blank. Checked on the
    // first row, so a model giving raw scores instead still gets the full search everywhere.
    bool probabilities = false;
    {
        double sum = 0;
        for (int c = 0; c < classes; c++) sum += probs[c];
        probabilities = std::abs(sum - 1.0) < 1e-2;
    }
    for (int t = 0; t < steps; t++) {
        const float* row = probs + (size_t)t * classes;
        int best = 0;
        float bv = row[0];
        if (!(probabilities && bv > 0.55f))
            for (int c = 1; c < classes; c++) if (row[c] > bv) { bv = row[c]; best = c; }
        if (best != 0 && best == prev && peakIdx >= 0) {
            r.u1[peakIdx] = std::min(1.f, (t + 1) * stepFrac);
            if (bv > peakP) { peakP = bv; peakStep = t; r.charConf[peakIdx] = bv; }
        } else if (best != 0 && best != prev) {
            closePeak();
            r.text.push_back(classChar(best, dict));
            r.u0.push_back(std::min(1.f, t * stepFrac));
            r.u1.push_back(std::min(1.f, (t + 1) * stepFrac));
            r.charConf.push_back(bv);
            r.alt.push_back(0);
            r.altConf.push_back(0);
            confSum += bv;  // PaddleOCR: probability at the first step of the character
            peakIdx = (int)r.text.size() - 1;
            peakClass = best;
            peakP = bv;
            peakStep = t;
        } else if (best == 0) {
            closePeak();
        }
        prev = best;
    }
    closePeak();
    r.conf = r.text.empty() ? 0.f : (float)(confSum / r.text.size());
    return r;
}

}  // namespace oc
