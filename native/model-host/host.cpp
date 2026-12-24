// Fidelis model host (spec R3, C12/C13). Protocol: each message is a 4-byte little-endian length, then that
// many bytes of UTF-8 JSON. Requests: {"op":"info"}, {"op":"load",...}, {"op":"generate",...}, {"op":"quit"}.
// Replies carry "ok". The host never touches files other than the model it is told to load, never opens a
// network connection, and never runs anything: its output is text for the app to validate.
#include "llama.h"
#include "nlohmann/json.hpp"

#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>
#ifdef _WIN32
#include <fcntl.h>
#include <io.h>
#endif

using json = nlohmann::json;

static bool read_exact(void* buf, size_t n) {
    size_t got = 0;
    while (got < n) {
        size_t r = fread(static_cast<char*>(buf) + got, 1, n - got, stdin);
        if (r == 0) return false;
        got += r;
    }
    return true;
}

static bool read_msg(json& out) {
    uint8_t h[4];
    if (!read_exact(h, 4)) return false;
    uint32_t n = h[0] | (h[1] << 8) | (h[2] << 16) | (uint32_t(h[3]) << 24);
    if (n > (8u << 20)) return false; // 8 MB: far above any request
    std::string s(n, '\0');
    if (n && !read_exact(s.data(), n)) return false;
    out = json::parse(s, nullptr, false);
    return !out.is_discarded();
}

static void write_msg(const json& j) {
    std::string s = j.dump(-1, ' ', false, json::error_handler_t::replace);
    uint32_t n = static_cast<uint32_t>(s.size());
    uint8_t h[4] = {uint8_t(n), uint8_t(n >> 8), uint8_t(n >> 16), uint8_t(n >> 24)};
    fwrite(h, 1, 4, stdout);
    fwrite(s.data(), 1, s.size(), stdout);
    fflush(stdout);
}

static void quiet_log(enum ggml_log_level, const char*, void*) {}

struct Host {
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    int n_ctx = 2048;

    ~Host() { unload(); }
    void unload() {
        if (ctx) { llama_free(ctx); ctx = nullptr; }
        if (model) { llama_model_free(model); model = nullptr; }
    }

    json load(const json& r) {
        unload();
        std::string path = r.value("model", "");
        n_ctx = r.value("n_ctx", 2048);
        int threads = r.value("threads", 2);
        auto mp = llama_model_default_params();
        mp.n_gpu_layers = 0;
        model = llama_model_load_from_file(path.c_str(), mp);
        if (!model) return {{"ok", false}, {"error", "the model could not be loaded"}};
        auto cp = llama_context_default_params();
        cp.n_ctx = n_ctx;
        cp.n_batch = std::min(n_ctx, 512);
        cp.n_threads = threads;
        cp.n_threads_batch = threads;
        ctx = llama_init_from_model(model, cp);
        if (!ctx) { unload(); return {{"ok", false}, {"error", "no memory for the model's context"}}; }
        char desc[256] = {0};
        llama_model_desc(model, desc, sizeof desc);
        return {{"ok", true}, {"desc", desc}, {"params", llama_model_n_params(model)}, {"size", llama_model_size(model)}, {"n_ctx", n_ctx}};
    }

