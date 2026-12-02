// What to mask in recognized text. Works on one normalized text (a paragraph or a line) and
// returns character spans. Rules, in order of trust:
//  - formats with a check: ID cards (region + birth date + GB 11643 check digit), bank cards
//    (Luhn), mobile numbers (number blocks), with a one-character repair from the recognizer's
//    runner-up when a check fails on an uncertain character;
//  - an explicit label overrides a failed check ("身份证：…", "卡号…"), no label never does;
//  - values after labels (account, name, address, password), label grammar tolerant of prefixes,
//    remarks in brackets and "是 / 为" ("我微信号是 …", "订单号码(…)：…", "门禁密码 …");
//  - names next to a phone or ID number, before an honorific, or in "找…签收";
//  - addresses by their structure (division + road / building + number), verification codes
//    near their hint, e-mail, plates, IP / MAC, and the user's own words.
// Digit runs are segmented (a phone and an ID glued together by OCR dropping the space are two
// tokens), already-masked values ("138****9900") are left alone.
#pragma once

#include "common.h"

namespace oc {

enum Kind : int {
    K_PHONE = 0, K_LANDLINE, K_ID, K_BANK, K_EMAIL, K_PLATE, K_IP, K_CODE, K_NAME, K_ADDRESS, K_ACCOUNT, K_SECRET,
    K_KEYWORD, K_QR, K_MANUAL,
};
const char* kindName(int k);

struct Span {
    int s = 0, e = 0;  // [s, e) in the text
    int kind = K_PHONE;
    int strength = 1;  // 1 weak .. 3 verified
    bool digitsOnly() const { return kind == K_PHONE || kind == K_LANDLINE || kind == K_ID || kind == K_BANK || kind == K_CODE; }
};

/** recognizer details per character of the text (empty: unknown, all certain) */
struct CharInfo {
    float conf = 1.f;
    char32_t alt = 0;
};

struct PiiOptions {
    std::vector<std::u32string> keywords;  // the user's own words, always masked
    bool orderNumbers = true;              // 订单号 / 运单号 / 交易号 …
    bool colloquialNames = true;           // "找苏晴签收", "王先生"
};

/** @param t normalized text (normalizeForMatch) */
std::vector<Span> findPii(const std::u32string& t, const std::vector<CharInfo>& info, const PiiOptions& o);

/**
 * A label at the very end of [t] whose value is elsewhere (next paragraph): returns the kind of
 * value expected (K_ADDRESS, K_NAME, K_ACCOUNT, K_SECRET, K_CODE) or -1.
 */
int trailingLabel(const std::u32string& t);
/** the value of kind [kind] at the start of [t] (after leading spaces), as a span; e <= s if none */
Span leadingValue(const std::u32string& t, int kind);

/**
 * The start of [t] when it looks like the rest of something cut off above it (a wrapped line whose
 * first part is hidden under a bar or scrolled away): a long digit run, or the numbered tail of an
 * address. e <= s if nothing.
 */
Span leadingFragment(const std::u32string& t);

// checks, exposed for tests
bool luhn(const std::u32string& digits);
bool idChecksum(const std::u32string& id18);
bool idDateOk(const std::u32string& id18);
bool idRegionOk(const std::u32string& id);

}  // namespace oc
