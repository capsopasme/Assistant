// DBNet post-processing, following PaddleOCR's DBPostProcess (box_type "quad", score_mode
// "fast"): threshold -> connected regions -> minimum-area rectangle -> mean probability inside it
// -> unclip (offset by area * ratio / perimeter) -> minimum-area rectangle again -> scale back.
#pragma once

#include "common.h"

namespace oc {

struct DbParams {
    float thresh = 0.2f;       // PP-OCRv6_small_det.yml
    float boxThresh = 0.45f;
    float unclipRatio = 1.4f;
    int maxCandidates = 3000;
    int minSize = 3;
};

struct DetBox {
    Quad quad;  // in image pixels, TL TR BR BL
    float score = 0;
};

/**
 * @param prob probability map, mapW x mapH (the network input size)
 * @param outW, outH the original image size the boxes are scaled to
 */
std::vector<DetBox> dbBoxes(const float* prob, int mapW, int mapH, int outW, int outH, const DbParams& p);

// exposed for tests
std::vector<Pt> convexHull(std::vector<Pt> pts);
/** minimum-area enclosing rectangle of a convex polygon, corners in PaddleOCR's order (TL TR BR BL) */
Quad minAreaRect(const std::vector<Pt>& hull);
Quad orderPaddle(const Pt corners[4]);

}  // namespace oc
