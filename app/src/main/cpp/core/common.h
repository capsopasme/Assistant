// Shared basic types for the OCR / masking core. Pure C++17, no platform headers: the same code
// runs in the app (through JNI) and in the host test tool, so what CI measures is what ships.
#pragma once

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <string>
#include <vector>

namespace oc {

/** An RGBA8888 image in memory (not owned). Colour space doesn't matter to the models. */
struct Image {
    const uint8_t* px = nullptr;
    int w = 0, h = 0;
    int stride = 0;  // bytes per row
    const uint8_t* at(int x, int y) const { return px + (size_t)y * stride + (size_t)x * 4; }
};

/** A writable RGBA8888 image that owns its pixels. */
struct Canvas {
    std::vector<uint8_t> data;
    int w = 0, h = 0;
    Canvas() = default;
    Canvas(int w_, int h_) : data((size_t)w_ * h_ * 4, 0), w(w_), h(h_) {}
    static Canvas copyOf(const Image& im) {
        Canvas c(im.w, im.h);
        for (int y = 0; y < im.h; y++) std::copy(im.at(0, y), im.at(0, y) + (size_t)im.w * 4, c.data.data() + (size_t)y * im.w * 4);
        return c;
    }
    Image view() const { return Image{data.data(), w, h, w * 4}; }
    uint8_t* at(int x, int y) { return data.data() + ((size_t)y * w + x) * 4; }
};

struct Pt {
    float x = 0, y = 0;
};

/** Axis-aligned box, r and b exclusive. */
struct Box {
    int l = 0, t = 0, r = 0, b = 0;
    int w() const { return r - l; }
    int h() const { return b - t; }
    bool empty() const { return r <= l || b <= t; }
    int cx() const { return (l + r) / 2; }
    int cy() const { return (t + b) / 2; }
};

inline Box unionBox(const Box& a, const Box& b) {
    if (a.empty()) return b;
    if (b.empty()) return a;
    return Box{std::min(a.l, b.l), std::min(a.t, b.t), std::max(a.r, b.r), std::max(a.b, b.b)};
}
inline Box intersect(const Box& a, const Box& b) {
    return Box{std::max(a.l, b.l), std::max(a.t, b.t), std::min(a.r, b.r), std::min(a.b, b.b)};
}
inline long area(const Box& a) { return a.empty() ? 0 : (long)a.w() * a.h(); }
inline Box clampBox(const Box& a, int w, int h) {
    return Box{std::clamp(a.l, 0, w), std::clamp(a.t, 0, h), std::clamp(a.r, 0, w), std::clamp(a.b, 0, h)};
}
inline Box inflate(const Box& a, int dx, int dy) { return Box{a.l - dx, a.t - dy, a.r + dx, a.b + dy}; }

/**
 * A detected text line: four corners clockwise from top-left (p[0] TL, p[1] TR, p[2] BR, p[3] BL)
 * as PaddleOCR orders them, in image pixels.
 */
struct Quad {
    Pt p[4];
    Box bounds() const {
        float l = p[0].x, t = p[0].y, r = p[0].x, b = p[0].y;
        for (const auto& q : p) { l = std::min(l, q.x); t = std::min(t, q.y); r = std::max(r, q.x); b = std::max(b, q.y); }
        return Box{(int)std::floor(l), (int)std::floor(t), (int)std::ceil(r), (int)std::ceil(b)};
    }
    float width() const { return std::max(dist(p[0], p[1]), dist(p[3], p[2])); }
    float height() const { return std::max(dist(p[0], p[3]), dist(p[1], p[2])); }
    static float dist(const Pt& a, const Pt& b) { return std::hypot(a.x - b.x, a.y - b.y); }
    /** a point at fraction u along the text (0 = start) and v across it (0 = top) */
    Pt at(float u, float v) const {
        Pt top{p[0].x + (p[1].x - p[0].x) * u, p[0].y + (p[1].y - p[0].y) * u};
        Pt bot{p[3].x + (p[2].x - p[3].x) * u, p[3].y + (p[2].y - p[3].y) * u};
        return Pt{top.x + (bot.x - top.x) * v, top.y + (bot.y - top.y) * v};
    }
    /** the slice of the line between fractions u0 and u1, as a box */
    Box slice(float u0, float u1) const {
        Quad s;
        s.p[0] = at(u0, 0); s.p[1] = at(u1, 0); s.p[2] = at(u1, 1); s.p[3] = at(u0, 1);
        return s.bounds();
    }
    static Quad of(const Box& b) {
        Quad q;
        q.p[0] = {(float)b.l, (float)b.t}; q.p[1] = {(float)b.r, (float)b.t};
        q.p[2] = {(float)b.r, (float)b.b}; q.p[3] = {(float)b.l, (float)b.b};
        return q;
    }
};

/** Cooperative cancellation: checked between steps (and between operators of a network run). */
using Cancel = std::atomic<bool>;
inline bool cancelled(const Cancel* c) { return c && c->load(std::memory_order_relaxed); }

/** Thrown when a job is cancelled; callers translate it to "no result". */
struct Cancelled {};

}  // namespace oc
