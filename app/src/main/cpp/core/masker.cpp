#include "masker.h"

#include <chrono>
#include <cstdio>

#include "layout.h"
#include "text.h"

namespace oc {

bool gMaskDebug = false;

namespace {

double nowMs() {
    using namespace std::chrono;
    return duration<double, std::milli>(steady_clock::now().time_since_epoch()).count();
}

inline int lumOf(const uint8_t* p) { return (p[0] * 77 + p[1] * 150 + p[2] * 29) >> 8; }

const uint8_t* pixel(const Image& im, float x, float y) {
    int xi = std::clamp((int)x, 0, im.w - 1), yi = std::clamp((int)y, 0, im.h - 1);
    return im.at(xi, yi);
}

/** ink along a line's reading direction: one sample per pixel of length, 7 heights across */
struct Ink {
    int K = 0;
    std::vector<uint8_t> ink;
};

Ink inkProfile(const Image& im, const Quad& q) {
    Ink r;
    r.K = std::max(8, (int)std::lround(q.width()));
    const float vs[7] = {0.2f, 0.3f, 0.4f, 0.5f, 0.6f, 0.7f, 0.8f};
    std::vector<uint8_t> lum((size_t)r.K * 7);
    int hist[32] = {0};
    for (int k = 0; k < r.K; k++) {
        float u = (k + 0.5f) / r.K;
        for (int j = 0; j < 7; j++) {
            Pt p = q.at(u, vs[j]);
            int l = lumOf(pixel(im, p.x, p.y));
            lum[(size_t)k * 7 + j] = (uint8_t)l;
            hist[l >> 3]++;
        }
    }
    int mode = 0;
    for (int b = 1; b < 32; b++) if (hist[b] > hist[mode]) mode = b;
    int bg = mode * 8 + 4, maxDiff = 0;
    for (auto l : lum) maxDiff = std::max(maxDiff, std::abs((int)l - bg));
    int thr = std::max(24, (int)(maxDiff * 0.35f));
    r.ink.assign(r.K, 0);
    for (int k = 0; k < r.K; k++)
        for (int j = 0; j < 7; j++)
            if (std::abs((int)lum[(size_t)k * 7 + j] - bg) > thr) r.ink[k]++;
    return r;
}

struct TextMask {
    Box box;
    int kind;
    int line;      // -1: not tied to one text line (codes, barcode digits)
    float u0, u1;  // along the line
};

/** gaps in the ink profile: runs of at least [minRun] empty samples, as [start, end) */
std::vector<std::pair<int, int>> gapsOf(const Ink& ink, int minRun) {
    std::vector<std::pair<int, int>> g;
    int k = 0;
    while (k < ink.K) {
        if (ink.ink[k]) { k++; continue; }
        int e = k;
        while (e < ink.K && !ink.ink[e]) e++;
        if (e - k >= minRun) g.push_back({k, e});
        k = e;
    }
    return g;
}

/**
 * The block covering characters [a, b] of a line. Each side goes to the line's edge when the span
 * starts / ends the line; otherwise to the blank gap nearest the midpoint between the outermost
 * covered character and its neighbour (a character's own inner gap, as in 明 or 娜, sits near its
 * centre, far from that midpoint). [u0], [u1] give the span directly for characters that are not
 * the line's (verification), with [a] / [b] -1.
 */
TextMask segmentMask(const OcrLine& L, const Ink& ink, int a, int b, const RecText* rt, int kind, int li, int imgW, int imgH, bool whole) {
    const float Lpx = std::max(1.f, L.quad.width()), Hpx = std::max(1.f, L.quad.height());
    const RecText& r = rt ? *rt : L.rec;
    const int n = (int)r.text.size();
    const float padU = std::max(2.f, 0.08f * Hpx) / Lpx;
    const float padV = std::max(2.f, 0.10f * Hpx) / Hpx;
    float uL = -padU, uR = 1 + padU;
    if (!whole && n > 0) {
        auto centre = [&](int i) { return (r.u0[i] + r.u1[i]) / 2; };
        const int K = ink.K;
        // the font size from consecutive wide characters, else from the line height
        std::vector<float> wide;
        for (int i = 0; i + 1 < n; i++)
            if (isCjkLike(r.text[i]) && isCjkLike(r.text[i + 1])) wide.push_back(centre(i + 1) - centre(i));
        float em = Hpx * 0.72f / Lpx;
        if (wide.size() >= 2) { std::nth_element(wide.begin(), wide.begin() + wide.size() / 2, wide.end()); em = wide[wide.size() / 2]; }
        auto width = [&](int i) { return advanceEm(r.text[i]) * em; };
        auto gaps = gapsOf(ink, std::max(1, (int)std::lround(0.03f * Hpx)));
        auto nearestGap = [&](float target, float lo, float hi) -> float {
            float best = -1, bestD = 1e9f;
            for (auto& g : gaps) {
                float gc = (g.first + g.second) / 2.f / K;
                if (gc < lo || gc > hi) continue;
                // a wider blank is the more likely space between two characters (narrow ones are
                // often inside a CJK glyph: 机 = 木 + 几)
                float d = std::abs(gc - target) - 0.6f * (float)(g.second - g.first) / K;
                if (d < bestD) { bestD = d; best = gc; }
            }
            return best;
        };
        auto gapEdgeAfter = [&](float u) -> float {  // where the blank after u starts
            for (auto& g : gaps) if ((float)g.second / K > u && (float)g.first / K >= u - 0.1f * em) return (float)g.first / K;
            return -1;
        };
        auto gapEdgeBefore = [&](float u) -> float {  // where the blank before u ends
            for (auto it = gaps.rbegin(); it != gaps.rend(); ++it)
                if ((float)it->first / K < u && (float)it->second / K <= u + 0.1f * em) return (float)it->second / K;
            return -1;
        };
        const float pad = std::min(padU, 0.12f * em);
        if (a > 0) {
            // between the end of the previous glyph and the start of this one, by their widths
            float target = ((centre(a - 1) + width(a - 1) / 2) + (centre(a) - width(a) / 2)) / 2;
            float span = 0.35f * std::min(width(a - 1), width(a)) + 0.5f / Lpx * 4;
            float g = nearestGap(target, target - span, target + span);
            float bound = g >= 0 ? g : target - 0.1f * em;
            uL = std::min(bound, r.u0[a] - 1.f / Lpx) - pad;
        } else {
            // first in its box: from where the blank before the first glyph ends
            float e = gapEdgeBefore(centre(0) - 0.3f * width(0));
            uL = (e >= 0 ? std::max(e - 0.25f * em, 0.f) : 0.f) - pad;
            uL = std::min(uL, r.u0[0] - 1.f / Lpx - pad);
        }
        if (b < n - 1) {
            float target = ((centre(b) + width(b) / 2) + (centre(b + 1) - width(b + 1) / 2)) / 2;
            float span = 0.35f * std::min(width(b), width(b + 1)) + 0.5f / Lpx * 4;
            float g = nearestGap(target, target - span, target + span);
            float bound = g >= 0 ? g : target + 0.1f * em;
            uR = std::max(bound, r.u1[b] + 1.f / Lpx) + pad;
        } else {
            // last in its box: up to where the blank after the last glyph starts (the box itself may
            // reach into the next one), plus a margin
            float e = gapEdgeAfter(centre(n - 1) + 0.3f * width(n - 1));
            uR = (e >= 0 ? std::min(e + 0.25f * em, 1.f) : 1.f) + pad;
            uR = std::max(uR, r.u1[n - 1] + 1.f / Lpx + pad);
        }
    }
    if (gMaskDebug && !whole && n > 0) {
        std::string txt = toUtf8(r.text);
        std::fprintf(stderr, "seg line=%d [%d,%d] '%s' kind=%d u0=%.3f u1=%.3f -> uL=%.3f uR=%.3f  L=%.0f\n", li, a, b, txt.c_str(), kind,
                     a >= 0 ? r.u0[a] : -1.f, b >= 0 ? r.u1[b] : -1.f, uL, uR, Lpx);
        std::string cs;
        for (int i = 0; i < n; i++) { char buf[48]; std::snprintf(buf, sizeof buf, "%s@%.0f ", toUtf8(r.text[i]).c_str(), (r.u0[i] + r.u1[i]) / 2 * Lpx); cs += buf; }
        std::fprintf(stderr, "   centres(px): %s\n   gaps(px):", cs.c_str());
        for (auto& g : gapsOf(ink, std::max(1, (int)std::lround(0.03f * Hpx)))) std::fprintf(stderr, " [%d,%d)", g.first, g.second);
        std::fprintf(stderr, "\n");
    }
    Quad s;
    s.p[0] = L.quad.at(uL, -padV);
    s.p[1] = L.quad.at(uR, -padV);
    s.p[2] = L.quad.at(uR, 1 + padV);
    s.p[3] = L.quad.at(uL, 1 + padV);
    return TextMask{clampBox(s.bounds(), imgW, imgH), kind, li, uL, uR};
}

/** projection of a box onto a line's reading axis, as [u0, u1] */
std::pair<float, float> projectU(const Quad& q, const Box& b) {
    float dx = q.p[1].x - q.p[0].x, dy = q.p[1].y - q.p[0].y;
    float len2 = std::max(1e-3f, dx * dx + dy * dy);
    float lo = 1e9f, hi = -1e9f;
    const float xs[2] = {(float)b.l, (float)b.r}, ys[2] = {(float)b.t, (float)b.b};
    for (float x : xs)
        for (float y : ys) {
            float u = ((x - q.p[0].x) * dx + (y - q.p[0].y) * dy) / len2;
            lo = std::min(lo, u);
            hi = std::max(hi, u);
        }
    return {lo, hi};
}

bool overlapsLine(const Box& m, const OcrLine& L) {
    Box in = intersect(m, L.box);
    return !in.empty() && in.h() >= 0.4f * std::min(m.h(), L.box.h());
}

// --- colours -------------------------------------------------------------------------------------

struct Color {
    int r = 128, g = 128, b = 128;
    bool ok = false;
};

/** the dominant colour in [region] minus [skip] boxes, sampled with [step] */
Color dominant(const Image& im, const std::vector<Box>& regions, const std::vector<Box>& skip, int step, float minShare) {
    static thread_local std::vector<int> hist(32768), sr(32768), sg(32768), sb(32768);
    std::vector<int> touched;
    int total = 0;
    for (const Box& rgn : regions) {
        Box r = clampBox(rgn, im.w, im.h);
        for (int y = r.t; y < r.b; y += step)
            for (int x = r.l; x < r.r; x += step) {
                bool skipIt = false;
                for (const Box& s : skip) if (x >= s.l && x < s.r && y >= s.t && y < s.b) { skipIt = true; break; }
                if (skipIt) continue;
                const uint8_t* p = im.at(x, y);
                int key = ((p[0] >> 3) << 10) | ((p[1] >> 3) << 5) | (p[2] >> 3);
                if (hist[key] == 0) touched.push_back(key);
                hist[key]++;
                sr[key] += p[0]; sg[key] += p[1]; sb[key] += p[2];
                total++;
            }
    }
    Color c;
    int best = -1;
    for (int k : touched) if (best < 0 || hist[k] > hist[best]) best = k;
    if (best >= 0 && total >= 8 && hist[best] >= minShare * total) {
        c.r = sr[best] / hist[best];
        c.g = sg[best] / hist[best];
        c.b = sb[best] / hist[best];
        c.ok = true;
    }
    for (int k : touched) { hist[k] = sr[k] = sg[k] = sb[k] = 0; }
    return c;
}

Color surroundings(const Image& im, const Box& m, const std::vector<Box>& skip, int side /*0 all, 1 left, 2 right*/) {
    int bw = std::max(2, (int)(m.h() * 0.12f));
    std::vector<Box> ring;
    if (side == 0 || side == 1) ring.push_back(Box{m.l - bw, m.t, m.l, m.b});
    if (side == 0 || side == 2) ring.push_back(Box{m.r, m.t, m.r + bw, m.b});
    if (side == 0) { ring.push_back(Box{m.l - bw, m.t - bw, m.r + bw, m.t}); ring.push_back(Box{m.l - bw, m.b, m.r + bw, m.b + bw}); }
    long per = 0;
    for (auto& r : ring) per += area(r);
    int step = std::max(1, (int)std::sqrt(per / 1500.0));
    return dominant(im, ring, skip, step, 0.3f);
}

void shadeFor(const Color& bg, uint8_t* out) {
    double lum = (0.299 * bg.r + 0.587 * bg.g + 0.114 * bg.b) / 255.0;
    int c[3] = {bg.r, bg.g, bg.b};
    for (int i = 0; i < 3; i++) {
        double v = lum > 0.5 ? c[i] * 0.86 : c[i] + (255 - c[i]) * 0.16;
        out[i] = (uint8_t)std::clamp((int)std::lround(v), 0, 255);
    }
}

void colourMask(const Image& im, Mask& m, const std::vector<Box>& skip) {
    Color bg = surroundings(im, m.box, skip, 0);
    if (!bg.ok) {
        // busy surroundings (a bubble's edge, an image): the background under the text itself
        int step = std::max(1, (int)std::sqrt(area(m.box) / 1500.0));
        bg = dominant(im, {m.box}, skip, step, 0.0f);
    }
    shadeFor(bg, m.fill);
    std::copy(m.fill, m.fill + 3, m.fill2);
    m.gradient = false;
    if (m.box.w() > 3 * m.box.h()) {
        Color l = surroundings(im, m.box, skip, 1), r = surroundings(im, m.box, skip, 2);
        auto lumC = [](const Color& c) { return 0.299 * c.r + 0.587 * c.g + 0.114 * c.b; };
        double lb = lumC(bg);
        bool bgLike = l.ok && r.ok && std::abs(lumC(l) - lb) < 40 && std::abs(lumC(r) - lb) < 40;
        if (bgLike && std::abs(l.r - r.r) + std::abs(l.g - r.g) + std::abs(l.b - r.b) > 24) {
            shadeFor(l, m.fill);
            shadeFor(r, m.fill2);
            m.gradient = true;
        }
    }
}

std::vector<CharInfo> charInfo(const Paragraph& p, const std::vector<OcrLine>& lines) {
    std::vector<CharInfo> info(p.text.size());
    for (size_t k = 0; k < p.text.size(); k++) {
        const CharRef& r = p.map[k];
        if (r.line < 0) continue;
        const RecText& rt = lines[r.line].rec;
        if (r.idx < (int)rt.charConf.size()) info[k] = CharInfo{rt.charConf[r.idx], rt.alt[r.idx]};
    }
    return info;
}

int countDigits(const std::u32string& s) {
    int n = 0;
    for (char32_t c : s) if (isDigit(c) || (c >= 0xFF10 && c <= 0xFF19)) n++;
    return n;
}

}  // namespace

MaskConfig MaskConfig::fromJson(const std::string& json) {
    MaskConfig c;
    JVal v = JVal::parse(json);
    if (auto kw = v.get("keywords"); kw && kw->type == JVal::Arr)
        for (auto& k : kw->a) if (k.type == JVal::Str && !k.s.empty()) c.pii.keywords.push_back(fromUtf8(k.s));
    c.pii.orderNumbers = v.boolOr("orderNumbers", true);
    c.pii.colloquialNames = v.boolOr("colloquialNames", true);
    c.det.maxSide = (int)v.numOr("maxSide", 0);
    c.verify = v.boolOr("verify", true);
    return c;
}

MaskPlan planMasks(OcrEngine& eng, const Image& im, const MaskConfig& cfg, const Cancel* cancel) {
    MaskPlan plan;
    const double t0 = nowMs();
    // 1. codes, then cover them in a working copy so text detection never fuses them with text
    // (no copy when there are none: most screens)
    plan.codes = findCodes(im, cancel);
    plan.stats.codesMs = nowMs() - t0;
    Canvas work;
    Image wv = im;
    std::vector<Box> codeBoxes;
    for (auto& c : plan.codes) codeBoxes.push_back(c.box);
    if (!plan.codes.empty()) {
        work = Canvas::copyOf(im);
        for (auto& c : plan.codes) {
            Color bg = surroundings(im, c.box, codeBoxes, 0);
            uint8_t rgb[3] = {(uint8_t)bg.r, (uint8_t)bg.g, (uint8_t)bg.b};
            if (!bg.ok) rgb[0] = rgb[1] = rgb[2] = 255;
            fillRoundRect(work, c.box, 0, rgb, rgb, false);
        }
        wv = work.view();
    }

    // 2. text: detect, then read the lines grouped by input width (fewer session re-plans)
    const double t1 = nowMs();
    auto boxes = eng.detect(wv, cfg.det, cancel);
    std::vector<Quad> quads;
    quads.reserve(boxes.size());
    for (auto& b : boxes) quads.push_back(b.quad);
    std::vector<OcrLine> all = eng.recognizeLines(wv, quads, cancel);
    for (size_t i = 0; i < all.size(); i++) all[i].detScore = boxes[i].score;
    for (auto& l : all) {
        if (l.rec.text.empty()) continue;
        // lenient: a missed phone number is worse than a stray block; noise without digits goes
        if (l.rec.conf < 0.3f && countDigits(l.rec.text) < 3) continue;
        plan.lines.push_back(std::move(l));
    }
    plan.stats.ocrMs = nowMs() - t1;
    plan.stats.lines = (int)plan.lines.size();
    const auto& lines = plan.lines;

    // 3. what to mask: per paragraph (soft wraps joined) and per line, united
    const double t2 = nowMs();
    std::vector<std::vector<std::pair<float, float>>> lineSpans(lines.size());  // u ranges per line
    std::vector<std::vector<int>> lineKinds(lines.size());
    std::vector<std::vector<std::pair<int, int>>> lineChars(lines.size());      // char ranges per line
    auto addChars = [&](int li, int a, int b, int kind) {
        lineChars[li].push_back({a, b});
        lineKinds[li].push_back(kind);
    };
    auto paragraphs = buildParagraphs(lines, &wv);
    auto spansToLines = [&](const Paragraph& p, const Span& sp) {
        int curLine = -1, a = -1, b = -1;
        for (int k = sp.s; k < sp.e; k++) {
            const CharRef& r = p.map[k];
            if (r.line < 0) continue;
            if (r.line != curLine || r.idx != b + 1) {
                if (curLine >= 0) addChars(curLine, a, b, sp.kind);
                curLine = r.line;
                a = r.idx;
            }
            b = r.idx;
        }
        if (curLine >= 0) addChars(curLine, a, b, sp.kind);
    };
    for (size_t pi = 0; pi < paragraphs.size(); pi++) {
        const Paragraph& p = paragraphs[pi];
        auto info = charInfo(p, lines);
        auto found = findPii(p.norm, info, cfg.pii);
        if (gMaskDebug) {
            std::fprintf(stderr, "para %zu: '%s'\n", pi, toUtf8(p.text).c_str());
            for (auto& sp : found) std::fprintf(stderr, "   span [%d,%d) %s '%s'\n", sp.s, sp.e, kindName(sp.kind), toUtf8(p.text.substr(sp.s, sp.e - sp.s)).c_str());
        }
        for (const Span& sp : found) spansToLines(p, sp);
        // a doubtful character read as its runner-up (a label half under a bar: "账亏" for "账号"):
        // what that reading finds too
        {
            std::u32string alt = p.norm;
            bool any = false;
            for (size_t k = 0; k < alt.size() && k < info.size(); k++)
                if (info[k].conf < 0.6f && info[k].alt && isHan(alt[k]) && isHan(info[k].alt)) { alt[k] = info[k].alt; any = true; }
            if (any) {
                for (const Span& sp : findPii(alt, info, cfg.pii)) {
                    bool dup = false;
                    for (auto& f0 : found) if (f0.s <= sp.s && f0.e >= sp.e) dup = true;
                    if (dup) continue;
                    if (gMaskDebug) std::fprintf(stderr, "   span (runner-up reading '%s') [%d,%d) %s\n", toUtf8(alt).c_str(), sp.s, sp.e, kindName(sp.kind));
                    spansToLines(p, sp);
                }
            }
        }
        // nothing right above its first line: maybe the rest of something cut off above (a wrapped
        // ID number whose first part is under a bar); its leading digits / address tail are masked
        {
            const Box& f = lines[p.lines.front()].box;
            int h = std::max(1, f.h());
            bool above = false;
            for (size_t j = 0; j < lines.size() && !above; j++) {
                const Box& o = lines[j].box;
                if ((int)j == p.lines.front()) continue;
                int hov = std::min(o.r, f.r) - std::max(o.l, f.l);
                int gap = f.t - o.b;
                if (hov > 0 && gap >= -h / 3 && gap <= 1.2f * h && o.t < f.t) above = true;
            }
            if (!above) {
                Span frag = leadingFragment(p.norm);
                if (frag.e > frag.s) spansToLines(p, frag);
            }
            // a few digits alone at the top of the content, in its text column, right under the bars:
            // the tail of a number whose line scrolled under them ("…112233" showing "233")
            size_t a = 0, b = std::min(p.norm.size(), p.norm.find(U'\n'));  // its first row
            while (a < b && isSpace(p.norm[a])) a++;
            while (b > a && (isSpace(p.norm[b - 1]) || isBreakPunct(p.norm[b - 1]))) b--;
            bool digitsOnly = b - a >= 2 && b - a <= 7;
            for (size_t k = a; k < b && digitsOnly; k++) digitsOnly = isDigit(p.norm[k]);
            if (digitsOnly && f.t < im.h / 5) {
                bool column = false;
                for (int li : p.lines)
                    if (li != p.lines.front() && lines[li].box.t > f.b - h / 3 && std::abs(lines[li].box.l - f.l) <= h / 2) column = true;
                for (auto& q : paragraphs)
                    if (&q != &p && q.box.t > f.b && q.box.t < f.b + 4 * h && std::abs(q.box.l - f.l) <= h / 2) column = true;
                if (gMaskDebug) std::fprintf(stderr, "lone digits at top '%s' column=%d\n", toUtf8(p.norm.substr(a, b - a)).c_str(), column);
                if (column) spansToLines(p, Span{(int)a, (int)b, K_PHONE, 1});
            }
        }
        // a label alone at the end ("收货地址：") takes its value from the paragraph to its right or below
        int want = trailingLabel(p.norm);
        if (want >= 0) {
            int best = -1;
            long bestD = 1L << 40;
            const Box& a = p.box;
            int h = std::max(1, a.h());
            for (size_t qi = 0; qi < paragraphs.size(); qi++) {
                if (qi == pi) continue;
                const Box& b = paragraphs[qi].box;
                int vOverlap = std::min(a.b, b.b) - std::max(a.t, b.t);
                long d;
                bool sameSize = b.h() <= h * 1.6f && h <= b.h() * 1.6f;
                if (vOverlap >= 0.5 * std::min(h, b.h()) && b.l >= a.r - 4 && sameSize) {
                    // a table row ("姓名 ……… 韩梅梅"): any distance, if nothing sits in between
                    bool between = false;
                    for (size_t ri = 0; ri < paragraphs.size() && !between; ri++) {
                        if (ri == pi || ri == qi) continue;
                        const Box& r = paragraphs[ri].box;
                        int ov = std::min(a.b, r.b) - std::max(a.t, r.t);
                        if (ov >= 0.5 * std::min(h, r.h()) && r.l >= a.r - 4 && r.r <= b.l + 4) between = true;
                    }
                    if (between) continue;
                    d = b.l - a.r;
                }
                else if (b.t >= a.t + h / 3 && b.t - a.b <= h * 2 && (std::abs(b.l - a.l) <= h * 2 || std::min(a.r, b.r) > std::max(a.l, b.l)))
                    d = 100000L + (b.t - a.b);
                else continue;
                if (d < bestD) { bestD = d; best = (int)qi; }
            }
            if (best >= 0) {
                Span v = leadingValue(paragraphs[best].norm, want);
                if (v.e > v.s) spansToLines(paragraphs[best], v);
            }
        }
    }
    for (size_t li = 0; li < lines.size(); li++) {
        std::u32string norm = normalizeForMatch(lines[li].rec.text);
        std::vector<CharInfo> info(norm.size());
        for (size_t k = 0; k < norm.size() && k < lines[li].rec.charConf.size(); k++) info[k] = CharInfo{lines[li].rec.charConf[k], lines[li].rec.alt[k]};
        // a safety net for numbers a bad paragraph join may have split: only self-validating kinds
        // (a line's fragment of a longer value must not be judged on its own)
        for (const Span& sp : findPii(norm, info, cfg.pii)) {
            bool selfValid = sp.kind == K_PHONE || sp.kind == K_LANDLINE || sp.kind == K_ID || sp.kind == K_BANK ||
                             sp.kind == K_EMAIL || sp.kind == K_PLATE || sp.kind == K_IP;
            if ((selfValid && sp.strength >= 2) || sp.kind == K_KEYWORD) addChars((int)li, sp.s, sp.e - 1, sp.kind);
        }
    }

    // 4. geometry
    std::vector<Ink> inks(lines.size());
    std::vector<bool> inkDone(lines.size(), false);
    auto inkOf = [&](int li) -> const Ink& {
        if (!inkDone[li]) { inks[li] = inkProfile(wv, lines[li].quad); inkDone[li] = true; }
        return inks[li];
    };
    std::vector<TextMask> masks;
    for (size_t li = 0; li < lines.size(); li++) {
        const OcrLine& L = lines[li];
        const int n = (int)L.rec.text.size();
        for (size_t k = 0; k < lineChars[li].size(); k++) {
            int a = std::clamp(lineChars[li][k].first, 0, n - 1), b = std::clamp(lineChars[li][k].second, a, n - 1);
            bool whole = n <= 2 || (b - a + 1) >= 0.9f * n;
            masks.push_back(segmentMask(L, inkOf((int)li), a, b, nullptr, lineKinds[li][k], (int)li, im.w, im.h, whole));
        }
    }
    // a barcode's printed digits (right under or over it) go with it
    for (auto& c : plan.codes) {
        if (!c.linear) continue;
        for (size_t li = 0; li < lines.size(); li++) {
            const Box& b = lines[li].box;
            int hov = std::min(b.r, c.box.r) - std::max(b.l, c.box.l);
            if (hov < 0.6f * b.w()) continue;
            int gapBelow = b.t - c.box.b, gapAbove = c.box.t - b.b;
            bool near = (gapBelow >= -b.h() / 2 && gapBelow <= 1.6f * b.h()) || (gapAbove >= -b.h() / 2 && gapAbove <= 1.6f * b.h());
            if (near && countDigits(lines[li].rec.text) >= 6)
                masks.push_back(segmentMask(lines[li], inkOf((int)li), 0, 0, nullptr, K_QR, (int)li, im.w, im.h, true));
        }
    }
    plan.stats.findMs = nowMs() - t2;

    auto mergeLineMasks = [&]() {
        std::sort(masks.begin(), masks.end(), [](const TextMask& a, const TextMask& b) {
            return a.line != b.line ? a.line < b.line : a.box.l < b.box.l;
        });
        std::vector<TextMask> out;
        for (auto& m : masks) {
            bool merged = false;
            for (auto& o : out) {
                Box in = intersect(o.box, m.box);
                bool sameLine = o.line == m.line && o.line >= 0;
                int gapTol = sameLine ? std::max(2, (int)(0.3f * lines[m.line].quad.height())) : 0;
                bool touch = sameLine && m.box.l <= o.box.r + gapTol && o.box.l <= m.box.r + gapTol;
                bool dup = !in.empty() && area(in) >= 0.5 * std::min(area(o.box), area(m.box));
                if (touch || dup) {
                    o.box = unionBox(o.box, m.box);
                    o.u0 = std::min(o.u0, m.u0);
                    o.u1 = std::max(o.u1, m.u1);
                    if (m.kind != K_QR && o.kind == K_QR) o.kind = m.kind;
                    merged = true;
                    break;
                }
            }
            if (!merged) out.push_back(m);
        }
        masks.swap(out);
    };
    mergeLineMasks();

    // 5. read the masked lines again: anything sensitive still readable gets covered too
    const double t3 = nowMs();
    auto finalMasks = [&]() {
        std::vector<Mask> out;
        for (auto& m : masks) {
            bool insideCode = false;
            for (auto& c : codeBoxes) {
                Box in = intersect(c, m.box);
                if (area(in) >= 0.9 * area(m.box)) insideCode = true;
            }
            if (insideCode) continue;
            Mask mk;
            mk.box = m.box;
            mk.kind = m.kind;
            out.push_back(mk);
        }
        for (auto& c : plan.codes) { Mask mk; mk.box = c.box; mk.kind = K_QR; out.push_back(mk); }
        std::vector<Box> all;
        for (auto& m : out) all.push_back(m.box);
        for (size_t i = 0; i < out.size(); i++) {
            std::vector<Box> skip;
            for (size_t j = 0; j < all.size(); j++) if (j != i) skip.push_back(all[j]);
            colourMask(im, out[i], skip);
            const int h = out[i].box.h();
            out[i].radius = out[i].kind == K_QR ? std::min(12, h / 12) : std::clamp((int)(h * 0.15f), 0, 8);
        }
        return out;
    };
    if (cfg.verify && !masks.empty()) {
        std::vector<bool> recheck(lines.size(), true);
        for (int round = 0; round < 2; round++) {
            Canvas v = Canvas::copyOf(wv);
            auto fm = finalMasks();
            for (auto& m : fm) fillRoundRect(v, m.box, m.radius, m.fill, m.fill2, m.gradient);
            const Image vv = v.view();
            int added = 0;
            std::vector<TextMask> extra;
            // the lines to re-read, read together (batched)
            std::vector<int> need;
            std::vector<Quad> needQ;
            for (size_t li = 0; li < lines.size(); li++) {
                if (!recheck[li]) continue;
                bool any = false;
                for (auto& m : masks) if (overlapsLine(m.box, lines[li])) { any = true; break; }
                if (any) { need.push_back((int)li); needQ.push_back(lines[li].quad); }
            }
            if (cancelled(cancel)) throw Cancelled();
            std::vector<RecText> reread = eng.recognizeQuads(vv, needQ, cancel);
            std::vector<int> rereadOf(lines.size(), -1);
            for (size_t k = 0; k < need.size(); k++) rereadOf[need[k]] = (int)k;
            for (size_t li = 0; li < lines.size(); li++) {
                const OcrLine& L = lines[li];
                std::vector<std::pair<float, float>> masked;
                std::vector<int> maskedKinds;
                for (auto& m : masks)
                    if (overlapsLine(m.box, L)) { masked.push_back(projectU(L.quad, m.box)); maskedKinds.push_back(m.kind); }
                if (masked.empty() || !recheck[li]) continue;
                if (cancelled(cancel)) throw Cancelled();
                plan.stats.verifyLines++;
                if (rereadOf[li] < 0) continue;  // (cannot happen: same test as above)
                const RecText& r2 = reread[rereadOf[li]];
                auto inMask = [&](float u) {
                    for (auto& iv : masked) if (u >= iv.first && u <= iv.second) return true;
                    return false;
                };
                // visible characters only, a space where a block interrupts them
                std::u32string vis;
                std::vector<int> visIdx;
                bool gap = false;
                for (size_t k = 0; k < r2.text.size(); k++) {
                    float c = (r2.u0[k] + r2.u1[k]) / 2;
                    if (inMask(c)) { gap = true; continue; }
                    if (gap && !vis.empty()) { vis.push_back(U' '); visIdx.push_back(-1); }
                    gap = false;
                    vis.push_back(r2.text[k]);
                    visIdx.push_back((int)k);
                }
                const Ink& ink = inkOf((int)li);
                auto addVisible = [&](int k0, int k1, int kind, const char* why) {
                    if (gMaskDebug)
                        std::fprintf(stderr, "verify line=%zu '%s' seen='%s' add [%d,%d] (%s)\n", li, toUtf8(L.rec.text).c_str(),
                                     toUtf8(r2.text).c_str(), k0, k1, why);
                    TextMask tm = segmentMask(L, ink, k0, k1, &r2, kind, (int)li, im.w, im.h, false);
                    extra.push_back(tm);
                    added++;
                };
                for (const Span& sp : findPii(normalizeForMatch(vis), {}, cfg.pii)) {
                    int k0 = -1, k1 = -1;
                    for (int k = sp.s; k < sp.e; k++) if (visIdx[k] >= 0) { if (k0 < 0) k0 = visIdx[k]; k1 = visIdx[k]; }
                    if (k0 >= 0) addVisible(k0, k1, sp.kind, "pii in visible text");
                }
                // a digit / letter right next to a number's block (nothing between) is part of it
                for (size_t mi = 0; mi < masked.size(); mi++) {
                    int kind = maskedKinds[mi];
                    bool digitKind = kind == K_PHONE || kind == K_LANDLINE || kind == K_ID || kind == K_BANK || kind == K_CODE ||
                                     kind == K_ACCOUNT || kind == K_SECRET || kind == K_IP || kind == K_PLATE || kind == K_EMAIL;
                    if (!digitKind) continue;
                    int leftK = -1, rightK = -1;
                    for (size_t k = 0; k < r2.text.size(); k++) {
                        float c = (r2.u0[k] + r2.u1[k]) / 2;
                        if (inMask(c)) continue;
                        if (c < masked[mi].first) leftK = (int)k;
                        else if (c > masked[mi].second && rightK < 0) rightK = (int)k;
                    }
                    for (int k : {leftK, rightK}) {
                        if (k < 0) continue;
                        char32_t ch = r2.text[k];
                        if (ch >= 0xFF01 && ch <= 0xFF5E) ch -= 0xFEE0;
                        bool part = isAsciiAlnum(ch) || (kind == K_SECRET && ch > U' ' && ch <= U'~' && ch != U':' && ch != U',');
                        if (!part) continue;
                        float c = (r2.u0[k] + r2.u1[k]) / 2;
                        float dist = c < masked[mi].first ? masked[mi].first - c : c - masked[mi].second;
                        float charU = (r2.u1[k] - r2.u0[k]) + 1.5f / std::max<size_t>(1, r2.text.size());
                        if (dist > 1.5f * charU) continue;
                        // the same character in the first reading, set apart from the block by a
                        // separator there ("Email:" | li.lei@…): a word of its own, left visible on purpose
                        const bool leftSide = c < masked[mi].first;
                        int o = -1;
                        float od = 1e9f;
                        for (size_t q = 0; q < L.rec.text.size(); q++) {
                            float oc = (L.rec.u0[q] + L.rec.u1[q]) / 2;
                            // only characters the first reading put outside this block
                            if (oc >= masked[mi].first && oc <= masked[mi].second) continue;
                            if (normalizeForMatch(std::u32string(1, L.rec.text[q]))[0] != normalizeForMatch(std::u32string(1, r2.text[k]))[0]) continue;
                            if (std::abs(oc - c) < od) { od = std::abs(oc - c); o = (int)q; }
                        }
                        bool separated = false;
                        if (o >= 0 && od < 2 * charU) {
                            for (int q = o + (leftSide ? 1 : -1); q >= 0 && q < (int)L.rec.text.size(); q += leftSide ? 1 : -1) {
                                char32_t oq = L.rec.text[q];
                                if (oq >= 0xFF01 && oq <= 0xFF5E) oq -= 0xFEE0;
                                // (a thin ':' can read as sitting just inside the block's edge)
                                if (isSpace(oq) || oq == U':' || oq == U',' || oq == U';' || isCjkLike(oq)) { separated = true; break; }
                                float oc = (L.rec.u0[q] + L.rec.u1[q]) / 2;
                                if (oc >= masked[mi].first && oc <= masked[mi].second) break;
                            }
                        }
                        if (!separated) addVisible(k, k, kind, "alnum beside");
                    }
                }
                // whatever kind: the first character seen beside a block must be the one that stood
                // there; anything else is a remnant of a covered character (a stroke of 娜 reads "阝")
                const std::u32string origNorm = normalizeForMatch(L.rec.text);
                const std::u32string seenNorm = normalizeForMatch(r2.text);
                for (size_t mi = 0; mi < masked.size(); mi++) {
                    int origL = -1, origR = -1, seenL = -1, seenR = -1;
                    for (size_t k = 0; k < L.rec.text.size(); k++) {
                        float c = (L.rec.u0[k] + L.rec.u1[k]) / 2;
                        if (isSpace(L.rec.text[k])) continue;
                        if (c < masked[mi].first) origL = (int)k;
                        else if (c > masked[mi].second && origR < 0) origR = (int)k;
                    }
                    for (size_t k = 0; k < r2.text.size(); k++) {
                        float c = (r2.u0[k] + r2.u1[k]) / 2;
                        if (inMask(c) || isSpace(r2.text[k])) continue;
                        if (c < masked[mi].first) seenL = (int)k;
                        else if (c > masked[mi].second && seenR < 0) seenR = (int)k;
                    }
                    const float em = 1.2f / std::max<size_t>(1, L.rec.text.size()) + 0.02f;
                    auto check = [&](int seen, int orig, bool rightSide) {
                        if (seen < 0) return;
                        float c = (r2.u0[seen] + r2.u1[seen]) / 2;
                        float dist = rightSide ? c - masked[mi].second : masked[mi].first - c;
                        if (dist > 1.5f * em) return;
                        if (orig >= 0) {
                            float oc = (L.rec.u0[orig] + L.rec.u1[orig]) / 2;
                            if (seenNorm[seen] == origNorm[orig] && std::abs(oc - c) < em) return;  // the real neighbour
                            // the neighbour was a mark the second reading dropped ("（" against the
                            // block's edge) and the next character is the real one
                            int next = orig + (rightSide ? 1 : -1);
                            char32_t mark = origNorm[orig];
                            bool isMark = isBreakPunct(mark) || std::u32string(U":;,.()[]（）【】《》「」『』〈〉<>\"'“”‘’").find(mark) != std::u32string::npos;
                            // a mark is thin and its position reads loosely
                            if (isMark && seenNorm[seen] == mark && std::abs(oc - c) < 2 * em) return;
                            // the first reading placed a mark just inside the block's edge, the second just outside
                            int inner = orig + (rightSide ? -1 : 1);
                            if (inner >= 0 && inner < (int)L.rec.text.size() && seenNorm[seen] == origNorm[inner]) {
                                char32_t im2 = origNorm[inner];
                                bool innerMark = isBreakPunct(im2) || std::u32string(U":;,.()[]（）【】《》「」『』〈〉<>\"'“”‘’").find(im2) != std::u32string::npos;
                                float ic = (L.rec.u0[inner] + L.rec.u1[inner]) / 2;
                                if (innerMark && std::abs(ic - c) < 2 * em) return;
                            }
                            if (isMark && next >= 0 && next < (int)L.rec.text.size() && seenNorm[seen] == origNorm[next]) {
                                float nc = (L.rec.u0[next] + L.rec.u1[next]) / 2;
                                if (std::abs(nc - c) < em) return;
                            }
                        }
                        if (gMaskDebug)
                            std::fprintf(stderr, "remnant? seen=%d '%s' c=%.3f orig=%d '%s' oc=%.3f em=%.3f mask=[%.3f,%.3f]\n", seen,
                                         toUtf8(seenNorm.substr(seen, 1)).c_str(), c, orig, orig >= 0 ? toUtf8(origNorm.substr(orig, 1)).c_str() : "",
                                         orig >= 0 ? (L.rec.u0[orig] + L.rec.u1[orig]) / 2 : -1.f, em, masked[mi].first, masked[mi].second);
                        addVisible(seen, seen, maskedKinds[mi], "remnant");
                    };
                    check(seenL, origL, false);
                    check(seenR, origR, true);
                }
            }
            plan.stats.verifyAdded += added;
            if (!added) break;
            std::fill(recheck.begin(), recheck.end(), false);
            for (auto& e : extra) if (e.line >= 0) recheck[e.line] = true;
            masks.insert(masks.end(), extra.begin(), extra.end());
            mergeLineMasks();
        }
    }
    plan.stats.verifyMs = nowMs() - t3;
    plan.masks = finalMasks();
    plan.stats.codes = (int)plan.codes.size();
    plan.stats.totalMs = nowMs() - t0;
    return plan;
}

void fillRoundRect(Canvas& c, const Box& bx, int radius, const uint8_t* rgb, const uint8_t* rgb2, bool gradient) {
    Box b = clampBox(bx, c.w, c.h);
    const float r = (float)radius;
    for (int y = b.t; y < b.b; y++) {
        for (int x = b.l; x < b.r; x++) {
            if (r > 0) {
                float cx = x + 0.5f, cy = y + 0.5f;
                float dx = cx < bx.l + r ? bx.l + r - cx : (cx > bx.r - r ? cx - (bx.r - r) : 0);
                float dy = cy < bx.t + r ? bx.t + r - cy : (cy > bx.b - r ? cy - (bx.b - r) : 0);
                if (dx > 0 && dy > 0 && dx * dx + dy * dy > r * r) continue;
            }
            uint8_t* p = c.at(x, y);
            if (gradient && bx.w() > 1) {
                float f = (float)(x - bx.l) / (bx.w() - 1);
                for (int i = 0; i < 3; i++) p[i] = (uint8_t)std::lround(rgb[i] + (rgb2[i] - rgb[i]) * f);
            } else {
                p[0] = rgb[0]; p[1] = rgb[1]; p[2] = rgb[2];
            }
            p[3] = 255;
        }
    }
}

void paintPlan(Canvas& c, const MaskPlan& plan) {
    for (auto& m : plan.masks) fillRoundRect(c, m.box, m.radius, m.fill, m.fill2, m.gradient);
}

static std::string hexColor(const uint8_t* c) {
    char b[8];
    std::snprintf(b, sizeof b, "#%02x%02x%02x", c[0], c[1], c[2]);
    return b;
}

void MaskPlan::writeJson(Json& j, bool withText) const {
    j.key("masks").beginArray();
    for (auto& m : masks) {
        j.beginObject();
        j.key("box").beginArray().num(m.box.l).num(m.box.t).num(m.box.r).num(m.box.b).endArray();
        j.key("kind").num(m.kind).key("kindName").str(kindName(m.kind));
        j.key("fill").str(hexColor(m.fill));
        if (m.gradient) j.key("fill2").str(hexColor(m.fill2));
        j.key("radius").num(m.radius);
        j.endObject();
    }
    j.endArray();
    j.key("codes").beginArray();
    for (auto& c : codes) {
        j.beginObject();
        j.key("box").beginArray().num(c.box.l).num(c.box.t).num(c.box.r).num(c.box.b).endArray();
        j.key("linear").boolean(c.linear).key("decoded").boolean(c.decoded).key("finder").boolean(c.fromFinder);
        j.endObject();
    }
    j.endArray();
    if (withText) {
        j.key("lines").beginArray();
        for (auto& l : lines) {
            j.beginObject();
            j.key("text").str(toUtf8(l.rec.text)).key("conf").num(l.rec.conf);
            j.key("box").beginArray().num(l.box.l).num(l.box.t).num(l.box.r).num(l.box.b).endArray();
            j.endObject();
        }
        j.endArray();
    }
    j.key("maskStats").beginObject();
    j.key("codesMs").num(stats.codesMs).key("ocrMs").num(stats.ocrMs).key("findMs").num(stats.findMs);
    j.key("verifyMs").num(stats.verifyMs).key("totalMs").num(stats.totalMs).key("lines").num(stats.lines);
    j.key("codes").num(stats.codes).key("verifyLines").num(stats.verifyLines).key("verifyAdded").num(stats.verifyAdded);
    j.endObject();
}

}  // namespace oc
