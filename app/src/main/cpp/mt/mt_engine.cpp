#include "mt_engine.h"

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <map>
#include <mutex>
#include <sched.h>
#include <sys/resource.h>
#include <unistd.h>

#include "ggml-cpu.h"
#include "llama.h"

// llama_decode / llama_batch_get_one are marked deprecated in favour of the llama_batch_ext API,
// which this pinned version still treats as experimental; the classic calls are kept on purpose.
#pragma GCC diagnostic ignored "-Wdeprecated-declarations"

namespace mt {

namespace {

int64_t now_ns() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
               std::chrono::steady_clock::now().time_since_epoch())
        .count();
}

double ms_since(int64_t t0) { return (now_ns() - t0) / 1e6; }

// The special tokens of the Hy dense chat template (fullwidth bars U+FF5C, U+2581 for spaces), as
// in the official chat_template.jinja / LLaMA-Factory "hy_dense_1_8b" template:
//   <｜hy_begin▁of▁sentence｜><｜hy_User｜>{user}<｜hy_Assistant｜>{answer}<｜hy_place▁holder▁no▁2｜>
// The GGUF's embedded template is not used: llama.cpp's C-API template detection takes it for
// HunyuanVL (it looks for hy_Assistant + hy_begin▁of▁sentence) and puts the user text in the wrong place.
const char* const kBos = "<\xEF\xBD\x9Chy_begin\xE2\x96\x81of\xE2\x96\x81sentence\xEF\xBD\x9C>";
const char* const kUser = "<\xEF\xBD\x9Chy_User\xEF\xBD\x9C>";
const char* const kAssistant = "<\xEF\xBD\x9Chy_Assistant\xEF\xBD\x9C>";
const char* const kStop = "<\xEF\xBD\x9Chy_place\xE2\x96\x81holder\xE2\x96\x81no\xE2\x96\x81" "2\xEF\xBD\x9C>";

// Recommended sampling of Hy-MT3 1.8B / 7B: temperature 0.7, top_p 0.6, top_k 20,
// repetition_penalty 1.05, applied as transformers / vLLM do (the model card's reference):
//   - the repetition penalty covers every token of the sequence, the prompt included (HF penalises
//     all of input_ids), so the prompt tokens are fed to the sampler before generating;
//   - temperature comes before top_p: the nucleus is taken from the sharpened distribution.
// top_k runs first so the penalty only scans 20 candidates (llama.cpp's penalty sampler walks the
// whole candidate list); the penalty only ever lowers a logit by 5 %, so a token outside the top 20
// could only enter if 20 better ones were all pushed below it: the same tokens as penalising first.
// Greedy decoding keeps the penalty too, as transformers does with do_sample=False.
constexpr int kTopK = 20;
constexpr float kTopP = 0.6f;
constexpr float kTemp = 0.7f;
constexpr float kRepeat = 1.05f;
constexpr uint32_t kSeed = 0x6d74u;  // fixed: the same input gives the same output

struct Lang {
    const char* code;
    const char* zh;
    const char* en;
};

// The Hy-MT2 set (still the strongest pairs of Hy-MT3) plus the dialects; names as in the model card.
const Lang kLangs[] = {
    {"zh", "中文", "Chinese"},
    {"en", "英语", "English"},
    {"ja", "日语", "Japanese"},
    {"ko", "韩语", "Korean"},
    {"yue", "粤语", "Cantonese"},
    {"zh-Hant", "繁体中文", "Traditional Chinese"},
    {"fr", "法语", "French"},
    {"de", "德语", "German"},
    {"es", "西班牙语", "Spanish"},
    {"pt", "葡萄牙语", "Portuguese"},
    {"it", "意大利语", "Italian"},
    {"ru", "俄语", "Russian"},
    {"ar", "阿拉伯语", "Arabic"},
    {"th", "泰语", "Thai"},
    {"vi", "越南语", "Vietnamese"},
    {"id", "印尼语", "Indonesian"},
    {"ms", "马来语", "Malay"},
    {"tl", "菲律宾语", "Filipino"},
    {"tr", "土耳其语", "Turkish"},
    {"hi", "印地语", "Hindi"},
    {"pl", "波兰语", "Polish"},
    {"cs", "捷克语", "Czech"},
    {"nl", "荷兰语", "Dutch"},
    {"uk", "乌克兰语", "Ukrainian"},
    {"he", "希伯来语", "Hebrew"},
    {"fa", "波斯语", "Persian"},
    {"km", "高棉语", "Khmer"},
    {"my", "缅甸语", "Burmese"},
    {"bn", "孟加拉语", "Bengali"},
    {"ta", "泰米尔语", "Tamil"},
    {"te", "泰卢固语", "Telugu"},
    {"mr", "马拉地语", "Marathi"},
    {"gu", "古吉拉特语", "Gujarati"},
    {"ur", "乌尔都语", "Urdu"},
    {"el", "希腊语", "Greek"},
    {"ro", "罗马尼亚语", "Romanian"},
    {"hu", "匈牙利语", "Hungarian"},
};

