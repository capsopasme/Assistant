#include "layout.h"

#include "text.h"

#include <algorithm>
#include <cmath>

namespace oc {

std::vector<Row> buildRows(const std::vector<Box>& boxes) {
    std::vector<int> order(boxes.size());
    for (size_t i = 0; i < order.size(); i++) order[i] = (int)i;
    std::sort(order.begin(), order.end(), [&](int a, int b) {
        return boxes[a].t != boxes[b].t ? boxes[a].t < boxes[b].t : boxes[a].l < boxes[b].l;
    });
    std::vector<Row> rows;
    for (int i : order) {
        const Box& b = boxes[i];
        bool joined = false;
        for (int k = (int)rows.size() - 1; k >= 0; k--) {
            Row& row = rows[k];
            if (row.box.b < b.t) continue;
            const Box& last = boxes[row.parts.back()];
            int hMin = std::max(1, std::min(last.h(), b.h()));
            int vOverlap = std::min(last.b, b.b) - std::max(last.t, b.t);
            if (vOverlap < 0.6f * hMin || std::max(last.h(), b.h()) > hMin * 1.5f) continue;
            int gap = b.l - last.r;
            // detection boxes are grown ("unclipped"), so fragments of one line overlap a little; a
            // wider gap (a full-width space, "收件人：李雷　地址：…") still joins when the two sit on
            // one baseline at one size, table columns far apart do not
            bool sameLine = vOverlap >= 0.8f * hMin && std::max(last.h(), b.h()) <= hMin * 1.25f;
            if (gap < -0.8f * hMin || gap > (sameLine ? 2.0f : 0.6f) * hMin) continue;
            row.parts.push_back(i);
            row.box = unionBox(row.box, b);
            joined = true;
            break;
        }
        if (!joined) rows.push_back(Row{{i}, b});
    }
    std::sort(rows.begin(), rows.end(), [](const Row& a, const Row& b) {
        return a.box.t != b.box.t ? a.box.t < b.box.t : a.box.l < b.box.l;
    });
    return rows;
}

namespace {
struct Block {
    std::vector<int> rows;  // indices into the row list
    Box box;
};
}  // namespace

namespace {

float emOf(const OcrLine& l) { return std::max(1.f, 0.72f * l.quad.height()); }

/** centre of char i in px from the line's left end, and its estimated width */
float charCentre(const OcrLine& l, int i) { return (l.rec.u0[i] + l.rec.u1[i]) / 2 * l.quad.width(); }
float charWidth(const OcrLine& l, int i) {
    char32_t c = l.rec.text[i];
    return isSpace(c) ? 0.3f * emOf(l) : isCjkLike(c) ? emOf(l) : 0.56f * emOf(l);
}

/** x where the ink of a line ends */
float inkEnd(const OcrLine& l) {
    int n = (int)l.rec.text.size();
    if (n == 0 || (int)l.rec.u0.size() < n) return (float)l.box.r;
    float u = (charCentre(l, n - 1) + charWidth(l, n - 1) / 2) / std::max(1.f, l.quad.width());
    return l.quad.at(std::min(u, 1.f), 0.5f).x;
}

/** width of the first word of a line (Latin: the leading alphanumeric run; else one character) */
float firstWordWidth(const OcrLine& l) {
    const auto& t = l.rec.text;
    int n = (int)t.size();
    if (n == 0 || (int)l.rec.u0.size() < n) return emOf(l);
    int k = 0;
    if (!isAsciiAlnum(t[0])) k = 1;
    while (k < n && isAsciiAlnum(t[k])) k++;
    k = std::max(k, 1);
    return charCentre(l, k - 1) - charCentre(l, 0) + charWidth(l, 0) / 2 + charWidth(l, k - 1) / 2;
}

int maxDiff(const uint8_t* a, const uint8_t* b) {
    return std::max({std::abs(a[0] - b[0]), std::abs(a[1] - b[1]), std::abs(a[2] - b[2])});
}

/** x where the ink of a line starts */
float inkStart(const OcrLine& l) {
    int n = (int)l.rec.text.size();
    if (n == 0 || (int)l.rec.u0.size() < n) return (float)l.box.l;
    float u = (charCentre(l, 0) - charWidth(l, 0) / 2) / std::max(1.f, l.quad.width());
    return l.quad.at(std::max(u, 0.f), 0.5f).x;
}

/**
 * Distance from x along a line's band (dir +1 right, -1 left) to the first column where the
 * background changes abruptly across (nearly) the whole height of the line: a bubble's or card's
 * edge, a border; the screen edge when there is none. Glyphs change only some of the sampled rows.
 * Gives up (huge) after 10 em.
 */
float distToEdge(const Image& im, const OcrLine& l, float x, int dir) {
    const float em = emOf(l);
    const int x0 = (int)std::lround(x + dir * 0.25f * em);
    const float screen = dir > 0 ? im.w - x : x;
    if (x0 < 2 || x0 >= im.w - 3) return std::max(0.f, screen);
    const int xEnd = std::clamp((int)std::lround(x + dir * 10 * em), 0, im.w - 1);
    constexpr int kRows = 7, kNeed = 6, kWin = 3;
    int ys[kRows], last[kRows];
    for (int i = 0; i < kRows; i++) {
        ys[i] = std::clamp(l.box.t + (int)((0.2f + 0.6f * i / (kRows - 1)) * l.box.h()), 0, im.h - 1);
        last[i] = -100000;
    }
    for (int k = 2;; k++) {
        const int xx = x0 + dir * k;
        if (dir > 0 ? xx > xEnd : xx < xEnd) break;
        int cnt = 0;
        for (int i = 0; i < kRows; i++) {
            const uint8_t* row = im.px + (size_t)ys[i] * im.stride;
            const uint8_t* p = row + (size_t)xx * 4;
            if (maxDiff(p, row + (size_t)(xx - 2 * dir) * 4) > 8 || maxDiff(p, row + (size_t)x0 * 4) > 40) last[i] = k;
            if (k - last[i] <= kWin) cnt++;
        }
        if (cnt >= kNeed) return std::abs(xx - x);
    }
    return (xEnd == 0 || xEnd == im.w - 1) ? screen : 1e9f;
}

/**
 * Free room after a row for more text: up to its container's edge, less the container's padding
 * (taken to be what the row has on its left; containers pad both sides alike).
 */
float roomRight(const Image& im, const OcrLine& first, const OcrLine& last) {
    float room = distToEdge(im, last, inkEnd(last), +1);
    float pad = distToEdge(im, first, inkStart(first), -1);
    return room - std::min(pad, room);
}

/** the leading alphanumeric run of s from i on */
std::u32string tokenAt(const std::u32string& s, size_t i) {
    size_t e = i;
    while (e < s.size() && isAsciiAlnum(s[e])) e++;
    return s.substr(i, e - i);
}

/** the trailing non-space run of s */
std::u32string lastWord(const std::u32string& s) {
    size_t b = s.size();
    while (b > 0 && !isSpace(s[b - 1]) && s[b - 1] != U'\n') b--;
    return s.substr(b);
}

/**
 * Separator for a Latin soft wrap: text wraps at spaces, so a following word ("…5678" | "Version")
 * was its own word; a broken number, email or identifier (break-all) continues with nothing between.
 */
char32_t latinWrapSeparator(const std::u32string& before, const std::u32string& next) {
    char32_t a = before.back(), b = next.front();
    if (std::u32string(U",;:!?)").find(a) != std::u32string::npos || b == U'+' || b == U'(') return U' ';
    if (!isAsciiAlnum(a) || !isAsciiAlnum(b)) return 0;
    std::u32string w = tokenAt(next, 0);
    bool word = w.size() >= 2 && isAsciiAlpha(w[0]);
    for (size_t k = 1; k < w.size() && word; k++) word = w[k] >= U'a' && w[k] <= U'z';
    if (word && lastWord(before).find(U'@') == std::u32string::npos) return U' ';
    return 0;
}

}  // namespace

std::vector<Paragraph> buildParagraphs(const std::vector<OcrLine>& lines, const Image* im) {
    std::vector<Box> boxes;
    boxes.reserve(lines.size());
    for (auto& l : lines) boxes.push_back(l.box);
    std::vector<Row> rows = buildRows(boxes);
    std::vector<Block> open;
    for (int ri = 0; ri < (int)rows.size(); ri++) {
        const Box& rb = rows[ri].box;
        int best = -1, bestGap = 1 << 30;
        for (int k = 0; k < (int)open.size(); k++) {
            const Box& last = rows[open[k].rows.back()].box;
            int hMin = std::max(1, std::min(last.h(), rb.h()));
            int hMax = std::max(last.h(), rb.h());
            if (hMax > hMin * 1.4f) continue;
            int gap = rb.t - last.b;
            if (gap < -hMin * 0.3f || gap > hMin * 0.9f) continue;
            bool leftAligned = std::abs(rb.l - open[k].box.l) <= hMin * 1.2f;
            int overlap = std::min(rb.r, last.r) - std::max(rb.l, last.l);
            bool overlapping = overlap >= 0.5f * std::min(rb.w(), last.w());
            if (!leftAligned && !overlapping) continue;
            if (gap < bestGap) { bestGap = gap; best = k; }
        }
        if (best < 0) open.push_back(Block{{ri}, rb});
        else { open[best].rows.push_back(ri); open[best].box = unionBox(open[best].box, rb); }
    }
    // the visible parts of a row (lines with text), left to right
    auto partsOf = [&](const Row& row) {
        std::vector<int> v;
        for (int li : row.parts) if (!lines[li].rec.text.empty()) v.push_back(li);
        std::sort(v.begin(), v.end(), [&](int a, int b) { return lines[a].box.l < lines[b].box.l; });
        return v;
    };
    std::vector<Paragraph> out;
    for (auto& blk : open) {
        Paragraph p;
        p.box = blk.box;
        const Row* prev = nullptr;
        int prevFirst = -1, prevLast = -1;
        for (size_t bi = 0; bi < blk.rows.size(); bi++) {
            const Row& row = rows[blk.rows[bi]];
            auto parts = partsOf(row);
            if (parts.empty()) continue;
            for (size_t pi = 0; pi < parts.size(); pi++) {
                const int li = parts[pi];
                const std::u32string& t = lines[li].rec.text;
                if (!p.text.empty() && pi == 0 && prev) {
                    const OcrLine& P = lines[prevLast];
                    const float h = (float)prev->box.h(), em = emOf(P);
                    const bool latin = !isCjkLike(p.text.back()) && !isCjkLike(t.front());
                    const bool near = prev->box.r >= blk.box.r - h * 1.5f;
                    bool wrapped;
                    char32_t sep = 0;
                    if (!im) {
                        // no picture: a row that reaches the block's right edge wrapped
                        wrapped = near;
                        if (latin) sep = latinWrapSeparator(p.text, t);
                    } else {
                        // wrapped if what starts the next row could not have fit after this one
                        const float room = roomRight(*im, lines[prevFirst], P);
                        if (latin) {
                            wrapped = room < firstWordWidth(lines[li]) + 0.65f * em;
                            sep = latinWrapSeparator(p.text, t);
                        } else {
                            // CJK breaks anywhere (and a closing mark can pull the last character
                            // down with it); a column edge confirmed by another full row counts too,
                            // for containers without a visible edge
                            bool confirmed = false;
                            for (size_t bj = 0; bj + 1 < blk.rows.size() && near && !confirmed; bj++) {
                                const Row& o = rows[blk.rows[bj]];
                                if (&o != prev && std::abs(o.box.r - prev->box.r) <= 0.6f * h) confirmed = true;
                            }
                            wrapped = room < 2.2f * em || (near && confirmed);
                        }
                    }
                    if (!wrapped) sep = U'\n';
                    if (sep) { p.text.push_back(sep); p.map.push_back(CharRef{}); }
                } else if (!p.text.empty() && pi > 0) {
                    char32_t a = p.text.back(), b = t.front();
                    int gap = lines[li].box.l - lines[parts[pi - 1]].box.r;
                    bool wide = gap > 0.5f * std::min(lines[li].box.h(), lines[parts[pi - 1]].box.h());
                    if (!isSpace(a) && !isSpace(b) && (wide || (!isCjkLike(a) && !isCjkLike(b)))) {
                        p.text.push_back(U' ');
                        p.map.push_back(CharRef{});
                    }
                }
                for (int ci = 0; ci < (int)t.size(); ci++) {
                    p.text.push_back(t[ci]);
                    p.map.push_back(CharRef{li, ci});
                }
                p.lines.push_back(li);
            }
            prev = &row;
            prevFirst = parts.front();
            prevLast = parts.back();
        }
        if (p.text.empty()) continue;
        p.norm = normalizeForMatch(p.text);
        out.push_back(std::move(p));
    }
    std::sort(out.begin(), out.end(), [](const Paragraph& a, const Paragraph& b) {
        return a.box.t / 8 != b.box.t / 8 ? a.box.t < b.box.t : a.box.l < b.box.l;
    });
    return out;
}

}  // namespace oc
