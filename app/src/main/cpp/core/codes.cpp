#include "codes.h"

#include <cstdio>

#include <ReadBarcode.h>

namespace oc {

extern bool gMaskDebug;  // masker.cpp: traces for the host CLI

std::vector<uint8_t> luminance(const Image& im) {
    std::vector<uint8_t> lum((size_t)im.w * im.h);
    for (int y = 0; y < im.h; y++) {
        const uint8_t* p = im.at(0, y);
        uint8_t* o = lum.data() + (size_t)y * im.w;
        for (int x = 0; x < im.w; x++, p += 4) o[x] = (uint8_t)((p[0] * 77 + p[1] * 150 + p[2] * 29) >> 8);
    }
    return lum;
}

namespace {

/** bar edges of one row (or column) between a and b, with threshold thr */
std::vector<int> transitions(const uint8_t* lum, int w, int h, bool rows, int line, int a, int b, int thr) {
    std::vector<int> t;
    int prev = -1;
    for (int k = a; k < b; k++) {
        int v = rows ? lum[(size_t)line * w + k] : lum[(size_t)k * w + line];
        int d = v < thr ? 1 : 0;
        if (prev >= 0 && d != prev) t.push_back(k);
        prev = d;
    }
    return t;
}

float matchShare(const std::vector<int>& ref, const std::vector<int>& got, int tol) {
    if (ref.empty()) return 0;
    size_t j = 0;
    int hit = 0;
    for (int x : ref) {
        while (j < got.size() && got[j] < x - tol) j++;
        if (j < got.size() && std::abs(got[j] - x) <= tol) hit++;
    }
    // extra edges (text, other content) count against it too
    float extra = got.size() > ref.size() ? (float)(got.size() - ref.size()) / ref.size() : 0.f;
    return (float)hit / ref.size() - extra * 0.5f;
}

/** the full extent of a linear barcode around zxing's scan region */
Box linearExtent(const uint8_t* lum, int w, int h, const Box& found) {
    bool horizontal = found.w() >= found.h();  // bars vertical: compare rows
    int a = horizontal ? found.l : found.t, b = horizontal ? found.r : found.b;
    int lineCount = horizontal ? h : w;
    int mid = horizontal ? found.cy() : found.cx();
    a = std::clamp(a, 0, (horizontal ? w : h) - 1);
    b = std::clamp(b, a + 1, horizontal ? w : h);
    int lo = 255, hi = 0;
    for (int k = a; k < b; k++) {
        int v = horizontal ? lum[(size_t)mid * w + k] : lum[(size_t)k * w + mid];
        lo = std::min(lo, v);
        hi = std::max(hi, v);
    }
    int thr = (lo + hi) / 2;
    auto ref = transitions(lum, w, h, horizontal, mid, a, b, thr);
    if (ref.size() < 10) return found;
    int tol = std::max(2, (b - a) / 200);
    int maxExt = (b - a) * 2;
    int top = mid, bottom = mid;
    for (int line = mid - 1; line >= 0 && mid - line < maxExt; line--) {
        if (matchShare(ref, transitions(lum, w, h, horizontal, line, a, b, thr), tol) < 0.7f) break;
        top = line;
    }
    for (int line = mid + 1; line < lineCount && line - mid < maxExt; line++) {
        if (matchShare(ref, transitions(lum, w, h, horizontal, line, a, b, thr), tol) < 0.7f) break;
        bottom = line;
    }
    int quiet = std::max(4, (b - a) / 40);
    int edge = std::max(2, (b - a) / 150);
    // the first and last bars sit at the first / last transition
    int first = ref.front(), last = ref.back();
    if (horizontal) return Box{first - quiet, top - edge, last + quiet, bottom + 1 + edge};
    return Box{top - edge, first - quiet, bottom + 1 + edge, last + quiet};
}

// --- finder-pattern fallback for QR codes zxing could not read --------------------------------

struct Finder {
    float x, y, module;
    int hits;
};

bool ratioOk(const int* r, float* module) {
    int total = r[0] + r[1] + r[2] + r[3] + r[4];
    if (total < 7) return false;
    float m = total / 7.f;
    float tol = m * 0.6f;
    if (std::abs(r[0] - m) > tol || std::abs(r[1] - m) > tol || std::abs(r[3] - m) > tol || std::abs(r[4] - m) > tol) return false;
    if (std::abs(r[2] - 3 * m) > 3 * tol) return false;
    *module = m;
    return true;
}

/** vertical 1:1:3:1:1 through (x, y); returns the refined centre y or -1 */
float crossCheck(const std::vector<uint8_t>& dark, int w, int h, int x, int y, float module) {
    if (!dark[(size_t)y * w + x]) return -1;
    int r[5] = {0, 0, 0, 0, 0};
    int yy = y;
    while (yy >= 0 && dark[(size_t)yy * w + x]) { r[2]++; yy--; }
    while (yy >= 0 && !dark[(size_t)yy * w + x]) { r[1]++; yy--; }
    while (yy >= 0 && dark[(size_t)yy * w + x]) { r[0]++; yy--; }
    yy = y + 1;
    while (yy < h && dark[(size_t)yy * w + x]) { r[2]++; yy++; }
    int top = yy;
    while (yy < h && !dark[(size_t)yy * w + x]) { r[3]++; yy++; }
    while (yy < h && dark[(size_t)yy * w + x]) { r[4]++; yy++; }
    float m;
    if (!ratioOk(r, &m) || m > module * 1.6f || m < module / 1.6f) return -1;
    return top - r[2] / 2.f;
}

std::vector<Finder> findFinders(const std::vector<uint8_t>& dark, int w, int h) {
    std::vector<Finder> cands;
    auto consider = [&](const int* r, int endX, int y) {
        float m;
        if (!ratioOk(r, &m)) return;
        int cx = endX - r[4] - r[3] - r[2] / 2;
        if (cx < 0 || cx >= w) return;
        float cy = crossCheck(dark, w, h, cx, y, m);
        if (cy < 0) return;
        for (auto& f : cands)
            if (std::abs(f.x - cx) < m * 2 && std::abs(f.y - cy) < m * 2 && std::abs(f.module - m) < m * 0.5f) {
                f.x = (f.x * f.hits + cx) / (f.hits + 1);
                f.y = (f.y * f.hits + cy) / (f.hits + 1);
                f.module = (f.module * f.hits + m) / (f.hits + 1);
                f.hits++;
                return;
            }
        if (cands.size() < 200) cands.push_back(Finder{(float)cx, cy, m, 1});
    };
    for (int y = 0; y < h; y += 2) {
        int r[5] = {0, 0, 0, 0, 0};
        int state = 0;  // run being counted: 0, 2, 4 dark; 1, 3 light
        const uint8_t* row = dark.data() + (size_t)y * w;
        for (int x = 0; x < w; x++) {
            if (row[x]) {
                if (state & 1) state++;
                r[state]++;
            } else if (!(state & 1)) {
                if (state == 4) {
                    consider(r, x, y);
                    r[0] = r[2]; r[1] = r[3]; r[2] = r[4]; r[3] = 1; r[4] = 0;
                    state = 3;
                } else {
                    state++;
                    r[state]++;
                }
            } else {
                r[state]++;
            }
        }
        if (state == 4) consider(r, w, y);
    }
    std::vector<Finder> fs;
    for (auto& f : cands) if (f.hits >= 2) fs.push_back(f);
    return fs;
}

/** share of "dark" samples in a box (every other pixel) */
float darkShare(const std::vector<uint8_t>& dark, int w, const Box& box) {
    long dk = 0, n = 0;
    for (int y = box.t; y < box.b; y += 2)
        for (int x = box.l; x < box.r; x += 2) { dk += dark[(size_t)y * w + x]; n++; }
    return n ? (float)dk / n : 0;
}

bool overlapsAny(const std::vector<CodeRegion>& a, const std::vector<CodeRegion>& b, const Box& box) {
    for (auto* v : {&a, &b})
        for (auto& k : *v) {
            Box in = intersect(k.box, box);
            if (area(in) > 0.3 * std::min(area(k.box), area(box))) return true;
        }
    return false;
}

/** bounding box of the square symbol whose finder centres A, B lie on one side, extending along n */
Box symbolBox(Pt A, Pt B, float nx, float ny, float side, float e, int w, int h) {
    float L = std::hypot(B.x - A.x, B.y - A.y);
    float ux = (B.x - A.x) / L, uy = (B.y - A.y) / L;
    Pt c[4] = {{A.x - ux * e - nx * e, A.y - uy * e - ny * e},
               {B.x + ux * e - nx * e, B.y + uy * e - ny * e},
               {B.x + ux * e + nx * (side + e), B.y + uy * e + ny * (side + e)},
               {A.x - ux * e + nx * (side + e), A.y - uy * e + ny * (side + e)}};
    float l = c[0].x, r = l, t = c[0].y, bt = t;
    for (auto& p : c) { l = std::min(l, p.x); r = std::max(r, p.x); t = std::min(t, p.y); bt = std::max(bt, p.y); }
    return clampBox(Box{(int)std::floor(l), (int)std::floor(t), (int)std::ceil(r), (int)std::ceil(bt)}, w, h);
}

/**
 * Two finder patterns of a QR code whose third is cut off (by the screen edge, a bar): confirmed by
 * the timing pattern, the row of alternating modules 3 modules inside the line through their centres,
 * which also tells on which side the symbol lies (its normal goes to nx, ny).
 */
bool timingBetween(const std::vector<uint8_t>& dark, int w, int h, const Finder& A, const Finder& B, float* nx, float* ny,
                   float* module) {
    float L = std::hypot(B.x - A.x, B.y - A.y);
    float ux = (B.x - A.x) / L, uy = (B.y - A.y) / L;
    float mEst = (A.module + B.module) / 2;
    // centre distance is (N - 7) modules, N = 17 + 4v: try the versions near the estimate
    int v0 = (int)std::lround((L / mEst - 10) / 4);
    float bestScore = 0;
    for (int side = -1; side <= 1; side += 2) {
        float px = -uy * side, py = ux * side;
        for (int v = std::max(1, v0 - 1); v <= std::min(40, v0 + 1); v++) {
            float m = L / (10 + 4 * v);
            int n = 4 * v + 1;  // columns 8 .. N-9 of N = 17 + 4v
            int hit = 0, total = 0;
            for (int k = 0; k < n; k++) {
                float x = A.x + ux * (5 + k) * m + px * 3 * m, y = A.y + uy * (5 + k) * m + py * 3 * m;
                int xi = (int)std::lround(x), yi = (int)std::lround(y);
                if (xi < 0 || yi < 0 || xi >= w || yi >= h) continue;
                total++;
                if ((dark[(size_t)yi * w + xi] != 0) == (k % 2 == 0)) hit++;
            }
            if (total < 5) continue;
            float score = (float)hit / total;
            if (score > bestScore) { bestScore = score; *nx = px; *ny = py; *module = m; }
        }
    }
    return bestScore >= 0.85f;
}

std::vector<CodeRegion> finderFallback(const std::vector<uint8_t>& lum, int w, int h, const std::vector<CodeRegion>& known,
                                       const Cancel* cancel) {
    std::vector<CodeRegion> out;
    // adaptive binarization against the local mean, in both polarities (inverted codes: light modules)
    std::vector<uint32_t> integ((size_t)(w + 1) * (h + 1), 0);
    for (int y = 0; y < h; y++) {
        uint32_t row = 0;
        for (int x = 0; x < w; x++) {
            row += lum[(size_t)y * w + x];
            integ[(size_t)(y + 1) * (w + 1) + x + 1] = integ[(size_t)y * (w + 1) + x + 1] + row;
        }
    }
    const int R = std::max(8, std::min(w, h) / 40);
    std::vector<uint8_t> dark((size_t)w * h), light((size_t)w * h);
    for (int y = 0; y < h; y++) {
        int y0 = std::max(0, y - R), y1 = std::min(h, y + R + 1);
        for (int x = 0; x < w; x++) {
            int x0 = std::max(0, x - R), x1 = std::min(w, x + R + 1);
            uint64_t s = (uint64_t)integ[(size_t)y1 * (w + 1) + x1] - integ[(size_t)y0 * (w + 1) + x1] -
                         integ[(size_t)y1 * (w + 1) + x0] + integ[(size_t)y0 * (w + 1) + x0];
            int mean = (int)(s / ((uint64_t)(y1 - y0) * (x1 - x0)));
            int v = lum[(size_t)y * w + x];
            dark[(size_t)y * w + x] = (v < mean - 12 && v < 200) ? 1 : 0;
            light[(size_t)y * w + x] = (v > mean + 12 && v > 55) ? 1 : 0;
        }
    }
    for (const auto* modules : {&dark, &light}) {
        if (cancelled(cancel)) throw Cancelled();
        const auto& bin = *modules;
        std::vector<Finder> fs = findFinders(bin, w, h);
        std::vector<bool> used(fs.size(), false);
        // three finders: the whole symbol
        for (size_t a = 0; a < fs.size(); a++) {
            for (size_t b = 0; b < fs.size(); b++) {
                if (b == a) continue;
                for (size_t c = b + 1; c < fs.size(); c++) {
                    if (c == a || used[a] || used[b] || used[c]) continue;
                    const Finder &A = fs[a], &B = fs[b], &C = fs[c];
                    float mx = std::max({A.module, B.module, C.module}), mn = std::min({A.module, B.module, C.module});
                    if (mx > mn * 1.4f) continue;
                    float abx = B.x - A.x, aby = B.y - A.y, acx = C.x - A.x, acy = C.y - A.y;
                    float lab = std::hypot(abx, aby), lac = std::hypot(acx, acy);
                    if (lab < 1 || lac < 1) continue;
                    if (std::max(lab, lac) > std::min(lab, lac) * 1.25f) continue;
                    float cosv = (abx * acx + aby * acy) / (lab * lac);
                    if (std::abs(cosv) > 0.2f) continue;
                    float m = (A.module + B.module + C.module) / 3;
                    if (lab < m * 10) continue;
                    // corners of the symbol: the three finder centres sit 3.5 modules inside them
                    float ux = abx / lab, uy = aby / lab, vx = acx / lac, vy = acy / lac;
                    float e = m * 4.5f;
                    Pt corners[4] = {
                        {A.x - ux * e - vx * e, A.y - uy * e - vy * e},
                        {B.x + ux * e - vx * e, B.y + uy * e - vy * e},
                        {C.x - ux * e + vx * e, C.y - uy * e + vy * e},
                        {B.x + C.x - A.x + ux * e + vx * e, B.y + C.y - A.y + uy * e + vy * e},
                    };
                    float l = corners[0].x, r = l, t = corners[0].y, bt = t;
                    for (auto& p : corners) { l = std::min(l, p.x); r = std::max(r, p.x); t = std::min(t, p.y); bt = std::max(bt, p.y); }
                    Box box = clampBox(Box{(int)l, (int)t, (int)std::ceil(r), (int)std::ceil(bt)}, w, h);
                    if (box.w() < 16 || box.h() < 16) continue;
                    // dense modules inside, like a QR code
                    float share = darkShare(bin, w, box);
                    if (share < 0.2f || share > 0.75f) continue;
                    if (overlapsAny(known, out, box)) continue;
                    used[a] = used[b] = used[c] = true;
                    if (gMaskDebug)
                        std::fprintf(stderr, "code: 3 finders (%s) m=%.1f box %d,%d-%d,%d share %.2f\n", modules == &dark ? "dark" : "light", m,
                                     box.l, box.t, box.r, box.b, share);
                    out.push_back(CodeRegion{box, false, false, true});
                }
            }
        }
        // two finders (the third cut off): confirmed by the timing pattern between them
        for (size_t a = 0; a < fs.size(); a++) {
            for (size_t b = a + 1; b < fs.size(); b++) {
                if (used[a] || used[b]) continue;
                const Finder &A = fs[a], &B = fs[b];
                if (std::max(A.module, B.module) > std::min(A.module, B.module) * 1.4f) continue;
                float L = std::hypot(B.x - A.x, B.y - A.y), m = (A.module + B.module) / 2;
                if (L < m * 12 || L > m * 190) continue;
                float nx = 0, ny = 0, mod = m;
                if (!timingBetween(bin, w, h, A, B, &nx, &ny, &mod)) continue;
                Box box = symbolBox(Pt{A.x, A.y}, Pt{B.x, B.y}, nx, ny, L, mod * 4.5f, w, h);
                if (box.w() < 16 || box.h() < 16) continue;
                float share = darkShare(bin, w, box);
                if (share < 0.2f || share > 0.75f) continue;
                if (overlapsAny(known, out, box)) continue;
                used[a] = used[b] = true;
                if (gMaskDebug)
                    std::fprintf(stderr, "code: 2 finders + timing (%s) m=%.1f L=%.0f box %d,%d-%d,%d share %.2f\n",
                                 modules == &dark ? "dark" : "light", mod, L, box.l, box.t, box.r, box.b, share);
                out.push_back(CodeRegion{box, false, false, true});
            }
        }
        // two finders on a diagonal (top-right and bottom-left), the corner one cut off: its
        // place lies outside the picture, and a timing pattern runs from a finder towards it
        for (size_t a = 0; a < fs.size(); a++) {
            for (size_t b = a + 1; b < fs.size(); b++) {
                if (used[a] || used[b]) continue;
                const Finder &A = fs[a], &B = fs[b];
                if (std::max(A.module, B.module) > std::min(A.module, B.module) * 1.4f) continue;
                float L = std::hypot(B.x - A.x, B.y - A.y), m0 = (A.module + B.module) / 2;
                if (L < m0 * 17 || L > m0 * 260) continue;
                float mx = (A.x + B.x) / 2, my = (A.y + B.y) / 2;
                float nx = -(B.y - A.y) / L, ny = (B.x - A.x) / L;
                bool found = false;
                for (int sgn = -1; sgn <= 1 && !found; sgn += 2) {
                    Pt C{mx + sgn * nx * L / 2, my + sgn * ny * L / 2};      // the cut corner finder
                    Pt D{mx - sgn * nx * L / 2, my - sgn * ny * L / 2};      // the opposite corner
                    if (C.x >= 0 && C.y >= 0 && C.x < w && C.y < h) continue;  // must be out of view
                    if (D.x < 0 || D.y < 0 || D.x >= w || D.y >= h) continue;
                    for (int which = 0; which < 2 && !found; which++) {
                        const Finder& P = which ? B : A;
                        const Finder& Q = which ? A : B;
                        float side = std::hypot(C.x - P.x, C.y - P.y);
                        float ux = (C.x - P.x) / side, uy = (C.y - P.y) / side;
                        float vx = (Q.x - C.x) / side, vy = (Q.y - C.y) / side;
                        for (float f = 0.8f; f <= 1.21f && !found; f += 0.025f) {
                            float m = m0 * f;
                            int hit = 0, total = 0;
                            for (int k = 0;; k++) {
                                float x = P.x + ux * (5 + k) * m + vx * 3 * m, y = P.y + uy * (5 + k) * m + vy * 3 * m;
                                int xi = (int)std::lround(x), yi = (int)std::lround(y);
                                if (xi < 0 || yi < 0 || xi >= w || yi >= h) break;
                                total++;
                                if ((bin[(size_t)yi * w + xi] != 0) == (k % 2 == 0)) hit++;
                            }
                            if (total < 5 || (float)hit / total < 0.85f) continue;
                            float e = 5.5f * m * 1.42f;
                            Pt c[4] = {Pt{A.x, A.y}, Pt{B.x, B.y}, C, D};
                            float l = 1e9f, r = -1e9f, t = 1e9f, bt = -1e9f;
                            for (auto& p : c) { l = std::min(l, p.x); r = std::max(r, p.x); t = std::min(t, p.y); bt = std::max(bt, p.y); }
                            Box box = clampBox(Box{(int)(l - e), (int)(t - e), (int)std::ceil(r + e), (int)std::ceil(bt + e)}, w, h);
                            float share = darkShare(bin, w, box);
                            if (share < 0.2f || share > 0.75f || overlapsAny(known, out, box)) continue;
                            used[a] = used[b] = true;
                            found = true;
                            if (gMaskDebug)
                                std::fprintf(stderr, "code: 2 diagonal finders + timing (%s) m=%.1f box %d,%d-%d,%d share %.2f\n",
                                             modules == &dark ? "dark" : "light", m, box.l, box.t, box.r, box.b, share);
                            out.push_back(CodeRegion{box, false, false, true});
                        }
                    }
                }
            }
        }
        // one finder, the other two cut off by the screen's edge (a code scrolled half out of
        // view): the timing pattern running from it to that edge vouches for it
        for (size_t a = 0; a < fs.size(); a++) {
            if (used[a]) continue;
            const Finder& F = fs[a];
            static const int dirs[4][2] = {{0, -1}, {0, 1}, {-1, 0}, {1, 0}};
            for (auto& d : dirs) {
                bool found = false;
                for (int side = -1; side <= 1 && !found; side += 2) {
                    const int sx = -d[1] * side, sy = d[0] * side;
                    // the module measured on the finder is a rough one (strokes bleed, inverted
                    // codes most): try sizes around it
                    float m = F.module, best = 0;
                    int bestTotal = 0;
                    float bestEdge = 1e9f;
                    for (float f = 0.8f; f <= 1.21f; f += 0.025f) {
                        float mm = F.module * f;
                        int hit = 0, total = 0;
                        float lastX = F.x, lastY = F.y;
                        for (int k = 0;; k++) {
                            float x = F.x + d[0] * (5 + k) * mm + sx * 3 * mm, y = F.y + d[1] * (5 + k) * mm + sy * 3 * mm;
                            int xi = (int)std::lround(x), yi = (int)std::lround(y);
                            if (xi < 0 || yi < 0 || xi >= w || yi >= h) break;
                            total++;
                            if ((bin[(size_t)yi * w + xi] != 0) == (k % 2 == 0)) hit++;
                            lastX = x; lastY = y;
                        }
                        float score = total ? (float)hit / total : 0;
                        if (total >= 6 && score > best) {
                            best = score; m = mm; bestTotal = total;
                            bestEdge = d[0] < 0 ? lastX : d[0] > 0 ? w - 1 - lastX : d[1] < 0 ? lastY : h - 1 - lastY;
                        }
                    }
                    // the pattern has to run out at the edge (else the code is whole and was found)
                    if (bestTotal < 6 || best < 0.85f || bestEdge > 1.5f * m) continue;
                    // across: modules until a quiet zone of 4 light modules
                    int across = 0, quiet = 0;
                    for (int step = (int)(4 * m);; step++) {
                        int xi = (int)std::lround(F.x + sx * step), yi = (int)std::lround(F.y + sy * step);
                        if (xi < 0 || yi < 0 || xi >= w || yi >= h) { across = step; break; }
                        if (bin[(size_t)yi * w + xi]) quiet = 0;
                        else if (++quiet >= 4 * m) { across = step - quiet; break; }
                        if (step > 200 * m) break;
                    }
                    if (across < 14 * m) continue;
                    float e = 5.5f * m;
                    float x0 = F.x - sx * e - (d[0] > 0 ? e : 0), x1 = F.x + sx * (across + 2.5f * m) + (d[0] < 0 ? e : 0);
                    float y0 = F.y - sy * e - (d[1] > 0 ? e : 0), y1 = F.y + sy * (across + 2.5f * m) + (d[1] < 0 ? e : 0);
                    if (d[0] < 0) x0 = 0; if (d[0] > 0) x1 = (float)w;
                    if (d[1] < 0) y0 = 0; if (d[1] > 0) y1 = (float)h;
                    if (sx == 0) { x0 = F.x - e; x1 = F.x + e; if (d[0] < 0) x0 = 0; if (d[0] > 0) x1 = (float)w; }
                    if (sy == 0) { y0 = F.y - e; y1 = F.y + e; if (d[1] < 0) y0 = 0; if (d[1] > 0) y1 = (float)h; }
                    Box box = clampBox(Box{(int)std::floor(std::min(x0, x1)), (int)std::floor(std::min(y0, y1)), (int)std::ceil(std::max(x0, x1)),
                                           (int)std::ceil(std::max(y0, y1))}, w, h);
                    if (box.w() < 16 || box.h() < 16) continue;
                    float share = darkShare(bin, w, box);
                    if (share < 0.25f || share > 0.75f) continue;
                    if (overlapsAny(known, out, box)) continue;
                    used[a] = true;
                    found = true;
                    if (gMaskDebug)
                        std::fprintf(stderr, "code: 1 finder + timing to the edge (%s) m=%.1f box %d,%d-%d,%d share %.2f\n",
                                     modules == &dark ? "dark" : "light", m, box.l, box.t, box.r, box.b, share);
                    out.push_back(CodeRegion{box, false, false, true});
                }
                if (found) break;
            }
        }
    }
    return out;
}

}  // namespace

std::vector<CodeRegion> findCodes(const Image& im, const Cancel* cancel) {
    std::vector<CodeRegion> out;
    if (im.w < 32 || im.h < 32) return out;
    auto lum = luminance(im);
    ZXing::ImageView view(lum.data(), im.w, im.h, ZXing::ImageFormat::Lum);
    ZXing::ReaderOptions opts;
    opts.setFormats(ZXing::BarcodeFormat::All);
    opts.setTryHarder(true);
    opts.setTryRotate(true);
    opts.setTryInvert(true);
    opts.setTryDownscale(true);
    opts.setReturnErrors(true);
    opts.setMaxNumberOfSymbols(32);
    ZXing::Barcodes found;
    try {
        found = ZXing::ReadBarcodes(view, opts);
    } catch (...) {
        found.clear();
    }
    if (cancelled(cancel)) throw Cancelled();
    for (auto& b : found) {
        const auto& p = b.position();
        Quad q;
        for (int i = 0; i < 4; i++) q.p[i] = Pt{(float)p[i].x, (float)p[i].y};
        Box box = q.bounds();
        bool linear = b.format() <= ZXing::BarcodeFormat::AllLinear;
        if (gMaskDebug)
            std::fprintf(stderr, "code: zxing %s valid=%d error='%s' at %d,%d-%d,%d\n", ZXing::ToString(b.format()).c_str(), b.isValid(),
                         b.error().msg().c_str(), box.l, box.t, box.r, box.b);
        if (linear) {
            if (std::max(box.w(), box.h()) < 40) continue;
            box = linearExtent(lum.data(), im.w, im.h, box);
        } else {
            int side = std::max(box.w(), box.h());
            if (side < 12) continue;
            // a symbol that did not decode: QR codes have their finder patterns to vouch for them;
            // an undecodable Data Matrix / Aztec / … is a glyph's L or ring, or a block of text
            // (screens show codes crisp enough to decode)
            bool qrFamily = b.format() == ZXing::BarcodeFormat::QRCode || b.format() == ZXing::BarcodeFormat::MicroQRCode ||
                            b.format() == ZXing::BarcodeFormat::RMQRCode;
            if (!b.isValid() && !qrFamily) continue;
            // an undecoded QR / Micro QR must still look like one: a square (rMQR is oblong)
            if (!b.isValid() && b.format() != ZXing::BarcodeFormat::RMQRCode) {
                auto len = [&](int i, int j) { return std::hypot((float)(p[i].x - p[j].x), (float)(p[i].y - p[j].y)); };
                float s0 = len(0, 1), s1 = len(1, 2), s2 = len(2, 3), s3 = len(3, 0);
                float lo = std::min({s0, s1, s2, s3}), hi = std::max({s0, s1, s2, s3});
                float dx1 = (float)(p[1].x - p[0].x), dy1 = (float)(p[1].y - p[0].y), dx2 = (float)(p[3].x - p[0].x), dy2 = (float)(p[3].y - p[0].y);
                float cosv = (dx1 * dx2 + dy1 * dy2) / std::max(1.f, s0 * s3);
                if (lo < 12 || hi > lo * 1.2f || std::abs(cosv) > 0.15f) continue;
            }
            int m = std::max(4, side / 25);
            box = inflate(box, m, m);
        }
        box = clampBox(box, im.w, im.h);
        if (box.empty()) continue;
        bool dup = false;
        for (auto& o : out) {
            Box in = intersect(o.box, box);
            if (area(in) > 0.6 * std::min(area(o.box), area(box))) { o.box = unionBox(o.box, box); o.decoded |= b.isValid(); dup = true; }
        }
        if (!dup) out.push_back(CodeRegion{box, linear, b.isValid(), false});
    }
    auto extra = finderFallback(lum, im.w, im.h, out, cancel);
    out.insert(out.end(), extra.begin(), extra.end());
    return out;
}

}  // namespace oc