const Lang* find_lang(const std::string& code) {
    std::string c = code;
    if (c == "zh-TR" || c == "zh-TW" || c == "zh-HK") c = "zh-Hant";
    if (c == "zh-CN" || c == "zh-Hans") c = "zh";
    for (const auto& l : kLangs)
        if (c == l.code) return &l;
    return nullptr;
}

bool is_chinese(const std::string& code) {
    return code.rfind("zh", 0) == 0 || code == "yue";
}

// ---- logging: llama.cpp / ggml messages go to a sink set by the JNI layer (logcat) or the CLI ----
std::mutex g_log_mu;
LogSink g_log_sink;
std::string g_last_error;

void log_cb(ggml_log_level level, const char* text, void*) {
    if (!text) return;
    std::lock_guard<std::mutex> lk(g_log_mu);
    if (level == GGML_LOG_LEVEL_ERROR || level == GGML_LOG_LEVEL_WARN) {
        std::string t = text;
        while (!t.empty() && (t.back() == '\n' || t.back() == '\r')) t.pop_back();
        if (!t.empty()) g_last_error = t;
    }
    if (g_log_sink) g_log_sink(static_cast<int>(level), text);
}

}  // namespace

void set_log_sink(LogSink sink) {
    std::lock_guard<std::mutex> lk(g_log_mu);
    g_log_sink = std::move(sink);
}

static std::string take_last_log_error() {
    std::lock_guard<std::mutex> lk(g_log_mu);
    std::string e;
    e.swap(g_last_error);
    return e;
}

// ---------------------------------------------------------------------------------------------

Engine::Engine(Config cfg) : cfg_(std::move(cfg)) {
    static std::once_flag once;
    std::call_once(once, [] {
        llama_log_set(log_cb, nullptr);
        llama_backend_init();
    });
}

Engine::~Engine() {
    if (sampler_) llama_sampler_free(sampler_);
    if (greedy_) llama_sampler_free(greedy_);
    if (ctx_) llama_free(ctx_);
    if (pool_) ggml_threadpool_free(pool_);
    if (model_) llama_model_free(model_);
}

std::vector<int> Engine::pick_cpus(int n_threads) {
    const int n = std::max(1, (int)sysconf(_SC_NPROCESSORS_CONF));
    std::map<long, std::vector<int>> by_freq;  // max frequency -> cores (topology, not affinity)
    for (int i = 0; i < n && i < CPU_SETSIZE; i++) {
        long f = 0;
        std::ifstream in("/sys/devices/system/cpu/cpu" + std::to_string(i) + "/cpufreq/cpuinfo_max_freq");
        if (in) in >> f;
        // a core taken offline (thermal / core control) may have no readable cpufreq: leave just
        // that one out, the topology of the others still holds
        if (f > 0) by_freq[f].push_back(i);
    }
    if (by_freq.size() <= 1) {
        // one cluster, or no cpufreq (host / container): the first cores this process may use
        cpu_set_t allowed;
        CPU_ZERO(&allowed);
        const bool have_allowed = sched_getaffinity(0, sizeof(allowed), &allowed) == 0;
        std::vector<int> all;
        for (int i = 0; i < n && i < CPU_SETSIZE && (int)all.size() < n_threads; i++)
            if (!have_allowed || CPU_ISSET(i, &allowed)) all.push_back(i);
        return all;
    }
    std::vector<int> all;
    for (auto& [f, v] : by_freq) all.insert(all.end(), v.begin(), v.end());
    std::sort(all.begin(), all.end());
    // drop the slowest cluster (efficiency cores) and a small top cluster (the prime core: it
    // burns the most power per token and is where foreground UI work goes); pick the largest
    // cluster of the rest, highest frequency on ties
    std::vector<std::pair<long, std::vector<int>>> groups(by_freq.begin(), by_freq.end());
    groups.erase(groups.begin());
    if (groups.size() > 1 && groups.back().second.size() <= 2) groups.pop_back();
    const std::vector<int>* best = nullptr;
    for (auto& g : groups)
        if (!best || g.second.size() >= best->size()) best = &g.second;
    std::vector<int> out = best ? *best : all;
    // more threads than cores in the cluster: borrow the next faster cores
    if ((int)out.size() < n_threads) {
        for (auto it = by_freq.rbegin(); it != by_freq.rend() && (int)out.size() < n_threads; ++it)
            for (int c : it->second)
                if (std::find(out.begin(), out.end(), c) == out.end() && (int)out.size() < n_threads)
                    out.push_back(c);
    }
    std::sort(out.begin(), out.end());
    return out;
}

