// Host test tool for the translation engine (the code that ships in libmtcore.so).
//
//   mt_cli --unit                     self-tests of the helpers (no model)
//   mt_cli -m model.gguf [options]    translate stdin, one request per line, one JSON line out each
//
// Input lines: "target|source|text" (source may be empty). Prefixes:
//   "!cancel MS target|source|text"   cancel from another thread after MS milliseconds
//   "!precancel target|source|text"   cancel the request before it starts (the cancel came first)
//   "!stalecancel target|source|text" cancel the previous request's id first (must not stop this one)
//   "!pin CPUS target|source|text"    restrict the calling thread to CPUS ("0" or "0,1") first, as a
//                                     cpuset change would (the engine must fit its threads to them)
//   "!unpin target|source|text"       give the calling thread back all the cores it had at start
//   "!timeout MS target|source|text"  request timeout of MS milliseconds
//   "!ctx CONTEXT>>target|source|text" background sentences for the request
//   "!clear"                          drop the KV cache
// Options: -t threads, --ctx n_ctx, --greedy, --no-warmup, --partial (print partial updates)
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <iostream>
#include <sched.h>
#include <string>
#include <thread>

#include "mt_engine.h"

namespace {

std::string json_str(const std::string& s) {
    std::string o = "\"";
    for (unsigned char c : s) {
        switch (c) {
            case '"': o += "\\\""; break;
            case '\\': o += "\\\\"; break;
            case '\n': o += "\\n"; break;
            case '\r': o += "\\r"; break;
            case '\t': o += "\\t"; break;
            default:
                if (c < 0x20) {
                    char b[8];
                    snprintf(b, sizeof b, "\\u%04x", c);
                    o += b;
                } else {
                    o += (char)c;
                }
        }
    }
    return o + "\"";
}

const char* status_name(mt::Status s) {
    switch (s) {
        case mt::Status::ok: return "ok";
        case mt::Status::cancelled: return "cancelled";
        case mt::Status::timeout: return "timeout";
        case mt::Status::too_long: return "too_long";
        default: return "error";
    }
}

int failures = 0;
#define CHECK(cond)                                                    \
    do {                                                               \
        if (!(cond)) {                                                 \
            fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
            failures++;                                                \
        }                                                              \
    } while (0)

int unit() {
    using mt::loop_cut;
    using mt::utf8_complete_prefix;
    using mt::utf8_sanitize;
    // "你" = E4 BD A0, "😀" = F0 9F 98 80
    CHECK(utf8_complete_prefix("") == 0);
    CHECK(utf8_complete_prefix("abc") == 3);
    CHECK(utf8_complete_prefix("a\xE4\xBD\xA0") == 4);
    CHECK(utf8_complete_prefix("a\xE4\xBD") == 1);
    CHECK(utf8_complete_prefix("a\xE4") == 1);
    CHECK(utf8_complete_prefix("\xF0\x9F\x98") == 0);
    CHECK(utf8_complete_prefix("\xF0\x9F\x98\x80") == 4);
    CHECK(utf8_sanitize("ok \xE4\xBD\xA0") == "ok \xE4\xBD\xA0");
    CHECK(utf8_sanitize("a\xFF" "b") == "a\xEF\xBF\xBD" "b");
    CHECK(utf8_sanitize("\xC0\x80") == "\xEF\xBF\xBD\xEF\xBF\xBD");        // overlong
    CHECK(utf8_sanitize("\xED\xA0\x80") == "\xEF\xBF\xBD\xEF\xBF\xBD\xEF\xBF\xBD");  // surrogate
    CHECK(utf8_sanitize("\xE4\xBD") == "\xEF\xBF\xBD\xEF\xBF\xBD");

    std::vector<int32_t> v = {1, 2, 3, 4, 5};
    CHECK(loop_cut(v, 0) == 0);
    std::vector<int32_t> a = {9, 8, 7, 1, 2, 3, 1, 2, 3, 1, 2, 3, 1, 2, 3, 1, 2, 3};  // period 3, 5 reps
    CHECK(loop_cut(a, 0) == 12);
    CHECK(loop_cut(a, 100) == 0);  // below min_len: no cut
    std::vector<int32_t> b = {5, 7, 7, 7, 7};  // "haha"-like short repeat: kept
    CHECK(loop_cut(b, 0) == 0);
    std::vector<int32_t> c(20, 7);
    c[0] = 1;
    CHECK(loop_cut(c, 0) == 18);
    std::vector<int32_t> d;
    for (int r = 0; r < 3; r++)
        for (int k = 0; k < 12; k++) d.push_back(100 + k);
    CHECK(loop_cut(d, 0) == 24);

    mt::Request r;
    r.text = "你好";
    r.target = "en";
    r.source = "zh";
    CHECK(mt::Engine::build_prompt(r) == "将以下文本翻译为英语，注意只需要输出翻译后的结果，不要额外解释：\n\n你好");
    r.text = "Hello";
    r.target = "zh";
    r.source = "en";
    CHECK(mt::Engine::build_prompt(r) == "将以下文本翻译为中文，注意只需要输出翻译后的结果，不要额外解释：\n\nHello");
    r.text = "こんにちは";
    r.target = "en";
    r.source = "ja";
    CHECK(mt::Engine::build_prompt(r) ==
          "Translate the following text into English. Note that you should only output the translated result "
          "without any additional explanation:\n\nこんにちは");
    r.source = "";
    r.target = "zh-TR";
    CHECK(mt::Engine::build_prompt(r).rfind("将以下文本翻译为繁体中文", 0) == 0);
    r.target = "ko";
    r.source = "zh";
    r.context = "上一句。";
    r.text = "这一句。";
    CHECK(mt::Engine::build_prompt(r) ==
          "【背景信息】\n上一句。\n\n请结合背景信息将以下文本翻译为韩语。\n\n【待翻译文本】\n这一句。");

    auto cpus = mt::Engine::pick_cpus(4);
    CHECK(!cpus.empty() && cpus.size() <= 4);

    if (failures) fprintf(stderr, "%d failure(s)\n", failures);
    else printf("unit tests passed\n");
    return failures ? 1 : 0;
}

bool split3(const std::string& s, std::string& a, std::string& b, std::string& c) {
    size_t p = s.find('|');
    if (p == std::string::npos) return false;
    size_t q = s.find('|', p + 1);
    if (q == std::string::npos) return false;
    a = s.substr(0, p);
    b = s.substr(p + 1, q - p - 1);
    c = s.substr(q + 1);
    return true;
}

}  // namespace

