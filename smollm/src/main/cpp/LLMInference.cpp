#include "LLMInference.h"
#include <android/log.h>
#include <cstring>
#include <iomanip>
#include <iostream>
#include <sstream>
#include <cmath>
#include <algorithm>
#include <mutex>
#include <stdexcept>

#define TAG "[offlineLLM-Cpp]"
#define LOGi(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGe(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

std::string LLMInference::_lastErrorLog;
// ggml may log from its worker threads.
static std::mutex lastErrorMutex;

// Local replacements for the llama.cpp `common` helpers — the common library is
// no longer linked (it drags in upstream's HTTP/download code, unwanted in a
// zero-network app, and stopped exporting these symbols anyway).
static std::vector<llama_token>
tokenizeText(const llama_vocab *vocab, const std::string &text, bool addSpecial, bool parseSpecial) {
    int n = -llama_tokenize(vocab, text.c_str(), (int32_t) text.size(), nullptr, 0, addSpecial,
                            parseSpecial);
    std::vector<llama_token> tokens(n > 0 ? n : 0);
    if (n > 0) {
        llama_tokenize(vocab, text.c_str(), (int32_t) text.size(), tokens.data(), n, addSpecial,
                       parseSpecial);
    }
    return tokens;
}

static std::string
tokenToPiece(const llama_context *ctx, llama_token token, bool special) {
    const llama_vocab *vocab = llama_model_get_vocab(llama_get_model(ctx));
    std::string piece(256, '\0');
    int n = llama_token_to_piece(vocab, token, &piece[0], (int32_t) piece.size(), 0, special);
    if (n < 0) {
        // Longer than the buffer: -n is the size it needs.
        piece.resize(-n);
        n = llama_token_to_piece(vocab, token, &piece[0], (int32_t) piece.size(), 0, special);
    }
    piece.resize(std::max(n, 0));
    return piece;
}

static void
batchClear(llama_batch &batch) {
    batch.n_tokens = 0;
}

static void
batchAdd(llama_batch &batch, llama_token id, llama_pos pos,
         const std::vector<llama_seq_id> &seqIds, bool logits) {
    batch.token[batch.n_tokens] = id;
    batch.pos[batch.n_tokens] = pos;
    batch.n_seq_id[batch.n_tokens] = (int32_t) seqIds.size();
    for (size_t i = 0; i < seqIds.size(); ++i) {
        batch.seq_id[batch.n_tokens][i] = seqIds[i];
    }
    batch.logits[batch.n_tokens] = logits;
    batch.n_tokens++;
}

void
LLMInference::_logCallback(ggml_log_level level, const char *text, void *userData) {
    (void) userData;
    if (!text) return;
#ifdef NDEBUG
    // Some of llama.cpp's debug lines are per decode, i.e. per generated token.
    if (level == GGML_LOG_LEVEL_DEBUG) return;
#endif

    android_LogPriority priority;
    switch (level) {
        case GGML_LOG_LEVEL_ERROR: priority = ANDROID_LOG_ERROR; break;
        case GGML_LOG_LEVEL_WARN:  priority = ANDROID_LOG_WARN;  break;
        case GGML_LOG_LEVEL_INFO:  priority = ANDROID_LOG_INFO;  break;
        default:                   priority = ANDROID_LOG_DEBUG; break;
    }
    __android_log_print(priority, "[ggml]", "%s", text);

    if (level == GGML_LOG_LEVEL_ERROR || level == GGML_LOG_LEVEL_WARN) {
        std::string line(text);
        while (!line.empty() && (line.back() == '\n' || line.back() == '\r')) {
            line.pop_back();
        }
        // Keep the first few lines: llama's load errors cascade from specific
        // ("missing tensor X") to generic ("failed to load model"), and the
        // earliest line is the informative one.
        std::lock_guard<std::mutex> lock(lastErrorMutex);
        if (!line.empty() && _lastErrorLog.size() < 512) {
            if (!_lastErrorLog.empty()) {
                _lastErrorLog += " | ";
            }
            _lastErrorLog += line;
        }
    }
}