bool Engine::abort_cb(void* data) {
    return static_cast<Engine*>(data)->aborted();
}

bool Engine::aborted() const {
    if (abort_.load(std::memory_order_relaxed)) return true;
    if (cur_id_ != 0 && cancel_id_.load(std::memory_order_relaxed) == cur_id_) return true;
    return deadline_ns_ != 0 && now_ns() > deadline_ns_;
}

bool Engine::load(const std::string& path) {
    error_.clear();
    take_last_log_error();
    if (model_) {
        error_ = "already loaded";
        return false;
    }

    // compute threads inherit the nice value of the thread that creates them (this one, which also
    // runs every request: PRIO_PROCESS with pid 0 is this thread on Linux)
    if (cfg_.nice != 0) setpriority(PRIO_PROCESS, 0, cfg_.nice);

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    mp.load_mode = LLAMA_LOAD_MODE_MMAP;  // weights stay file-backed (page cache), never anonymous
    mp.use_extra_bufts = false;           // no CPU repacking: it would copy the weights into RAM
    mp.check_tensors = false;
    mp.progress_callback = [](float, void* d) { return !static_cast<Engine*>(d)->abort_.load(); };
    mp.progress_callback_user_data = this;
    model_ = llama_model_load_from_file(path.c_str(), mp);
    if (!model_) {
        error_ = abort_.load() ? "cancelled" : "cannot load model: " + take_last_log_error();
        return false;
    }
    vocab_ = llama_model_get_vocab(model_);

    if (!tokenize_special(kUser, tok_user_) || !tokenize_special(kAssistant, tok_assistant_) ||
        !tokenize_special(kStop, tok_stop_)) {
        error_ = "not a Hy-MT model (chat template tokens missing)";
        return false;
    }
    if (!tokenize_special(kBos, tok_bos_)) tok_bos_ = llama_vocab_bos(vocab_);
    if (tok_bos_ < 0) {
        error_ = "no BOS token";
        return false;
    }

    const bool fixed = !cfg_.cpus.empty();  // cores given by the caller: used as they are, never refitted
    std::vector<int> cpus = fixed ? cfg_.cpus : pick_cpus(cfg_.n_threads);
    std::sort(cpus.begin(), cpus.end());
    int threads = std::max(1, fixed ? cfg_.n_threads : std::min<int>(cfg_.n_threads, (int)cpus.size()));
    want_threads_ = threads;
    if (!fixed) cluster_ = cpus;
    if (!make_pool(cpus, threads)) {
        error_ = "cannot create thread pool";
        return false;
    }

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = cfg_.n_ctx;
    cp.n_batch = cfg_.n_batch;
    cp.n_ubatch = cfg_.n_batch;
    cp.n_seq_max = 1;
    cp.n_outputs_max = 1;  // only the last position's logits: a 0.5 MB buffer, not n_batch x 120k floats
    cp.n_threads = threads;
    cp.n_threads_batch = threads;
    cp.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
    cp.no_perf = true;
    cp.abort_callback = abort_cb;
    cp.abort_callback_data = this;
    ctx_ = llama_init_from_model(model_, cp);
    if (!ctx_) {
        error_ = "cannot create context: " + take_last_log_error();
        return false;
    }
    llama_attach_threadpool(ctx_, pool_, pool_);

    const int n_vocab = llama_vocab_n_tokens(vocab_);
    // the penalty window is the whole context: every prompt and generated token, as in transformers
    const int window = (int)llama_n_ctx(ctx_);
    llama_sampler_chain_params sp = llama_sampler_chain_default_params();
    sp.no_perf = true;
    sampler_ = llama_sampler_chain_init(sp);
    llama_sampler_chain_add(sampler_, llama_sampler_init_top_k(kTopK));
    llama_sampler_chain_add(sampler_, llama_sampler_init_penalties(n_vocab, window, kRepeat, 0.0f, 0.0f));
    llama_sampler_chain_add(sampler_, llama_sampler_init_temp(kTemp));
    llama_sampler_chain_add(sampler_, llama_sampler_init_top_p(kTopP, 1));
    llama_sampler_chain_add(sampler_, llama_sampler_init_dist(kSeed));
    greedy_ = llama_sampler_chain_init(sp);
    llama_sampler_chain_add(greedy_, llama_sampler_init_top_k(kTopK));
    llama_sampler_chain_add(greedy_, llama_sampler_init_penalties(n_vocab, window, kRepeat, 0.0f, 0.0f));
    llama_sampler_chain_add(greedy_, llama_sampler_init_greedy());

    if (cfg_.warmup) {
        // one token through every layer reads every weight once: the page cache is warm before the
        // first real request (the load itself only maps the file)
        int32_t t = tok_bos_;
        bool ok = decode(&t, 1);
        llama_memory_clear(llama_get_memory(ctx_), true);
        if (!ok && abort_.load()) {
            pause_threads();
            error_ = "cancelled";
            return false;
        }
    }
    pause_threads();
    return true;
}

