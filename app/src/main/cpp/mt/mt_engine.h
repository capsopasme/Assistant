// Offline translation engine: Hy-MT3 (HunYuan dense) GGUF on llama.cpp, CPU only.
//
// One engine = one model + one context, used by one thread at a time (the :translate process runs
// every request on a single worker thread). cancel() is the only call that may come from another
// thread. Nothing here writes to disk.
#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <string>
#include <vector>

struct llama_model;
struct llama_context;
struct llama_vocab;
struct llama_sampler;
struct ggml_threadpool;

namespace mt {

struct Config {
    int n_threads = 4;          // compute threads (the caller's thread is one of them)
    std::vector<int> cpus;      // allowed cores; empty = the mid cluster, see pick_cpus()
    int n_ctx = 1024;           // tokens of KV cache (prompt + translation); Hy-MT3 needs ~32 KB each
    int n_batch = 256;          // prompt tokens per decode call
    int nice = 4;               // nice of the compute threads (0 = unchanged); never the background cgroup
    bool warmup = true;         // touch every weight page once at load, so the first request is not slow
};

struct Request {
    std::string text;           // source text (UTF-8)
    std::string target;         // target language code: zh en ja ko yue zh-Hant ...
    std::string source;         // source language code if known ("" = unknown)
    std::string context;        // previous sentences as background ("" = none)
    bool greedy = false;        // greedy decoding instead of the recommended sampling
    int timeout_ms = 15000;     // whole request, prompt included (0 = none)
    int max_tokens = 0;         // 0 = from the source length
};

enum class Status { ok = 0, cancelled = 1, timeout = 2, error = 3, too_long = 4 };

struct Result {
    Status status = Status::error;
    std::string text;           // the translation (valid UTF-8)
    std::string error;
    int prompt_tokens = 0;
    int reused_tokens = 0;      // prompt tokens served from the KV cache of the previous request
    int gen_tokens = 0;
    bool stopped_by_eos = false;
    bool loop_cut = false;      // a repetition loop was detected and cut
    double prompt_ms = 0;
    double gen_ms = 0;
};

// Called with the translation so far (whole text, valid UTF-8), at most every partial_interval_ms.
using PartialFn = std::function<void(const std::string&)>;

class Engine {
public:
    explicit Engine(Config cfg);
    ~Engine();
    Engine(const Engine&) = delete;
    Engine& operator=(const Engine&) = delete;

    // Loads the model (mmap, no repacking: the weights stay in the page cache, not in anonymous memory).
    // Cancellable with cancel(). Returns false with error() set.
    bool load(const std::string& path);
    bool loaded() const { return ctx_ != nullptr; }
    const std::string& error() const { return error_; }

    Result translate(const Request& req, const PartialFn& partial = nullptr, int partial_interval_ms = 150);

    // From any thread: aborts the running load / translation as soon as possible.
    void cancel() { cancel_.store(true, std::memory_order_relaxed); }

    // Drops the cached prompt (KV cache); the next request evaluates its prompt from scratch.
    void clear_cache();

    // Builds the Hy-MT3 user message for a request (official prompt templates).
    static std::string build_prompt(const Request& req);
    // Display name of a language in the prompt's language.
    static std::string lang_name(const std::string& code, bool chinese_prompt);

    // Cores to use: the cores with the most common non-top max frequency (on SM8550 the
    // A715/A710 "mid" cluster cpu3-6), intersected with the cores this process may run on.
    static std::vector<int> pick_cpus(int n_threads);

    const Config& config() const { return cfg_; }
    std::string describe() const;

private:
    bool tokenize_special(const char* text, int& out);
    std::vector<int32_t> tokenize_text(const std::string& text);
    std::vector<int32_t> build_tokens(const std::string& user);
    bool decode(int32_t* tokens, int n);
    bool aborted() const;
    void pause_threads();

    static bool abort_cb(void* data);

    Config cfg_;
    llama_model* model_ = nullptr;
    llama_context* ctx_ = nullptr;
    const llama_vocab* vocab_ = nullptr;
    llama_sampler* sampler_ = nullptr;
    llama_sampler* greedy_ = nullptr;
    ggml_threadpool* pool_ = nullptr;

    int32_t tok_bos_ = -1, tok_user_ = -1, tok_assistant_ = -1, tok_stop_ = -1;
    std::vector<int32_t> cached_;   // tokens whose K/V are in the cache, in order (sequence 0)

    std::atomic<bool> cancel_{false};
    int64_t deadline_ns_ = 0;       // steady clock; 0 = none
    std::string error_;
};

// llama.cpp / ggml log messages (level: ggml_log_level). Set once, before the first Engine.
using LogSink = std::function<void(int level, const char* text)>;
void set_log_sink(LogSink sink);

// --- helpers shared with the tests -----------------------------------------------------------

// Length of the longest prefix of s that ends on a UTF-8 character boundary (drops a trailing
// incomplete sequence, keeps everything else).
size_t utf8_complete_prefix(const std::string& s);
// Replaces invalid UTF-8 with U+FFFD.
std::string utf8_sanitize(const std::string& s);
// If the tail of toks is the same n-gram repeated (a decoding loop), returns how many tokens to
// drop so that one copy remains; 0 if no loop. min_len: no cut below this length.
int loop_cut(const std::vector<int32_t>& toks, int min_len);

}  // namespace mt
