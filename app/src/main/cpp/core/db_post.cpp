#include "db_post.h"

namespace oc {

static float cross(const Pt& o, const Pt& a, const Pt& b) { return (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x); }

std::vector<Pt> convexHull(std::vector<Pt> pts) {
    if (pts.size() < 3) return pts;
    std::sort(pts.begin(), pts.end(), [](const Pt& a, const Pt& b) { return a.x < b.x || (a.x == b.x && a.y < b.y); });
    std::vector<Pt> h(pts.size() * 2);
    size_t k = 0;
    for (size_t i = 0; i < pts.size(); i++) {
        while (k >= 2 && cross(h[k - 2], h[k - 1], pts[i]) <= 0) k--;
        h[k++] = pts[i];
    }
    for (size_t i = pts.size() - 1, t = k + 1; i-- > 0;) {
        while (k >= t && cross(h[k - 2], h[k - 1], pts[i]) <= 0) k--;
        h[k++] = pts[i];
    }
    h.resize(k - 1);
    return h;
}

Quad orderPaddle(const Pt c[4]) {
    // PaddleOCR get_mini_boxes: sort by x; the left pair by y gives TL / BL, the right pair TR / BR
    Pt s[4] = {c[0], c[1], c[2], c[3]};
    std::sort(s, s + 4, [](const Pt& a, const Pt& b) { return a.x < b.x; });
    Pt tl, bl, tr, br;
    if (s[1].y > s[0].y) { tl = s[0]; bl = s[1]; } else { tl = s[1]; bl = s[0]; }
    if (s[3].y > s[2].y) { tr = s[2]; br = s[3]; } else { tr = s[3]; br = s[2]; }
    Quad q;
    q.p[0] = tl; q.p[1] = tr; q.p[2] = br; q.p[3] = bl;
    return q;
}

Quad minAreaRect(const std::vector<Pt>& hull) {
    Pt c[4];
    if (hull.empty()) return Quad{};
    if (hull.size() < 3) {
        float l = hull[0].x, r = l, t = hull[0].y, b = t;
        for (auto& p : hull) { l = std::min(l, p.x); r = std::max(r, p.x); t = std::min(t, p.y); b = std::max(b, p.y); }
        c[0] = {l, t}; c[1] = {r, t}; c[2] = {r, b}; c[3] = {l, b};
        return orderPaddle(c);
    }
    double best = 1e30;
    size_t n = hull.size();
    for (size_t i = 0; i < n; i++) {
        const Pt& a = hull[i];
        const Pt& b = hull[(i + 1) % n];
        double ex = b.x - a.x, ey = b.y - a.y;
        double len = std::hypot(ex, ey);
        if (len < 1e-9) continue;
        ex /= len; ey /= len;
        double minU = 1e30, maxU = -1e30, minV = 1e30, maxV = -1e30;
        for (auto& p : hull) {
            double u = (p.x - a.x) * ex + (p.y - a.y) * ey;
            double v = -(p.x - a.x) * ey + (p.y - a.y) * ex;
            minU = std::min(minU, u); maxU = std::max(maxU, u);
            minV = std::min(minV, v); maxV = std::max(maxV, v);
        }
        double ar = (maxU - minU) * (maxV - minV);
        if (ar < best - 1e-6) {
            best = ar;
            auto P = [&](double u, double v) { return Pt{(float)(a.x + u * ex - v * ey), (float)(a.y + u * ey + v * ex)}; };
            c[0] = P(minU, minV); c[1] = P(maxU, minV); c[2] = P(maxU, maxV); c[3] = P(minU, maxV);
        }
    }
    return orderPaddle(c);
}

static float rectSide(const Quad& q, bool shortSide) {
    float a = Quad::dist(q.p[0], q.p[1]), b = Quad::dist(q.p[1], q.p[2]);
    return shortSide ? std::min(a, b) : std::max(a, b);
}

/** mean of prob inside the quad (box_score_fast: polygon mask over the quad's integer corners) */
static float scoreFast(const float* prob, int w, int h, const Quad& q) {
    float fx0 = q.p[0].x, fx1 = q.p[0].x, fy0 = q.p[0].y, fy1 = q.p[0].y;
    for (auto& p : q.p) { fx0 = std::min(fx0, p.x); fx1 = std::max(fx1, p.x); fy0 = std::min(fy0, p.y); fy1 = std::max(fy1, p.y); }
    int xmin = std::clamp((int)std::floor(fx0), 0, w - 1), xmax = std::clamp((int)std::ceil(fx1), 0, w - 1);
    int ymin = std::clamp((int)std::floor(fy0), 0, h - 1), ymax = std::clamp((int)std::ceil(fy1), 0, h - 1);
    // integer polygon like numpy's astype(int32) (truncation)
    Pt v[4];
    for (int i = 0; i < 4; i++) v[i] = Pt{(float)(int)(q.p[i].x - xmin), (float)(int)(q.p[i].y - ymin)};
    double sum = 0;
    long cnt = 0;
    for (int y = 0; y <= ymax - ymin; y++) {
        float lo = 1e9f, hi = -1e9f;
        for (int i = 0; i < 4; i++) {
            const Pt& a = v[i];
            const Pt& b = v[(i + 1) % 4];
            float y0 = std::min(a.y, b.y), y1 = std::max(a.y, b.y);
            if (y < y0 || y > y1) continue;
            if (y1 == y0) { lo = std::min({lo, a.x, b.x}); hi = std::max({hi, a.x, b.x}); continue; }
            float x = a.x + (b.x - a.x) * (y - a.y) / (b.y - a.y);
            lo = std::min(lo, x); hi = std::max(hi, x);
        }
        if (hi < lo) continue;
        int x0 = std::max(0, (int)std::ceil(lo - 1e-4f)), x1 = std::min(xmax - xmin, (int)std::floor(hi + 1e-4f));
        const float* row = prob + (size_t)(y + ymin) * w + xmin;
        for (int x = x0; x <= x1; x++) { sum += row[x]; cnt++; }
    }
    return cnt ? (float)(sum / cnt) : 0.f;
}

std::vector<DetBox> dbBoxes(const float* prob, int w, int h, int outW, int outH, const DbParams& p) {
    std::vector<DetBox> out;
    const size_t n = (size_t)w * h;
    std::vector<uint8_t> mask(n);
    for (size_t i = 0; i < n; i++) mask[i] = prob[i] > p.thresh ? 1 : 0;
    std::vector<int> stack;
    std::vector<Pt> boundary;
    int found = 0;
    for (size_t start = 0; start < n; start++) {
        if (mask[start] != 1) continue;
        stack.clear();
        boundary.clear();
        stack.push_back((int)start);
        mask[start] = 2;
        while (!stack.empty()) {
            int q = stack.back();
            stack.pop_back();
            int x = q % w, y = q / w;
            bool edge = x == 0 || y == 0 || x == w - 1 || y == h - 1 ||
                        !mask[q - 1] || !mask[q + 1] || !mask[q - w] || !mask[q + w];
            if (edge) boundary.push_back(Pt{(float)x, (float)y});
            for (int dy = -1; dy <= 1; dy++) {
                int yy = y + dy;
                if (yy < 0 || yy >= h) continue;
                for (int dx = -1; dx <= 1; dx++) {
                    int xx = x + dx;
                    if (xx < 0 || xx >= w) continue;
                    int r = yy * w + xx;
                    if (mask[r] == 1) { mask[r] = 2; stack.push_back(r); }
                }
            }
        }
        if (++found > p.maxCandidates) break;
        Quad box = minAreaRect(convexHull(boundary));
        if (rectSide(box, true) < p.minSize) continue;
        float score = scoreFast(prob, w, h, box);
        if (score < p.boxThresh) continue;
        // unclip: the rectangle offset outwards by area * ratio / perimeter on every side; the
        // minimum-area rectangle of that rounded shape is the rectangle grown by the same amount
        float a = Quad::dist(box.p[0], box.p[1]), b = Quad::dist(box.p[1], box.p[2]);
        if (a < 1e-3f || b < 1e-3f) continue;
        float d = a * b * p.unclipRatio / (2.f * (a + b));
        float ux = (box.p[1].x - box.p[0].x) / a, uy = (box.p[1].y - box.p[0].y) / a;  // along p0->p1
        float vx = (box.p[3].x - box.p[0].x) / b, vy = (box.p[3].y - box.p[0].y) / b;  // along p0->p3
        Pt c[4] = {
            {box.p[0].x - ux * d - vx * d, box.p[0].y - uy * d - vy * d},
            {box.p[1].x + ux * d - vx * d, box.p[1].y + uy * d - vy * d},
            {box.p[2].x + ux * d + vx * d, box.p[2].y + uy * d + vy * d},
            {box.p[3].x - ux * d + vx * d, box.p[3].y - uy * d + vy * d},
        };
        Quad big = orderPaddle(c);
        if (rectSide(big, true) < p.minSize + 2) continue;
        DetBox db;
        for (int i = 0; i < 4; i++) {
            db.quad.p[i].x = std::clamp(std::round(big.p[i].x / w * outW), 0.f, (float)outW);
            db.quad.p[i].y = std::clamp(std::round(big.p[i].y / h * outH), 0.f, (float)outH);
        }
        // filter_tag_det_res: drop boxes 3 px or less across
        if ((int)Quad::dist(db.quad.p[0], db.quad.p[1]) <= 3 || (int)Quad::dist(db.quad.p[0], db.quad.p[3]) <= 3) continue;
        db.score = score;
        out.push_back(db);
    }
    return out;
}

}  // namespace oc