void Engine::pause_threads() {
    // workers already sleep with poll = 0; pausing also lets the next graph re-apply the main
    // thread's affinity (ggml does that when resuming a paused pool)
    if (pool_) ggml_threadpool_pause(pool_);
}

void Engine::clear_cache() {
    if (ctx_) llama_memory_clear(llama_get_memory(ctx_), true);
    cached_.clear();
}

void Engine::append_piece(int32_t tok, std::string& out) const {
    char piece[256];
    int n = llama_token_to_piece(vocab_, tok, piece, sizeof(piece), 0, false);
    if (n >= 0) {
        out.append(piece, n);
        return;
    }
    std::string big(-n, '\0');  // a token longer than 256 bytes
    n = llama_token_to_piece(vocab_, tok, big.data(), (int32_t)big.size(), 0, false);
    if (n > 0) out.append(big.data(), n);
}

bool Engine::tokenize_special(const char* text, int& out) {
    int32_t buf[8];
    int n = llama_tokenize(vocab_, text, (int32_t)strlen(text), buf, 8, false, true);
    if (n != 1) return false;
    out = buf[0];
    return true;
}

std::vector<int32_t> Engine::tokenize_text(const std::string& text) {
    std::vector<int32_t> out(text.size() + 16);
    // parse_special = false: text that happens to look like a control token stays text
    int n = llama_tokenize(vocab_, text.data(), (int32_t)text.size(), out.data(), (int32_t)out.size(), false, false);
    if (n < 0) {
        out.resize(-n);
        n = llama_tokenize(vocab_, text.data(), (int32_t)text.size(), out.data(), (int32_t)out.size(), false, false);
    }
    out.resize(std::max(0, n));
    return out;
}

std::vector<int32_t> Engine::build_tokens(const std::string& user) {
    std::vector<int32_t> t;
    t.reserve(user.size() / 2 + 8);
    t.push_back(tok_bos_);
    t.push_back(tok_user_);
    auto body = tokenize_text(user);
    t.insert(t.end(), body.begin(), body.end());
    t.push_back(tok_assistant_);
    return t;
}

bool Engine::decode(int32_t* tokens, int n) {
    for (int i = 0; i < n; i += cfg_.n_batch) {
        int m = std::min(cfg_.n_batch, n - i);
        int rc = llama_decode(ctx_, llama_batch_get_one(tokens + i, m));
        if (rc != 0) {
            if (rc != 2) error_ = "decode failed (" + std::to_string(rc) + ")";
            return false;
        }
    }
    return true;
}

std::string Engine::lang_name(const std::string& code, bool chinese_prompt) {
    if (const Lang* l = find_lang(code)) return chinese_prompt ? l->zh : l->en;
    return code;  // unknown code: the model also understands plain language names
}