std::string
LLMInference::_takeLastError() {
    std::lock_guard<std::mutex> lock(lastErrorMutex);
    std::string reason = _lastErrorLog.empty() ? "no further detail from ggml" : _lastErrorLog;
    _lastErrorLog.clear();
    return reason;
}

void
LLMInference::loadModel(const char *model_path, float minP, float temperature, float topP, int topK,
                        float repeatPenalty, bool storeChats, long contextSize,
                        const char *chatTemplate, int nThreads, bool useMmap, bool useMlock,
                        int nGpuLayers, int nThreadsBatch, bool kvCacheQ8) {
    _takeLastError();
    llama_log_set(_logCallback, nullptr);

    LOGi("loading model with"
         "\n\tmodel_path = %s"
         "\n\tminP = %f"
         "\n\ttemperature = %f"
         "\n\ttopP = %f"
         "\n\ttopK = %d"
         "\n\trepeatPenalty = %f"
         "\n\tstoreChats = %d"
         "\n\tcontextSize = %li"
         "\n\tnThreads = %d"
         "\n\tnThreadsBatch = %d"
         "\n\tuseMmap = %d"
         "\n\tuseMlock = %d"
         "\n\tnGpuLayers = %d"
         "\n\tkvCacheQ8 = %d",
         model_path, minP, temperature, topP, topK, repeatPenalty, storeChats, contextSize,
         nThreads, nThreadsBatch, useMmap, useMlock, nGpuLayers, kvCacheQ8);

    llama_model_params model_params = llama_model_default_params();
    // Upstream replaced the use_mmap/use_mlock booleans with a single load_mode
    // enum; the two flags map onto its combinations one-for-one.
    if (useMmap) {
        model_params.load_mode = useMlock ? LLAMA_LOAD_MODE_MMAP_MLOCK : LLAMA_LOAD_MODE_MMAP;
    } else {
        model_params.load_mode = useMlock ? LLAMA_LOAD_MODE_MLOCK : LLAMA_LOAD_MODE_NONE;
    }
    model_params.n_gpu_layers = nGpuLayers;
    // CPU mode must actually mean CPU: with a GPU backend registered (Vulkan is
    // always loaded by initBackends), llama.cpp still adds it to the scheduler at
    // n_gpu_layers=0 and routes large-batch prompt processing through it, copying
    // weights to the GPU per batch. On desktop dGPUs that's a win; on mobile the
    // copies are so slow that "CPU" chats crawl, and a large Vulkan compute buffer
    // gets reserved for a chat that never touches the GPU. It also pushes
    // Vulkan_Host ahead of the CPU repack buffer type, so quantized weights are
    // never repacked into the layouts ARM's dotprod/i8mm GEMM kernels need.
    // Restricting the device list keeps CPU chats pure CPU end to end; GPU mode
    // (nGpuLayers > 0) is unaffected. The vector only needs to outlive the load
    // call — llama copies the device list into the model.
    std::vector<ggml_backend_dev_t> cpuOnlyDevices;
    if (nGpuLayers <= 0) {
        for (size_t i = 0; i < ggml_backend_dev_count(); i++) {
            ggml_backend_dev_t dev = ggml_backend_dev_get(i);
            enum ggml_backend_dev_type devType = ggml_backend_dev_type(dev);
            if (devType == GGML_BACKEND_DEVICE_TYPE_CPU ||
                devType == GGML_BACKEND_DEVICE_TYPE_ACCEL) {
                cpuOnlyDevices.push_back(dev);
            }
        }
        cpuOnlyDevices.push_back(nullptr);
        model_params.devices = cpuOnlyDevices.data();
    }
    _model = llama_model_load_from_file(model_path, model_params);
    if (!_model) {
        LOGe("failed to load model from %s", model_path);
        throw std::runtime_error("loadModel() failed: " + _takeLastError());
    }

    llama_context_params ctx_params = llama_context_default_params();
    ctx_params.n_ctx = contextSize;
    ctx_params.n_batch = contextSize;
    ctx_params.n_threads = nThreads;
    // Prompt processing is compute-bound and scales well across all cores
    // (including efficiency cores); generation is memory-bound and prefers
    // the smaller big-core count in nThreads.
    ctx_params.n_threads_batch = (nThreadsBatch > 0) ? nThreadsBatch : nThreads;
    // Cap the logits buffer at a single position. n_outputs_max defaults to
    // n_batch, and n_batch is set to the context size above, so the graph
    // reserves logits for a whole ubatch: n_ubatch(512) * n_vocab * 4 bytes.
    // On a 248k-vocab model that is ~485 MiB of compute buffer to hold outputs
    // that are never read — this wrapper samples one token at a time and only
    // ever asks for the last position's logits (llama_sampler_sample(..., -1)).
    // Large-vocab models made this scale into serious memory pressure on phones.
    // Raise this if multi-token output is ever needed in one decode.
    ctx_params.n_outputs_max = 1;
    if (kvCacheQ8) {
        // Halves KV-cache memory at long contexts. Requires flash attention,
        // which llama.cpp enables automatically where supported.
        ctx_params.type_k = GGML_TYPE_Q8_0;
        ctx_params.type_v = GGML_TYPE_Q8_0;
    }
    ctx_params.no_perf = true;
    _ctx = llama_init_from_model(_model, ctx_params);
    if (!_ctx) {
        LOGe("llama_new_context_with_model() returned null");
        throw std::runtime_error("llama_new_context_with_model() returned null: " + _takeLastError());
    }

    setSampling(minP, temperature, topP, topK, repeatPenalty);

    _chatTemplate = chatTemplate != nullptr ? chatTemplate : "";
    if (_chatTemplate.empty()) {
        const char *modelTemplate = llama_model_chat_template(_model, nullptr);
        if (modelTemplate != nullptr) _chatTemplate = modelTemplate;
    }

    this->_storeChats = storeChats;

    // Warmup: one throwaway decode so backend buffer allocation happens now
    // rather than adding latency to the user's first message.
    const llama_vocab *vocab = llama_model_get_vocab(_model);
    llama_token bosToken = llama_vocab_bos(vocab);
    if (bosToken != LLAMA_TOKEN_NULL) {
        llama_batch warmup = llama_batch_get_one(&bosToken, 1);
        if (llama_decode(_ctx, warmup) != 0) {
            LOGe("warmup decode failed (non-fatal)");
        }
        llama_memory_clear(llama_get_memory(_ctx), true);
    }

    // Only prompt processing is interrupted mid-decode. A single generated token is
    // short, and letting it finish keeps the KV cache reusable for the next turn.
    llama_set_abort_callback(_ctx, [](void *data) {
        auto *self = static_cast<LLMInference *>(data);
        return self->_decodingPrompt && self->_stopRequested.load(std::memory_order_relaxed);
    }, this);
}

