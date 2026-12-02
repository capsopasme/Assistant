// Greedy CTC decoding as PaddleOCR's CTCLabelDecode does it (blank = 0, repeated classes merged,
// confidence = mean probability at the first step of each emitted character), plus what masking
// needs: where each character is, and its runner-up (to repair a checksum digit OCR misread).
#pragma once

#include "common.h"

namespace oc {

struct RecText {
    std::u32string text;
    float conf = 0;               // PaddleOCR's score
    std::vector<float> u0, u1;    // per char: start / end as a fraction of the crop width
    std::vector<float> charConf;  // per char: probability of the chosen class at its peak
    std::vector<char32_t> alt;    // per char: second-best class at its peak (0: none / blank)
    std::vector<float> altConf;
};

/**
 * @param probs  steps x classes, softmax output
 * @param dict   dictionary; class c (1..dict.size()) is dict[c-1], class dict.size()+1 is the space
 * @param usedFrac the part of the network input width covered by the crop (rest is padding)
 */
RecText ctcDecode(const float* probs, int steps, int classes, const std::u32string& dict, float usedFrac);

}  // namespace oc