std::string Engine::build_prompt(const Request& r) {
    // Chinese instructions when Chinese is on either side (as the model card's examples), English otherwise
    const bool zh = is_chinese(r.target) || is_chinese(r.source);
    const std::string tgt = lang_name(r.target, zh);
    if (!r.context.empty()) {
        if (zh)
            return "【背景信息】\n" + r.context + "\n\n请结合背景信息将以下文本翻译为" + tgt + "。\n\n【待翻译文本】\n" + r.text;
        return "[Background Information]\n" + r.context + "\n\nPlease translate the following text into " + tgt +
               ", taking the provided background information into consideration.\n\n[Source Text]\n" + r.text;
    }
    if (zh) return "将以下文本翻译为" + tgt + "，注意只需要输出翻译后的结果，不要额外解释：\n\n" + r.text;
    return "Translate the following text into " + tgt +
           ". Note that you should only output the translated result without any additional explanation:\n\n" + r.text;
}

Result Engine::translate(const Request& req, const PartialFn& partial, int partial_interval_ms) {
    Result res;
    if (!ctx_) {
        res.error = "not loaded";
        return res;
    }
    cur_id_ = req.id;
    const int64_t t0 = now_ns();
    deadline_ns_ = req.timeout_ms > 0 ? t0 + (int64_t)req.timeout_ms * 1000000 : 0;
    auto abort_status = [&] {
        const bool cancelled = abort_.load() || (cur_id_ != 0 && cancel_id_.load() == cur_id_);
        return cancelled ? Status::cancelled : Status::timeout;
    };
    auto finish = [&](Status st) {
        res.status = st;
        if (st == Status::cancelled) res.error = "cancelled";
        if (st == Status::timeout) res.error = "timeout";
        pause_threads();
        deadline_ns_ = 0;
        cur_id_ = 0;
        return res;
    };
    // cancelled before it started (the cancel came first): nothing evaluated, the cache stays
    if (aborted()) return finish(abort_status());
    fit_pool();
    res.threads = cfg_.n_threads;

    std::vector<int32_t> prompt = build_tokens(build_prompt(req));
    const int src_tokens = (int)tokenize_text(req.text).size();
    res.prompt_tokens = (int)prompt.size();
    const int n_ctx = (int)llama_n_ctx(ctx_);
    // a translation is rarely longer than ~2x the source in tokens (zh->en is ~1.3x)
    int budget = req.max_tokens > 0 ? req.max_tokens : std::min(4096, 2 * src_tokens + 32);
    if ((int)prompt.size() + 16 > n_ctx) {
        res.error = "text too long for the context (" + std::to_string(prompt.size()) + " tokens)";
        return finish(Status::too_long);
    }
    budget = std::min(budget, n_ctx - (int)prompt.size() - 1);

    // reuse the longest common prefix with what is already in the KV cache (the instruction part
    // of the template is the same for every request of a language pair); at least one token must
    // be evaluated to get logits
    llama_memory_t mem = llama_get_memory(ctx_);
    size_t keep = 0;
    while (keep < cached_.size() && keep < prompt.size() && cached_[keep] == prompt[keep]) keep++;
    if (keep >= prompt.size()) keep = prompt.size() - 1;
    if (keep < cached_.size()) {
        if (!llama_memory_seq_rm(mem, 0, (llama_pos)keep, -1)) {
            llama_memory_clear(mem, true);
            keep = 0;
        }
        cached_.resize(keep);
    }
    res.reused_tokens = (int)keep;

    // stopped inside llama_decode: the cache may hold part of the batch, so start clean next time
    auto fail_in_decode = [&](Status st) {
        llama_memory_clear(mem, true);
        cached_.clear();
        return finish(st);
    };

    if (!decode(prompt.data() + keep, (int)(prompt.size() - keep))) {
        return fail_in_decode(aborted() ? abort_status() : Status::error);
    }
    cached_ = prompt;
    res.prompt_ms = ms_since(t0);

    llama_sampler* smp = req.greedy ? greedy_ : sampler_;
    llama_sampler_reset(smp);  // also re-seeds the RNG: same input, same output
    // the repetition penalty sees the prompt too (transformers penalises all of input_ids)
    for (int32_t t : prompt) llama_sampler_accept(smp, t);

    const int64_t tg = now_ns();
    std::vector<int32_t> out;
    std::string bytes;
    int64_t last_partial = tg;
    for (;;) {
        // between two decodes the cache matches cached_: a stop here keeps it for the next request
        if (aborted()) return finish(abort_status());
        const int32_t tok = llama_sampler_sample(smp, ctx_, -1);
        if (tok == tok_stop_ || llama_vocab_is_eog(vocab_, tok)) {
            res.stopped_by_eos = true;
            break;
        }
        if (tok == tok_user_ || tok == tok_assistant_ || tok == tok_bos_) break;  // template leak
        out.push_back(tok);

        // decide whether this token ends the output before paying for its decode (~70 ms)
        int cut = loop_cut(out, src_tokens + 8);
        if (cut > 0) {
            out.resize(out.size() - cut);
            res.loop_cut = true;
            break;
        }
        if ((int)out.size() >= budget) break;

        if (partial) {
            append_piece(tok, bytes);
            const int64_t now = now_ns();
            if (now - last_partial >= (int64_t)partial_interval_ms * 1000000) {
                last_partial = now;
                size_t ok = utf8_complete_prefix(bytes);
                size_t b = bytes.find_first_not_of(" \t\r\n");
                if (b != std::string::npos && b < ok) partial(utf8_sanitize(bytes.substr(b, ok - b)));
            }
        }

        int32_t t = tok;
        if (!decode(&t, 1)) return fail_in_decode(aborted() ? abort_status() : Status::error);
        cached_.push_back(tok);
    }
    res.gen_ms = ms_since(tg);
    res.gen_tokens = (int)out.size();

    std::string text;
    for (int32_t t : out) append_piece(t, text);
    // the decoded tail can end inside a multi-byte character when the output was cut
    text.resize(utf8_complete_prefix(text));
    size_t b = text.find_first_not_of(" \t\r\n");
    size_t e = text.find_last_not_of(" \t\r\n");
    res.text = b == std::string::npos ? std::string() : utf8_sanitize(text.substr(b, e - b + 1));
    return finish(Status::ok);
}