void
LLMInference::setSampling(float minP, float temperature, float topP, int topK, float repeatPenalty) {
    if (_sampler) llama_sampler_free(_sampler);

    llama_sampler_chain_params sampler_params = llama_sampler_chain_default_params();
    sampler_params.no_perf = true;
    _sampler = llama_sampler_chain_init(sampler_params);

    if (repeatPenalty > 1.0f) {
        // n_vocab is a new leading argument on this sampler upstream.
        const int32_t nVocab = llama_vocab_n_tokens(llama_model_get_vocab(_model));
        llama_sampler_chain_add(_sampler,
                                llama_sampler_init_penalties(nVocab, 256, repeatPenalty, 0.0f, 0.0f));
    }

    if (topK > 0) {
        llama_sampler_chain_add(_sampler, llama_sampler_init_top_k(topK));
    }

    if (topP < 1.0f) {
        llama_sampler_chain_add(_sampler, llama_sampler_init_top_p(topP, 1));
    }

    if (minP > 0.0f) {
        llama_sampler_chain_add(_sampler, llama_sampler_init_min_p(minP, 1));
    }

    llama_sampler_chain_add(_sampler, llama_sampler_init_temp(temperature));
    llama_sampler_chain_add(_sampler, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
}

void
LLMInference::_clearKv() {
    llama_memory_clear(llama_get_memory(_ctx), true);
    _kvText.clear();
}

int
LLMInference::_kvLength() const {
    return llama_memory_seq_pos_max(llama_get_memory(_ctx), 0) + 1;
}

void
LLMInference::resetChat() {
    _messages.clear();
    _response.clear();
    _cacheResponseTokens.clear();
    _pendingText.clear();
    _turnActive = false;
    _nCtxUsed = 0;
    _clearKv();
    llama_sampler_reset(_sampler);
}

void
LLMInference::addChatMessage(const char *message, const char *role) {
    // The templates map "assistant" to whatever the model calls it.
    _messages.push_back({strcmp(role, "model") == 0 ? "assistant" : role, message});
}

float
LLMInference::getResponseGenerationTime() const {
    if (_responseGenerationTime == 0) return 0.0f;
    return (float) _responseNumTokens / (_responseGenerationTime / 1e6);
}

int
LLMInference::getContextSizeUsed() const {
    return _nCtxUsed;
}

int
LLMInference::getContextSize() const {
    return (int) llama_n_ctx(_ctx);
}

// Drops the oldest exchanges until the conversation fits in roughly maxTokens. System
// messages and the newest message always stay. Returns whether anything was dropped.
bool
LLMInference::_trimHistory(size_t maxTokens) {
    const llama_vocab *vocab = llama_model_get_vocab(_model);
    const size_t templateTokensPerMessage = 8;
    std::vector<size_t> cost;
    size_t total = 0;
    for (const chatformat::Message &message : _messages) {
        cost.push_back(tokenizeText(vocab, message.content, false, true).size()
                       + templateTokensPerMessage);
        total += cost.back();
    }

    std::vector<chatformat::Message> kept;
    const size_t last = _messages.size() - 1;
    size_t dropped = 0;
    bool keptAny = false;
    for (size_t i = 0; i <= last; i++) {
        const std::string &role = _messages[i].role;
        // After dropping a question, drop its answer too: templates expect the
        // conversation to open with the user.
        const bool orphanedReply = dropped > 0 && !keptAny && role == "assistant";
        if (role != "system" && i != last && (total > maxTokens || orphanedReply) && !keptAny) {
            total -= cost[i];
            dropped++;
            continue;
        }
        if (role != "system") keptAny = true;
        kept.push_back(_messages[i]);
    }
    _messages.swap(kept);
    LOGi("conversation exceeds the context, dropped the oldest %zu message(s)", dropped);
    return dropped > 0;
}

// Fills _promptTokens with whatever the KV cache is missing for the next reply.
void
LLMInference::_preparePrompt() {
    const llama_vocab *vocab = llama_model_get_vocab(_model);
    const size_t contextSize = llama_n_ctx(_ctx);
    // Leave room for an answer, not just for the question.
    const size_t reserve = std::min<size_t>(256, contextSize / 4);

    std::string full = chatformat::format(_chatTemplate, _messages, true);
    if (!_kvText.empty() && full.compare(0, _kvText.size(), _kvText) == 0) {
        std::string suffix = full.substr(_kvText.size());
        _promptTokens = tokenizeText(vocab, suffix, /*add_special=*/false, /*parse_special=*/true);
        if (!_promptTokens.empty() && _kvLength() + _promptTokens.size() + reserve <= contextSize) {
            _pendingText = std::move(suffix);
            return;
        }
    }

    // Start over: first turn, a template that rewrites history, or a full context.
    _clearKv();
    _promptTokens = tokenizeText(vocab, full, /*add_special=*/true, /*parse_special=*/true);
    // Down to half, so the next turns can extend the cache instead of trimming again. The
    // cost per message is an estimate, hence tightening until the real prompt fits.
    for (size_t target = contextSize / 2;
         _promptTokens.size() + reserve > contextSize && target > 0; target /= 2) {
        if (!_trimHistory(target)) continue;
        full = chatformat::format(_chatTemplate, _messages, true);
        _promptTokens = tokenizeText(vocab, full, true, true);
    }
    if (_promptTokens.size() + reserve > contextSize) {
        throw std::runtime_error(
            "This message is too long for the context size (" + std::to_string(_promptTokens.size()) +
            " of " + std::to_string(contextSize) +
            " tokens). Shorten it, or raise Context Size in Settings.");
    }
    _pendingText = std::move(full);
}

void
LLMInference::startCompletion(const char *query) {
    _stopRequested = false;
    _responseGenerationTime = 0;
    _responseNumTokens = 0;
    _response.clear();
    _cacheResponseTokens.clear();
    _pendingText.clear();

    if (!_storeChats) {
        // Every completion stands alone; only the system prompt carries over.
        _clearKv();
        _messages.erase(std::remove_if(_messages.begin(), _messages.end(),
                                       [](const chatformat::Message &m) { return m.role != "system"; }),
                        _messages.end());
    }

    _messages.push_back({"user", query});
    try {
        _preparePrompt();
    } catch (...) {
        // Otherwise the rejected message would be part of every later prompt too.
        _messages.pop_back();
        throw;
    }

    _batch = llama_batch_get_one(_promptTokens.data(), (int32_t) _promptTokens.size());
    _decodingPrompt = true;
    _turnActive = true;

    // Generation had no logging at all, so a stall was indistinguishable from
    // slowness in a logcat capture. Keep it to one line per turn.
    LOGi("startCompletion: %zu prompt tokens, ctxUsed=%d", _promptTokens.size(), _kvLength());
}

std::optional<std::string>
LLMInference::completionLoop() {
    if (_stopRequested) {
        stopCompletion();
        return std::nullopt;
    }

    const int kvBefore = _kvLength();
    if (kvBefore + _batch.n_tokens > (int) llama_n_ctx(_ctx)) {
        // The prompt was checked up front, so this is a reply that filled the context.
        // Keep what there is; the next turn trims the history.
        LOGi("context full after %d generated tokens", _responseNumTokens);
        stopCompletion();
        return std::nullopt;
    }

    auto start = ggml_time_us();
    const bool wasPrompt = _decodingPrompt;
    const int status = llama_decode(_ctx, _batch);
    _decodingPrompt = false;
    if (status == 2) {
        // Aborted by requestStop(). Take the partly processed prompt back out; recurrent
        // models can't rewind, so those start over next turn.
        if (kvBefore == 0 || !llama_memory_seq_rm(llama_get_memory(_ctx), 0, kvBefore, -1)) {
            _clearKv();
        }
        stopCompletion();
        return std::nullopt;
    }
    if (status != 0) {
        _clearKv();
        throw std::runtime_error("llama_decode() failed with status " + std::to_string(status));
    }
    _kvText += _pendingText;
    _pendingText.clear();
    if (wasPrompt) _kvReplyStart = _kvText.size();
    _nCtxUsed = kvBefore + _batch.n_tokens;

    _currToken = llama_sampler_sample(_sampler, _ctx, -1);

    if (llama_vocab_is_eog(llama_model_get_vocab(_model), _currToken)) {
        stopCompletion();
        return std::nullopt;
    }

    _pendingText = tokenToPiece(_ctx, _currToken, true);
    _cacheResponseTokens += _pendingText;
    std::string piece = chatformat::takeCompleteUtf8(_cacheResponseTokens);

    // A marker can span tokens, but it has to end in the newest piece.
    const size_t oldSize = _response.size();
    _response += piece;
    const size_t lookBack = std::min(oldSize, chatformat::maxTurnMarkerLength());
    const size_t marker = chatformat::findTurnMarker(_response, oldSize - lookBack);
    if (marker != std::string::npos) {
        _response.resize(marker);
        stopCompletion();
        return std::nullopt;
    }

    const int64_t elapsed = ggml_time_us() - start;
    if (wasPrompt) {
        // Reported on its own: folding a long prompt into the generation speed made
        // short answers look several times slower than they were.
        LOGi("prompt: %d tokens in %.2f s", _batch.n_tokens, elapsed / 1e6);
    } else {
        _responseGenerationTime += elapsed;
        _responseNumTokens += 1;
    }
    _batch = llama_batch_get_one(&_currToken, 1);
    return piece;
}

void
LLMInference::stopCompletion() {
    if (!_turnActive) return;
    _turnActive = false;
    _decodingPrompt = false;

    if (_storeChats && !chatformat::trim(_response).empty()) {
        _messages.push_back({"assistant", _response});
        if (_kvText.size() >= _kvReplyStart) {
            std::string rendered = chatformat::renderedUpTo(_chatTemplate, _messages,
                                                            _kvText.substr(_kvReplyStart));
            if (!rendered.empty()) _kvText = std::move(rendered);
        }
    }

    _response.clear();
    _cacheResponseTokens.clear();
    _pendingText.clear();
}

void
LLMInference::requestStop() {
    _stopRequested = true;
}

LLMInference::~LLMInference() {
    if (_ctx) llama_free(_ctx);
    if (_model) llama_model_free(_model);
    if (_sampler) llama_sampler_free(_sampler);
}

std::string
LLMInference::benchModel(int pp, int tg, int pl, int nr) {
    g_batch     = llama_batch_init(pp, 0, pl);
    auto pp_avg = 0.0;
    auto tg_avg = 0.0;
    auto pp_std = 0.0;
    auto tg_std = 0.0;

    int i, j;
    int nri;
    for (nri = 0; nri < nr; nri++) {
        batchClear(g_batch);
        const int n_tokens = pp;
        for (i = 0; i < n_tokens; i++) {
            batchAdd(g_batch, 1, i, { 0 }, false);
        }
        g_batch.logits[g_batch.n_tokens - 1] = true;
        llama_memory_clear(llama_get_memory(this->_ctx), false);

        const auto t_pp_start = ggml_time_us();
        if (llama_decode(this->_ctx, g_batch) != 0) {
            LOGe("llama_decode() failed during prompt processing");
        }
        const auto t_pp_end = ggml_time_us();

        llama_memory_clear(llama_get_memory(this->_ctx), false);
        const auto t_tg_start = ggml_time_us();
        for (i = 0; i < tg; i++) {
            batchClear(g_batch);
            for (j = 0; j < pl; j++) {
                batchAdd(g_batch, 0, i, { j }, true);
            }
            if (llama_decode(this->_ctx, g_batch) != 0) {
                LOGe("llama_decode() failed during text generation");
            }
        }
        const auto t_tg_end = ggml_time_us();

        llama_memory_clear(llama_get_memory(this->_ctx), false);

        const auto t_pp = double(t_pp_end - t_pp_start) / 1000000.0;
        const auto t_tg = double(t_tg_end - t_tg_start) / 1000000.0;
        const auto speed_pp = double(pp) / t_pp;
        const auto speed_tg = double(pl * tg) / t_tg;

        pp_avg += speed_pp;
        tg_avg += speed_tg;
        pp_std += speed_pp * speed_pp;
        tg_std += speed_tg * speed_tg;
    }

    llama_batch_free(g_batch);

    pp_avg /= double(nr);
    tg_avg /= double(nr);

    if (nr > 1) {
        pp_std = sqrt(pp_std / double(nr - 1) - pp_avg * pp_avg * double(nr) / double(nr - 1));
        tg_std = sqrt(tg_std / double(nr - 1) - tg_avg * tg_avg * double(nr) / double(nr - 1));
    } else {
        pp_std = 0;
        tg_std = 0;
    }

    char model_desc[128];
    llama_model_desc(this->_model, model_desc, sizeof(model_desc));
    const auto model_size     = double(llama_model_size(this->_model)) / 1024.0 / 1024.0 / 1024.0;
    const auto model_n_params = double(llama_model_n_params(this->_model)) / 1e9;

    std::stringstream result;
    result << std::setprecision(3);
    result << "Model: " << model_desc << " | " << model_size << " GiB | " << model_n_params << "B params\n";
    result << "PP " << pp << ": " << pp_avg << " +/- " << pp_std << " t/s\n";
    result << "TG " << tg << ": " << tg_avg << " +/- " << tg_std << " t/s\n";
    return result.str();
}
