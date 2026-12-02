// Minimal JSON writer and reader (objects, arrays, strings, numbers, booleans) for configuration
// passed in from Kotlin / the test tool and for results going out. No dependencies.
#pragma once

#include <cctype>
#include <cstdio>
#include <cstdlib>
#include <map>
#include <memory>
#include <string>
#include <vector>

namespace oc {

class Json {
public:
    Json& beginObject() { sep(); out_ += '{'; first_.push_back(true); return *this; }
    Json& endObject() { out_ += '}'; first_.pop_back(); return *this; }
    Json& beginArray() { sep(); out_ += '['; first_.push_back(true); return *this; }
    Json& endArray() { out_ += ']'; first_.pop_back(); return *this; }
    Json& key(const char* k) { sep(); quote(k); out_ += ':'; afterKey_ = true; return *this; }
    Json& str(const std::string& s) { sep(); quote(s); return *this; }
    Json& num(double v) {
        sep();
        char b[32];
        if (v == (long long)v && v < 1e15 && v > -1e15) std::snprintf(b, sizeof b, "%lld", (long long)v);
        else std::snprintf(b, sizeof b, "%.4f", v);
        out_ += b;
        return *this;
    }
    Json& boolean(bool v) { sep(); out_ += v ? "true" : "false"; return *this; }
    const std::string& str() const { return out_; }

private:
    void sep() {
        if (afterKey_) { afterKey_ = false; return; }
        if (!first_.empty()) {
            if (!first_.back()) out_ += ',';
            first_.back() = false;
        }
    }
    void quote(const std::string& s) {
        out_ += '"';
        for (unsigned char c : s) {
            switch (c) {
                case '"': out_ += "\\\""; break;
                case '\\': out_ += "\\\\"; break;
                case '\n': out_ += "\\n"; break;
                case '\r': out_ += "\\r"; break;
                case '\t': out_ += "\\t"; break;
                default:
                    if (c < 0x20) { char b[8]; std::snprintf(b, sizeof b, "\\u%04x", c); out_ += b; }
                    else out_ += (char)c;
            }
        }
        out_ += '"';
    }
    std::string out_;
    std::vector<bool> first_;
    bool afterKey_ = false;
};

/** A parsed JSON value. */
struct JVal {
    enum Type { Null, Bool, Num, Str, Arr, Obj } type = Null;
    bool b = false;
    double n = 0;
    std::string s;
    std::vector<JVal> a;
    std::map<std::string, JVal> o;

    const JVal* get(const std::string& k) const {
        if (type != Obj) return nullptr;
        auto it = o.find(k);
        return it == o.end() ? nullptr : &it->second;
    }
    double numOr(const std::string& k, double d) const { auto v = get(k); return v && v->type == Num ? v->n : d; }
    bool boolOr(const std::string& k, bool d) const { auto v = get(k); return v && v->type == Bool ? v->b : d; }
    std::string strOr(const std::string& k, const std::string& d) const { auto v = get(k); return v && v->type == Str ? v->s : d; }

    static JVal parse(const std::string& text) {
        size_t i = 0;
        JVal v;
        if (!parseValue(text, i, v, 0)) return JVal{};
        return v;
    }

private:
    static void ws(const std::string& t, size_t& i) { while (i < t.size() && (t[i] == ' ' || t[i] == '\n' || t[i] == '\r' || t[i] == '\t')) i++; }
    static bool parseString(const std::string& t, size_t& i, std::string& out) {
        if (i >= t.size() || t[i] != '"') return false;
        i++;
        while (i < t.size() && t[i] != '"') {
            char c = t[i++];
            if (c != '\\') { out += c; continue; }
            if (i >= t.size()) return false;
            char e = t[i++];
            switch (e) {
                case 'n': out += '\n'; break;
                case 't': out += '\t'; break;
                case 'r': out += '\r'; break;
                case 'b': out += '\b'; break;
                case 'f': out += '\f'; break;
                case 'u': {
                    if (i + 4 > t.size()) return false;
                    unsigned cp = (unsigned)std::stoul(t.substr(i, 4), nullptr, 16);
                    i += 4;
                    if (cp >= 0xD800 && cp <= 0xDBFF && i + 6 <= t.size() && t[i] == '\\' && t[i + 1] == 'u') {
                        unsigned lo = (unsigned)std::stoul(t.substr(i + 2, 4), nullptr, 16);
                        i += 6;
                        cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                    }
                    // UTF-8 encode
                    if (cp < 0x80) out += (char)cp;
                    else if (cp < 0x800) { out += (char)(0xC0 | (cp >> 6)); out += (char)(0x80 | (cp & 0x3F)); }
                    else if (cp < 0x10000) { out += (char)(0xE0 | (cp >> 12)); out += (char)(0x80 | ((cp >> 6) & 0x3F)); out += (char)(0x80 | (cp & 0x3F)); }
                    else { out += (char)(0xF0 | (cp >> 18)); out += (char)(0x80 | ((cp >> 12) & 0x3F)); out += (char)(0x80 | ((cp >> 6) & 0x3F)); out += (char)(0x80 | (cp & 0x3F)); }
                    break;
                }
                default: out += e;
            }
        }
        if (i >= t.size()) return false;
        i++;
        return true;
    }
    static bool parseValue(const std::string& t, size_t& i, JVal& v, int depth) {
        if (depth > 64) return false;
        ws(t, i);
        if (i >= t.size()) return false;
        char c = t[i];
        if (c == '{') {
            v.type = Obj;
            i++;
            ws(t, i);
            if (i < t.size() && t[i] == '}') { i++; return true; }
            while (true) {
                ws(t, i);
                std::string k;
                if (!parseString(t, i, k)) return false;
                ws(t, i);
                if (i >= t.size() || t[i] != ':') return false;
                i++;
                JVal child;
                if (!parseValue(t, i, child, depth + 1)) return false;
                v.o[k] = std::move(child);
                ws(t, i);
                if (i < t.size() && t[i] == ',') { i++; continue; }
                if (i < t.size() && t[i] == '}') { i++; return true; }
                return false;
            }
        }
        if (c == '[') {
            v.type = Arr;
            i++;
            ws(t, i);
            if (i < t.size() && t[i] == ']') { i++; return true; }
            while (true) {
                JVal child;
                if (!parseValue(t, i, child, depth + 1)) return false;
                v.a.push_back(std::move(child));
                ws(t, i);
                if (i < t.size() && t[i] == ',') { i++; continue; }
                if (i < t.size() && t[i] == ']') { i++; return true; }
                return false;
            }
        }
        if (c == '"') { v.type = Str; return parseString(t, i, v.s); }
        if (t.compare(i, 4, "true") == 0) { v.type = Bool; v.b = true; i += 4; return true; }
        if (t.compare(i, 5, "false") == 0) { v.type = Bool; v.b = false; i += 5; return true; }
        if (t.compare(i, 4, "null") == 0) { v.type = Null; i += 4; return true; }
        size_t j = i;
        while (j < t.size() && (std::isdigit((unsigned char)t[j]) || t[j] == '-' || t[j] == '+' || t[j] == '.' || t[j] == 'e' || t[j] == 'E')) j++;
        if (j == i) return false;
        v.type = Num;
        v.n = std::strtod(t.substr(i, j - i).c_str(), nullptr);
        i = j;
        return true;
    }
};

}  // namespace oc