std::vector<int> Engine::allowed_cpus() {
    std::vector<int> out;
    cpu_set_t set;
    CPU_ZERO(&set);
    if (sched_getaffinity(0, sizeof(set), &set) != 0) return out;
    for (int i = 0; i < CPU_SETSIZE; i++)
        if (CPU_ISSET(i, &set)) out.push_back(i);
    return out;
}

bool Engine::make_pool(const std::vector<int>& cpus, int threads) {
    ggml_threadpool_params tp = ggml_threadpool_params_default(threads);
    for (int c : cpus)
        if (c >= 0 && c < GGML_MAX_N_THREADS) tp.cpumask[c] = true;
    tp.strict_cpu = false;  // threads float over the chosen cluster: the kernel balances heat
    tp.poll = 0;            // workers sleep on a condition variable between graphs, no spinning
    tp.paused = true;       // and stay asleep until the first graph
    tp.prio = GGML_SCHED_PRIO_NORMAL;
    ggml_threadpool* p = ggml_threadpool_new(&tp);
    if (!p) return false;
    if (ctx_) llama_detach_threadpool(ctx_);
    if (pool_) ggml_threadpool_free(pool_);
    pool_ = p;
    cfg_.cpus = cpus;
    cfg_.n_threads = threads;
    if (ctx_) {
        llama_attach_threadpool(ctx_, pool_, pool_);
        llama_set_n_threads(ctx_, threads, threads);
    }
    return true;
}

// Called on the compute thread before a request, with the pool paused. ggml put this thread on
// the pool's cores at the last graph (the workers when they were created). If it is anywhere
// else now, the process was moved to another cpuset since: Android resets the affinity of every
// thread then, so the workers have lost their cores too, and in a cpuset without the chosen
// cluster (background: the efficiency cores) more threads than cores would spin against each
// other in ggml's barrier. A new pool on the cores allowed now (the chosen ones if possible),
// with no more threads than those cores. Usually nothing changed: one syscall.
void Engine::fit_pool() {
    if (!pool_ || cluster_.empty()) return;
    std::vector<int> now = allowed_cpus();
    if (now.empty() || now == cfg_.cpus) return;
    std::vector<int> use;
    for (int c : cluster_)
        if (std::binary_search(now.begin(), now.end(), c)) use.push_back(c);
    if (use.empty()) use = now;
    const int threads = std::max(1, std::min<int>(want_threads_, (int)use.size()));
    if (!make_pool(use, threads)) return;  // keep the old pool: slower, still correct
}

