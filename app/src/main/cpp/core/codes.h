// QR codes and barcodes in a screenshot, to be covered whole.
//  - zxing-cpp: several symbols per image, rotated, inverted (light on dark), downscaled; symbols
//    that are found but fail to decode are kept too (their position is still known);
//  - a linear barcode's height is measured from the pixels: from the scan line up and down for as
//    long as the rows show the same bars, so the cover is the bars, not a guess;
//  - QR codes zxing can't read at all (a logo over it, cut off, tiny) are found from their three
//    finder patterns (1:1:3:1:1 squares at right angles, equally spaced, dense modules between).
#pragma once

#include "common.h"

namespace oc {

struct CodeRegion {
    Box box;
    bool linear = false;
    bool decoded = false;
    bool fromFinder = false;  // found by the finder-pattern fallback
};

std::vector<CodeRegion> findCodes(const Image& im, const Cancel* cancel);

/** luminance plane (BT.601 weights) */
std::vector<uint8_t> luminance(const Image& im);

}  // namespace oc
