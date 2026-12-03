#include "layout.h"

#include "text.h"

#include <cstdio>

#include <algorithm>
#include <cmath>
#include <unordered_map>

namespace oc {

extern bool gMaskDebug;  // masker.cpp: traces for the host CLI

namespace {

struct Rgb { float r, g, b; };

/** the dominant colour of a box (mean of its most common quantized colour): the background its text sits on */
Rgb backgroundOf(const Image& im, const Box& b0) {
    Box b = clampBox(b0, im.w, im.h);
    struct Acc { int n = 0; long r = 0, g = 0, b = 0; };
    std::unordered_map<uint32_t, Acc> count;
    int stepX = std::max(1, b.w() / 48), stepY = std::max(1, b.h() / 12);
    for (int y = b.t; y < b.b; y += stepY)
        for (int x = b.l; x < b.r; x += stepX) {
            const uint8_t* p = im.px + (size_t)y * im.stride + (size_t)x * 4;
            Acc& a = count[(uint32_t)(p[0] >> 3) << 10 | (uint32_t)(p[1] >> 3) << 5 | (uint32_t)(p[2] >> 3)];
            a.n++; a.r += p[0]; a.g += p[1]; a.b += p[2];
        }
    const Acc* best = nullptr;
    for (auto& kv : count) if (!best || kv.second.n > best->n) best = &kv.second;
    if (!best) return Rgb{255, 255, 255};
    return Rgb{(float)best->r / best->n, (float)best->g / best->n, (float)best->b / best->n};
}

enum class Gap { Plain, Drawn, Apart };

/**
 * What lies between two fragments of one line (a left of b): plain background (a word space, or a
 * table's gutter when wide), something drawn inside the line (an emoji, an icon, a block covering
 * text), or a container boundary (the fragments sit on different backgrounds, or what is between
 * them reaches well above and below the line: a bubble's edge and an avatar, two cards' gutter).
 * The background is taken from both fragments and blended across, which follows a gradient.
 */
Gap gapBetween(const Image& im, const Box& a, const Box& b) {
    const int x0 = std::max(0, a.r), x1 = std::min(im.w, b.l);
    const int t = std::max(a.t, b.t), bt = std::min(a.b, b.b);
    const int y0 = std::max(0, t + (bt - t) / 4), y1 = std::min(im.h, bt - (bt - t) / 4);
    if (x1 - x0 < 4 || y1 <= y0) return Gap::Plain;
    const Rgb ba = backgroundOf(im, a), bb = backgroundOf(im, b);
    if (std::max({std::abs(ba.r - bb.r), std::abs(ba.g - bb.g), std::abs(ba.b - bb.b)}) > 16) return Gap::Apart;
    auto bgAt = [&](int x) {
        float f = (float)(x - x0) / std::max(1, x1 - x0);
        return Rgb{ba.r + (bb.r - ba.r) * f, ba.g + (bb.g - ba.g) * f, ba.b + (bb.b - ba.b) * f};
    };
    auto isBg = [&](int x, int y) {
        Rgb c = bgAt(x);
        const uint8_t* p = im.px + (size_t)y * im.stride + (size_t)x * 4;
        return std::max({std::abs(p[0] - c.r), std::abs(p[1] - c.g), std::abs(p[2] - c.b)}) <= 12;
    };
    long plain = 0, total = 0;
    int objX = -1, objCount = 0;
    int stepX = std::max(1, (x1 - x0) / 64), stepY = std::max(1, (y1 - y0) / 8);
    for (int x = x0; x < x1; x += stepX) {
        int off = 0;
        for (int y = y0; y < y1; y += stepY) {
            bool bgPx = isBg(x, y);
            plain += bgPx;
            off += !bgPx;
            total++;
        }
        if (off > objCount) { objCount = off; objX = x; }
    }
    if (total == 0 || plain >= 0.85 * total) return Gap::Plain;
    // how far up and down the thing in between reaches, through its most covered column
    const int h = std::max(1, bt - t), cy = (t + bt) / 2;
    int up = cy, down = cy;
    while (up > 0 && cy - up < 3 * h && !isBg(objX, up - 1)) up--;
    while (down < im.h - 1 && down - cy < 3 * h && !isBg(objX, down + 1)) down++;
    return (down - up) > 2.2f * h ? Gap::Apart : Gap::Drawn;
}

}  // namespace

std::vector<Row> buildRows(const std::vector<Box>& boxes, const Image* im) {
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
            // boxes come by their top, so a fragment slightly higher on the right can come first:
            // join on either side of the row
            int hRow = 0;
            for (int pi : row.parts) hRow = std::max(hRow, boxes[pi].h());
            const bool right = b.l >= row.box.r - 0.8f * std::max(1, std::min(hRow, b.h()));
            const bool left = !right && b.r <= row.box.l + 0.8f * std::max(1, std::min(hRow, b.h()));
            if (!right && !left) {
                // filling a gap between two parts already joined ("卡号" … "****" … "1234")
                std::vector<int> ps = row.parts;
                std::sort(ps.begin(), ps.end(), [&](int x, int y) { return boxes[x].l < boxes[y].l; });
                bool placed = false;
                for (size_t q = 0; q + 1 < ps.size() && !placed; q++) {
                    const Box &pl = boxes[ps[q]], &pr = boxes[ps[q + 1]];
                    int hm = std::max(1, std::min({pl.h(), pr.h(), b.h()}));
                    int ov = std::min(pl.b, b.b) - std::max(pl.t, b.t);
                    if (b.l >= pl.r - 0.8f * hm && b.r <= pr.l + 0.8f * hm && ov >= 0.6f * hm) placed = true;
                }
                if (!placed) continue;
                row.parts.push_back(i);
                row.box = unionBox(row.box, b);
                joined = true;
                break;
            }
            int ni = row.parts.front();
            for (int pi : row.parts)
                if (right ? boxes[pi].r > boxes[ni].r : boxes[pi].l < boxes[ni].l) ni = pi;
            const Box& last = boxes[ni];
            int hMin = std::max(1, std::min(last.h(), b.h()));
            int vOverlap = std::min(last.b, b.b) - std::max(last.t, b.t);
            // a much shorter fragment ("****", "·") still belongs when it sits inside the line's band
            if (vOverlap < 0.6f * hMin || (std::max(last.h(), b.h()) > hMin * 1.5f && vOverlap < 0.9f * hMin)) continue;
            int gap = right ? b.l - last.r : last.l - b.r;
            // detection boxes are grown ("unclipped"), so fragments of one line overlap a little; a
            // wider gap (a full-width space, "收件人：李雷　地址：…") still joins when the two sit on
            // one baseline at one size, table columns far apart do not
            bool sameLine = vOverlap >= 0.8f * hMin && std::max(last.h(), b.h()) <= hMin * 1.25f;
            if (gap < -0.8f * hMin) continue;
            if (gap > 0.6f * hMin) {
                if (!sameLine) continue;
                if (im) {
                    // never across a container's edge; further than two characters only with
                    // something drawn in between (an icon, an image, a block over part of the text)
                    Gap g = gapBetween(*im, right ? last : b, right ? b : last);
                    if (g == Gap::Apart) continue;
                    if (gap > 2.0f * hMin && (g != Gap::Drawn || gap > 16 * hMin)) continue;
                } else if (gap > 2.0f * hMin) {
                    continue;
                }
            }
            if (right) row.parts.push_back(i);
            else row.parts.insert(row.parts.begin(), i);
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

/** centre of char i in px from the line's left end */
float charCentre(const OcrLine& l, int i) { return (l.rec.u0[i] + l.rec.u1[i]) / 2 * l.quad.width(); }

/** the font size in px: the median spacing of neighbouring CJK characters, else from the box height */
float emOf(const OcrLine& l) {
    const auto& t = l.rec.text;
    std::vector<float> d;
    if (l.rec.u0.size() >= t.size())
        for (size_t i = 0; i + 1 < t.size(); i++)
            if (isCjkLike(t[i]) && isCjkLike(t[i + 1]) && !isBreakPunct(t[i]) && !isBreakPunct(t[i + 1]))
                d.push_back(charCentre(l, (int)i + 1) - charCentre(l, (int)i));
    if (d.size() >= 3) {
        // character positions come in steps of the network's stride: a median, kept to a sane range
        std::nth_element(d.begin(), d.begin() + d.size() / 2, d.end());
        return std::clamp(d[d.size() / 2], 0.55f * l.quad.height(), 0.95f * l.quad.height());
    }
    return std::max(1.f, 0.72f * l.quad.height());
}

/** estimated width of char i */
float charWidth(const OcrLine& l, int i) {
    return advanceEm(l.rec.text[i]) * emOf(l);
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
    std::vector<Row> rows = buildRows(boxes, im);
    std::vector<Block> open;
    for (int ri = 0; ri < (int)rows.size(); ri++) {
        const Box& rb = rows[ri].box;
        int best = -1, bestGap = 1 << 30;
        for (int k = 0; k < (int)open.size(); k++) {
            const Box& last = rows[open[k].rows.back()].box;
            // a row cut by the screen's bottom edge is short only because it is cut: it still
            // continues the block above (half a phone number there is half a phone number)
            const bool cutBottom = im && rb.b >= im->h - 2 && rb.h() < last.h();
            int hMin = std::max(1, cutBottom ? last.h() : std::min(last.h(), rb.h()));
            int hMax = std::max(last.h(), rb.h());
            // the detector draws a short fragment's box taller than a long line's ("7就行。" under a
            // full row), so a short row may be somewhat taller and still be the same text
            const Box& taller = last.h() >= rb.h() ? last : rb;
            float maxRatio = taller.w() < 5 * taller.h() ? 1.6f : 1.4f;
            // ... all the more under a full-width row whose top a toolbar covers (shorter above)
            if (&taller == &rb && last.w() > 8 * last.h() && taller.w() < 5 * taller.h()) maxRatio = 1.9f;
            if (!cutBottom && hMax > hMin * maxRatio) continue;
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
                    if (gMaskDebug)
                        std::fprintf(stderr, "wrap? '%s' | '%s': near=%d room=%.0f em=%.0f -> %s\n", toUtf8(lastWord(p.text)).c_str(),
                                     toUtf8(t.substr(0, 4)).c_str(), near, im ? roomRight(*im, lines[prevFirst], P) : -1.f, em,
                                     wrapped ? "wrapped" : "break");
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