std::string Engine::describe() const {
    std::string s;
    char buf[256];
    if (model_) {
        llama_model_desc(model_, buf, sizeof(buf));
        s += buf;
        s += ", " + std::to_string(llama_model_size(model_) / (1024 * 1024)) + " MiB";
    }
    s += ", threads " + std::to_string(cfg_.n_threads) + " on cpu";
    for (size_t i = 0; i < cfg_.cpus.size(); i++) s += (i ? "," : " ") + std::to_string(cfg_.cpus[i]);
    // where this (compute) thread may run now: the pool's cores, unless the cpuset says otherwise
    std::vector<int> now = allowed_cpus();
    if (!now.empty() && now != cfg_.cpus) {
        s += " (allowed now";
        for (size_t i = 0; i < now.size(); i++) s += (i ? "," : " ") + std::to_string(now[i]);
        s += ")";
    }
    s += ", ctx " + std::to_string(cfg_.n_ctx);
    return s;
}

// ---------------------------------------------------------------------------------------------

size_t utf8_complete_prefix(const std::string& s) {
    size_t n = s.size();
    // walk back over at most 3 continuation bytes to the start of the last character
    size_t i = n;
    int cont = 0;
    while (i > 0 && cont < 4) {
        unsigned char c = (unsigned char)s[i - 1];
        if ((c & 0xC0) != 0x80) break;
        i--;
        cont++;
    }
    if (i == 0) return cont ? 0 : n;
    unsigned char lead = (unsigned char)s[i - 1];
    int need = lead < 0x80 ? 0 : (lead >> 5) == 0x6 ? 1 : (lead >> 4) == 0xE ? 2 : (lead >> 3) == 0x1E ? 3 : -1;
    if (need < 0) return n;           // invalid lead byte: leave it to utf8_sanitize
    if (cont >= need) return n;       // complete (extra continuation bytes are sanitize's problem)
    return i - 1;                     // incomplete last character
}

std::string utf8_sanitize(const std::string& s) {
    std::string out;
    out.reserve(s.size());
    const unsigned char* p = (const unsigned char*)s.data();
    size_t n = s.size(), i = 0;
    while (i < n) {
        unsigned char c = p[i];
        int len = c < 0x80 ? 1 : (c >> 5) == 0x6 ? 2 : (c >> 4) == 0xE ? 3 : (c >> 3) == 0x1E ? 4 : 0;
        bool ok = len > 0 && i + len <= n;
        uint32_t cp = 0;
        if (ok) {
            cp = len == 1 ? c : c & (0xFF >> (len + 1));
            for (int k = 1; k < len; k++) {
                if ((p[i + k] & 0xC0) != 0x80) {
                    ok = false;
                    break;
                }
                cp = (cp << 6) | (p[i + k] & 0x3F);
            }
        }
        // overlong forms, surrogates, beyond U+10FFFF
        if (ok && ((len == 2 && cp < 0x80) || (len == 3 && cp < 0x800) || (len == 4 && cp < 0x10000) ||
                   (cp >= 0xD800 && cp <= 0xDFFF) || cp > 0x10FFFF))
            ok = false;
        if (ok) {
            out.append((const char*)p + i, len);
            i += len;
        } else {
            out += "\xEF\xBF\xBD";
            i += 1;
        }
    }
    return out;
}

int loop_cut(const std::vector<int32_t>& toks, int min_len) {
    const int n = (int)toks.size();
    if (n < min_len) return 0;
    // period p repeated r times at the end; short periods need more repeats ("haha" is legit)
    for (int p = 1; p <= 64 && 3 * p <= n; p++) {
        const int need = p == 1 ? 8 : p <= 3 ? 5 : p <= 8 ? 4 : 3;
        if (need * p > n) continue;
        int reps = 1;
        while ((reps + 1) * p <= n) {
            bool same = true;
            for (int k = 0; k < p; k++) {
                if (toks[n - 1 - k] != toks[n - 1 - k - reps * p]) {
                    same = false;
                    break;
                }
            }
            if (!same) break;
            reps++;
        }
        if (reps >= need) return (reps - 1) * p;
    }
    return 0;
}

}  // namespace mt
