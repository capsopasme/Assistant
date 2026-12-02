// Reading order and paragraph reconstruction: recognized lines -> rows (fragments of one visual
// line) -> blocks (paragraphs) -> one text per block in which soft-wrapped rows are joined again (no
// separator; a space between Latin words), so a phone number, address or password broken across
// lines reads as one again.
#pragma once

#include "common.h"
#include "ocr_engine.h"

namespace oc {

struct CharRef {
    int line = -1;  // -1: a separator we inserted
    int idx = -1;
};

struct Paragraph {
    std::u32string text;        // as recognized
    std::u32string norm;        // normalizeForMatch(text)
    std::vector<CharRef> map;   // one per char of text
    std::vector<int> lines;     // indices of the lines in it, reading order
    Box box;
};

struct Row {
    std::vector<int> parts;  // line indices, left to right
    Box box;
};

/** @param im the screenshot, when available: fragments of one line with something drawn between them join too */
std::vector<Row> buildRows(const std::vector<Box>& boxes, const Image* im = nullptr);
/**
 * @param im the screenshot, when available: soft wraps are then judged by whether the next row's
 *           first word could have fit after the previous row (room up to the container's edge)
 */
std::vector<Paragraph> buildParagraphs(const std::vector<OcrLine>& lines, const Image* im = nullptr);

}  // namespace oc