int main(int argc, char** argv) {
    std::string model;
    mt::Config cfg;
    bool greedy = false, show_partial = false, verbose = false;
    for (int i = 1; i < argc; i++) {
        std::string a = argv[i];
        auto next = [&]() -> std::string { return i + 1 < argc ? argv[++i] : ""; };
        if (a == "--unit") return unit();
        else if (a == "-m") model = next();
        else if (a == "-t") cfg.n_threads = std::stoi(next());
        else if (a == "--ctx") cfg.n_ctx = std::stoi(next());
        else if (a == "--greedy") greedy = true;
        else if (a == "--no-warmup") cfg.warmup = false;
        else if (a == "--partial") show_partial = true;
        else if (a == "-v") verbose = true;
        else {
            fprintf(stderr, "unknown option %s\n", a.c_str());
            return 2;
        }
    }
    if (model.empty()) {
        fprintf(stderr, "usage: mt_cli --unit | -m model.gguf [-t N] [--ctx N] [--greedy] [--no-warmup] [--partial]\n");
        return 2;
    }
    mt::set_log_sink([verbose](int level, const char* text) {
        if (verbose || level >= 4) fputs(text, stderr);
    });
    cfg.nice = 0;
    cpu_set_t start_cpus;
    CPU_ZERO(&start_cpus);
    sched_getaffinity(0, sizeof(start_cpus), &start_cpus);
    mt::Engine eng(cfg);
    auto t0 = std::chrono::steady_clock::now();
    if (!eng.load(model)) {
        printf("{\"load\":\"error\",\"error\":%s}\n", json_str(eng.error()).c_str());
        return 1;
    }
    double load_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
    printf("{\"load\":\"ok\",\"ms\":%.0f,\"engine\":%s}\n", load_ms, json_str(eng.describe()).c_str());
    fflush(stdout);

    std::string line;
    uint64_t next_id = 1;
    while (std::getline(std::cin, line)) {
        if (line.empty()) continue;
        if (line == "!clear") {
            eng.clear_cache();
            continue;
        }
        int cancel_ms = -1, timeout_ms = 15000;
        bool precancel = false, stalecancel = false;
        if (line.rfind("!pin ", 0) == 0) {
            size_t sp = line.find(' ', 5);
            std::string list = line.substr(5, sp - 5);
            cpu_set_t set;
            CPU_ZERO(&set);
            for (size_t i = 0; i < list.size();) {
                size_t j = list.find(',', i);
                if (j == std::string::npos) j = list.size();
                CPU_SET(std::stoi(list.substr(i, j - i)), &set);
                i = j + 1;
            }
            sched_setaffinity(0, sizeof(set), &set);
            line = line.substr(sp + 1);
        } else if (line.rfind("!unpin ", 0) == 0) {
            sched_setaffinity(0, sizeof(start_cpus), &start_cpus);
            line = line.substr(7);
        }
        if (line.rfind("!precancel ", 0) == 0 || line.rfind("!stalecancel ", 0) == 0) {
            (line[1] == 'p' ? precancel : stalecancel) = true;
            line = line.substr(line.find(' ') + 1);
        }
        std::string context;
        if (line.rfind("!cancel ", 0) == 0 || line.rfind("!timeout ", 0) == 0) {
            bool is_cancel = line[1] == 'c';
            size_t sp = line.find(' ');
            size_t sp2 = line.find(' ', sp + 1);
            int ms = std::stoi(line.substr(sp + 1, sp2 - sp - 1));
            (is_cancel ? cancel_ms : timeout_ms) = ms;
            line = line.substr(sp2 + 1);
        }
        if (line.rfind("!ctx ", 0) == 0) {
            size_t e = line.find(">>");
            if (e == std::string::npos) continue;
            context = line.substr(5, e - 5);
            line = line.substr(e + 2);
        }
        mt::Request req;
        if (!split3(line, req.target, req.source, req.text)) {
            fprintf(stderr, "bad line: %s\n", line.c_str());
            continue;
        }
        req.context = context;
        req.greedy = greedy;
        req.timeout_ms = timeout_ms;
        req.id = next_id++;
        if (precancel) eng.cancel(req.id);
        if (stalecancel) eng.cancel(req.id - 1);
        std::thread canceller;
        std::atomic<bool> done{false};
        if (cancel_ms >= 0) {
            canceller = std::thread([&] {
                auto until = std::chrono::steady_clock::now() + std::chrono::milliseconds(cancel_ms);
                while (!done.load() && std::chrono::steady_clock::now() < until)
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                if (!done.load()) eng.cancel(req.id);
            });
        }
        int partials = 0;
        mt::PartialFn pf = [&](const std::string& s) {
            partials++;
            if (show_partial) fprintf(stderr, "  ... %s\n", s.c_str());
        };
        auto t1 = std::chrono::steady_clock::now();
        mt::Result r = eng.translate(req, pf, 100);
        double wall = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t1).count();
        done = true;
        if (canceller.joinable()) canceller.join();
        double tps = r.gen_ms > 0 ? r.gen_tokens * 1000.0 / r.gen_ms : 0;
        printf("{\"status\":\"%s\",\"target\":%s,\"source\":%s,\"in\":%s,\"out\":%s,\"error\":%s,"
               "\"prompt_tokens\":%d,\"reused\":%d,\"gen\":%d,\"eos\":%s,\"loop\":%s,\"partials\":%d,"
               "\"prompt_ms\":%.0f,\"gen_ms\":%.0f,\"wall_ms\":%.0f,\"tok_s\":%.1f,\"threads\":%d}\n",
               status_name(r.status), json_str(req.target).c_str(), json_str(req.source).c_str(),
               json_str(req.text).c_str(), json_str(r.text).c_str(), json_str(r.error).c_str(), r.prompt_tokens,
               r.reused_tokens, r.gen_tokens, r.stopped_by_eos ? "true" : "false", r.loop_cut ? "true" : "false",
               partials, r.prompt_ms, r.gen_ms, wall, tps, r.threads);
        fflush(stdout);
    }
    return 0;
}
