// UTF-8 <-> UTF-32 and character classes for Chinese / English screen text.
#pragma once

#include <string>

namespace oc {

std::u32string fromUtf8(const std::string& s);
std::string toUtf8(const std::u32string& s);
std::string toUtf8(char32_t c);

inline bool isDigit(char32_t c) { return c >= U'0' && c <= U'9'; }
inline bool isAsciiAlpha(char32_t c) { return (c >= U'a' && c <= U'z') || (c >= U'A' && c <= U'Z'); }
inline bool isAsciiAlnum(char32_t c) { return isDigit(c) || isAsciiAlpha(c); }
inline bool isHan(char32_t c) {
    return (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF) || (c >= 0x20000 && c <= 0x2A6DF) ||
           (c >= 0xF900 && c <= 0xFAFF);
}
/** wide characters that are written without spaces between them (CJK, kana, hangul, CJK punctuation) */
inline bool isCjkLike(char32_t c) {
    return isHan(c) || (c >= 0x3000 && c <= 0x30FF) || (c >= 0xFF00 && c <= 0xFFEF) || (c >= 0xAC00 && c <= 0xD7AF);
}
inline bool isSpace(char32_t c) { return c == U' ' || c == U'\t' || c == 0x3000 || c == 0xA0; }
/** sentence-level punctuation that ends a value (after normalization: ASCII forms) */
inline bool isBreakPunct(char32_t c) {
    return c == U',' || c == U'.' || c == U';' || c == U'!' || c == U'?' || c == U'\n' || c == 0x3002 /*。*/ ||
           c == 0x3001 /*、*/ || c == 0x2026 /*…*/;
}

/**
 * Normalization for matching, same length as the input so indices stay valid: full-width ASCII
 * and the ideographic space to ASCII, the various dots and dashes to one form each, and inside
 * digit runs the letters OCR confuses with digits (O o -> 0, I l | -> 1).
 */
std::u32string normalizeForMatch(const std::u32string& s);

/** typical advance of a character in em (CJK 1; Latin by letter class: "il.:" narrow, "mw@" wide) */
float advanceEm(char32_t c);

}  // namespace oc