    // Applies the model's chat template to the messages ([{role, content}, ...]).
    std::string prompt(const json& messages) {
        std::vector<llama_chat_message> msgs;
        std::vector<std::string> keep;
        keep.reserve(messages.size() * 2);
        for (auto& m : messages) {
            keep.push_back(m.value("role", "user"));
            keep.push_back(m.value("content", ""));
        }
        for (size_t i = 0; i < keep.size(); i += 2) msgs.push_back({keep[i].c_str(), keep[i + 1].c_str()});
        const char* tmpl = llama_model_chat_template(model, nullptr);
        std::vector<char> buf(16384);
        int n = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), true, buf.data(), buf.size());
        if (n > (int) buf.size()) { buf.resize(n); n = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), true, buf.data(), buf.size()); }
        if (n < 0) { // no usable template: plain text
            std::string s;
            for (auto& m : msgs) { s += m.role; s += ": "; s += m.content; s += "\n"; }
            return s + "assistant: ";
        }
        return std::string(buf.data(), n);
    }

    json generate(const json& r) {
        if (!model || !ctx) return {{"ok", false}, {"error", "no model loaded"}};
        const auto t0 = std::chrono::steady_clock::now();
        const llama_vocab* vocab = llama_model_get_vocab(model);
        std::string text = r.contains("messages") ? prompt(r["messages"]) : r.value("prompt", "");
        int max_tokens = std::min(r.value("max_tokens", 256), 256); // C13: at most 256 generated tokens
        long timeout_ms = r.value("timeout_ms", 20000L);
        std::string grammar = r.value("grammar", "");
        uint32_t seed = r.value("seed", 1u);
        float temp = r.value("temperature", 0.0f);

        int n_prompt = -llama_tokenize(vocab, text.c_str(), text.size(), nullptr, 0, true, true);
        if (n_prompt <= 0 || n_prompt + max_tokens > n_ctx) return {{"ok", false}, {"error", "the request does not fit the context"}};
        std::vector<llama_token> toks(n_prompt);
        llama_tokenize(vocab, text.c_str(), text.size(), toks.data(), toks.size(), true, true);

        llama_memory_clear(llama_get_memory(ctx), true);
        auto sp = llama_sampler_chain_default_params();
        llama_sampler* smpl = llama_sampler_chain_init(sp);
        if (!grammar.empty()) {
            llama_sampler* g = llama_sampler_init_grammar(vocab, grammar.c_str(), "root");
            if (!g) { llama_sampler_free(smpl); return {{"ok", false}, {"error", "invalid grammar"}}; }
            llama_sampler_chain_add(smpl, g);
        }
        if (temp > 0) { llama_sampler_chain_add(smpl, llama_sampler_init_temp(temp)); llama_sampler_chain_add(smpl, llama_sampler_init_dist(seed)); }
        else llama_sampler_chain_add(smpl, llama_sampler_init_greedy());

        llama_batch_ext* batch = llama_batch_ext_init(ctx);
        auto set = [&](const llama_token* t, int n, llama_pos pos0) {
            llama_batch_ext_clear(batch);
            for (int i = 0; i < n; i++) {
                int idx = llama_batch_ext_add_token(batch, 0, t[i]);
                llama_pos p = pos0 + i;
                llama_batch_ext_set_pos(batch, idx, &p);
            }
            llama_batch_ext_set_output_logits(batch, n - 1, true);
        };
        std::string out;
        long first_ms = -1;
        int produced = 0;
        bool finished = false;
        std::string error;
        llama_pos pos = 0;
        // The prompt in n_batch-sized pieces, then one token at a time.
        const int nb = (int) llama_n_batch(ctx);
        for (int i = 0; i < n_prompt; i += nb) {
            int n = std::min(nb, n_prompt - i);
            set(toks.data() + i, n, pos);
            if (llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch)) { error = "decode failed"; break; }
            pos += n;
        }
        while (error.empty() && produced < max_tokens) {
            long ms = (long) std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count();
            if (ms > timeout_ms) { error = "timeout"; break; }
            llama_token id = llama_sampler_sample(smpl, ctx, -1);
            if (first_ms < 0) first_ms = (long) std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count();
            if (llama_vocab_is_eog(vocab, id)) { finished = true; break; }
            char piece[256];
            int n = llama_token_to_piece(vocab, id, piece, sizeof piece, 0, false);
            if (n > 0) out.append(piece, n);
            produced++;
            set(&id, 1, pos);
            pos++;
            if (llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch)) { error = "decode failed"; break; }
        }
        // A grammar that is complete also ends the output.
        llama_batch_ext_free(batch);
        llama_sampler_free(smpl);
        long total = (long) std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count();
        json j = {{"ok", error.empty()}, {"text", out}, {"tokens", produced}, {"finished", finished}, {"first_token_ms", first_ms}, {"ms", total}};
        if (!error.empty()) j["error"] = error;
        return j;
    }
};

int main(int argc, char** argv) {
#ifdef _WIN32
    _setmode(_fileno(stdin), _O_BINARY);
    _setmode(_fileno(stdout), _O_BINARY);
#endif
    bool verbose = argc > 1 && std::strcmp(argv[1], "--verbose") == 0;
    if (!verbose) llama_log_set(quiet_log, nullptr);
    llama_backend_init();
    Host host;
    json r;
    while (read_msg(r)) {
        std::string op = r.value("op", "");
        try {
            if (op == "info") write_msg({{"ok", true}, {"runtime", "llama.cpp"}, {"commit", FIDELIS_LLAMA_COMMIT}, {"protocol", 1}});
            else if (op == "load") write_msg(host.load(r));
            else if (op == "generate") write_msg(host.generate(r));
            else if (op == "unload") { host.unload(); write_msg({{"ok", true}}); }
            else if (op == "quit") { write_msg({{"ok", true}}); break; }
            else write_msg({{"ok", false}, {"error", "unknown request"}});
        } catch (const std::exception& e) {
            write_msg({{"ok", false}, {"error", std::string("host error: ") + e.what()}});
        }
    }
    host.unload();
    llama_backend_free();
    return 0;
}
