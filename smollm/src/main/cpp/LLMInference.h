#ifndef LLMINFERENCE_H
#define LLMINFERENCE_H

#include "ChatFormat.h"
#include "llama.h"
#include "ggml.h"
#include <atomic>
#include <optional>
#include <string>
#include <vector>

// One loaded model with one conversation. Not thread-safe: apart from requestStop(),
// callers must make sure only one call runs at a time.
class LLMInference {
public:
    void loadModel(const char *model_path, float minP, float temperature, float topP, int topK,
                   float repeatPenalty, bool storeChats, long contextSize, const char *chatTemplate,
                   int nThreads, bool useMmap, bool useMlock, int nGpuLayers = 0,
                   int nThreadsBatch = -1, bool kvCacheQ8 = false);
    // Rebuilds the sampler chain, so sampling settings can change without a reload.
    void setSampling(float minP, float temperature, float topP, int topK, float repeatPenalty);
    // Forgets the conversation but keeps the weights loaded.
    void resetChat();
    void addChatMessage(const char *message, const char *role);
    float getResponseGenerationTime() const;
    int getContextSizeUsed() const;
    int getContextSize() const;
    void startCompletion(const char *query);
    // Next piece of the reply (possibly empty), or nullopt when the reply is finished.
    std::optional<std::string> completionLoop();
    // Ends the turn, keeping whatever was generated. A no-op when the turn already ended.
    void stopCompletion();
    // The only call that is safe from another thread. Prompt processing is aborted
    // straight away; generation stops at the next token.
    void requestStop();
    std::string benchModel(int pp, int tg, int pl, int nr);
    ~LLMInference();

private:
    llama_model *_model = nullptr;
    llama_context *_ctx = nullptr;
    llama_sampler *_sampler = nullptr;
    llama_batch _batch = {};
    llama_token _currToken = 0;

    std::vector<chatformat::Message> _messages;
    std::vector<llama_token> _promptTokens;
    std::string _response;
    std::string _cacheResponseTokens;
    std::string _chatTemplate;
    bool _storeChats = true;

    // Text the KV cache stands for. Each turn renders the conversation again and
    // decodes only what follows this prefix instead of re-feeding the whole history.
    std::string _kvText;
    // Text of the batch waiting to be decoded; appended to _kvText once it has been.
    std::string _pendingText;
    // Where the current reply starts in _kvText.
    size_t _kvReplyStart = 0;
    bool _turnActive = false;
    // Read by the abort callback on the decoding thread.
    bool _decodingPrompt = false;
    std::atomic<bool> _stopRequested{false};

    int64_t _responseGenerationTime = 0;
    int _responseNumTokens = 0; // excludes the first one, which is part of the prompt decode
    int _nCtxUsed = 0;

    llama_batch g_batch;

    void _clearKv();
    int _kvLength() const;
    void _preparePrompt();
    bool _trimHistory(size_t maxTokens);

    // Most recent WARN/ERROR line emitted by ggml/llama.cpp's internal logger, captured via
    // llama_log_set() so the real reason llama_model_load_from_file()/llama_init_from_model()
    // returned null (unsupported arch, corrupt file, alloc failure, etc.) can be surfaced in the
    // exception message instead of the generic "loadModel() failed" with no detail.
    static std::string _lastErrorLog;
    static std::string _takeLastError();
    static void _logCallback(ggml_log_level level, const char *text, void *userData);
};

#endif // LLMINFERENCE_H
