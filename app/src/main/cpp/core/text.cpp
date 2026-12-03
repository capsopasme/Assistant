#include "text.h"

namespace oc {

std::u32string fromUtf8(const std::string& s) {
    std::u32string out;
    out.reserve(s.size());
    size_t i = 0;
    while (i < s.size()) {
        unsigned char c = (unsigned char)s[i];
        char32_t cp;
        int n;
        if (c < 0x80) { cp = c; n = 1; }
        else if ((c >> 5) == 0x6) { cp = c & 0x1F; n = 2; }
        else if ((c >> 4) == 0xE) { cp = c & 0x0F; n = 3; }
        else if ((c >> 3) == 0x1E) { cp = c & 0x07; n = 4; }
        else { i++; continue; }
        if (i + n > s.size()) break;
        bool ok = true;
        for (int k = 1; k < n; k++) {
            unsigned char cc = (unsigned char)s[i + k];
            if ((cc >> 6) != 0x2) { ok = false; break; }
            cp = (cp << 6) | (cc & 0x3F);
        }
        if (!ok) { i++; continue; }
        out.push_back(cp);
        i += n;
    }
    return out;
}

std::string toUtf8(char32_t c) {
    std::string o;
    if (c < 0x80) o.push_back((char)c);
    else if (c < 0x800) { o.push_back((char)(0xC0 | (c >> 6))); o.push_back((char)(0x80 | (c & 0x3F))); }
    else if (c < 0x10000) {
        o.push_back((char)(0xE0 | (c >> 12))); o.push_back((char)(0x80 | ((c >> 6) & 0x3F))); o.push_back((char)(0x80 | (c & 0x3F)));
    } else {
        o.push_back((char)(0xF0 | (c >> 18))); o.push_back((char)(0x80 | ((c >> 12) & 0x3F)));
        o.push_back((char)(0x80 | ((c >> 6) & 0x3F))); o.push_back((char)(0x80 | (c & 0x3F)));
    }
    return o;
}

std::string toUtf8(const std::u32string& s) {
    std::string o;
    o.reserve(s.size() * 3);
    for (char32_t c : s) o += toUtf8(c);
    return o;
}

std::u32string normalizeForMatch(const std::u32string& in) {
    std::u32string c = in;
    for (auto& ch : c) {
        if (ch >= 0xFF01 && ch <= 0xFF5E) ch = ch - 0xFEE0;  // full-width ASCII
        else if (ch == 0x3000 || ch == 0xA0) ch = U' ';
        else if (ch == 0x00B7 || ch == 0x2022 || ch == 0x30FB || ch == 0x2219 || ch == 0x22C5 || ch == 0xFF65) ch = 0x00B7;  // middle dots
        else if (ch == 0x2010 || ch == 0x2011 || ch == 0x2012 || ch == 0x2013 || ch == 0x2014 || ch == 0x2212 || ch == 0xFE63) ch = U'-';
        else if (ch == 0x00D7) ch = U'X';  // × read for the X of an ID number
        else if (ch == 0x3010) ch = U'[';   // 【
        else if (ch == 0x3011) ch = U']';   // 】
    }
    auto dig = [&](long i) { return i >= 0 && i < (long)c.size() && isDigit(c[i]); };
    for (long i = 0; i < (long)c.size(); i++) {
        char32_t ch = c[i];
        if (!(ch == U'O' || ch == U'o' || ch == U'I' || ch == U'l' || ch == U'|')) continue;
        bool between = dig(i - 1) && dig(i + 1);
        bool before = dig(i - 1) && dig(i - 2);
        bool after = dig(i + 1) && dig(i + 2);
        if (between || before || after) c[i] = (ch == U'O' || ch == U'o') ? U'0' : U'1';
    }
    return c;
}

float advanceEm(char32_t c) {
    if (isSpace(c)) return 0.3f;
    if (isCjkLike(c)) return 1.f;
    static const std::u32string narrow = U"iljI1!|.,:;'`frt()[]{}";
    static const std::u32string wide = U"mwMW@%";
    if (narrow.find(c) != std::u32string::npos) return 0.32f;
    if (wide.find(c) != std::u32string::npos) return 0.85f;
    if (c >= U'A' && c <= U'Z') return 0.66f;
    return 0.56f;
}

}  // namespace oc
