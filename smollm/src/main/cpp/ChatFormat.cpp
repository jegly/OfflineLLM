#include "ChatFormat.h"
#include "llama.h"
#include <algorithm>
#include <cstdint>

namespace chatformat {

static const char *const WHITESPACE = " \t\n\v\f\r";

// Turn-boundary safety net for models whose EOG token detection misses. Plain-text
// stops like "###" are deliberately absent: they truncated replies containing
// markdown headings.
static const std::vector<std::string> TURN_MARKERS = {
    "<turn|", "<|turn>", "<|turn_end|>", "<turn_end|>", "<start_of_turn>", "<end_of_turn>"
};

std::string
trim(const std::string &text) {
    const size_t start = text.find_first_not_of(WHITESPACE);
    if (start == std::string::npos) return "";
    return text.substr(start, text.find_last_not_of(WHITESPACE) - start + 1);
}

static std::string
formatGemma4(const std::string &chatTemplate, const std::vector<Message> &messages,
             bool addAssistantPrefix) {
    // Some Gemma 4 sizes are prompted with an empty thought block when thinking is off;
    // their template carries it literally. Past replies get it too, because it is what
    // the KV cache holds for them, which lets the next turn extend the cache.
    const std::string emptyThought =
        chatTemplate.find("<|channel>thought\\n<channel|>") != std::string::npos
            ? "<|channel>thought\n<channel|>" : "";

    std::string out;
    for (const Message &message : messages) {
        const bool isAssistant = message.role == "assistant";
        out += "<|turn>" + (isAssistant ? std::string("model") : message.role) + "\n";
        if (isAssistant) out += emptyThought;
        out += trim(message.content) + "<turn|>\n";
    }
    if (addAssistantPrefix) {
        out += "<|turn>model\n" + emptyThought;
    }
    return out;
}

std::string
format(const std::string &chatTemplate, const std::vector<Message> &messages,
       bool addAssistantPrefix) {
    if (chatTemplate.find("<|turn>") != std::string::npos) {
        return formatGemma4(chatTemplate, messages, addAssistantPrefix);
    }

    std::vector<llama_chat_message> raw;
    raw.reserve(messages.size());
    for (const Message &message : messages) {
        raw.push_back({message.role.c_str(), message.content.c_str()});
    }

    const int32_t length = llama_chat_apply_template(chatTemplate.c_str(), raw.data(), raw.size(),
                                                     addAssistantPrefix, nullptr, 0);
    if (length >= 0) {
        std::string out(length, '\0');
        llama_chat_apply_template(chatTemplate.c_str(), raw.data(), raw.size(),
                                  addAssistantPrefix, &out[0], length);
        return out;
    }

    std::string out;
    for (const Message &message : messages) {
        out += message.role + ": " + message.content + "\n";
    }
    if (addAssistantPrefix) {
        out += "assistant:";
    }
    return out;
}

std::string
renderedUpTo(const std::string &chatTemplate, const std::vector<Message> &messages,
             const std::string &decoded) {
    const std::string reply = trim(messages.back().content);
    const std::string rendered = format(chatTemplate, messages, false);
    const size_t start = rendered.rfind(reply);
    if (reply.empty() || start == std::string::npos) return "";

    const size_t text = decoded.find_first_not_of(WHITESPACE);
    std::string known = text == std::string::npos ? "" : decoded.substr(text);
    if (reply.compare(0, known.size(), known) != 0) known = trim(known);
    if (reply.compare(0, known.size(), known) != 0) return "";
    return rendered.substr(0, start + known.size());
}

std::string
takeCompleteUtf8(std::string &pending) {
    std::string out;
    size_t i = 0;
    while (i < pending.size()) {
        const auto lead = (uint8_t) pending[i];
        size_t length;
        if (lead < 0x80) length = 1;
        else if (lead >= 0xC2 && lead <= 0xDF) length = 2;
        else if ((lead & 0xF0) == 0xE0) length = 3;
        else if (lead >= 0xF0 && lead <= 0xF4) length = 4;
        else length = 0;

        size_t have = length > 0 ? 1 : 0;
        while (have > 0 && have < length && i + have < pending.size()
               && ((uint8_t) pending[i + have] & 0xC0) == 0x80) {
            have++;
        }

        if (length > 0 && have == length) {
            out.append(pending, i, length);
            i += length;
        } else if (length > 0 && i + have == pending.size()) {
            break; // incomplete, more bytes may follow
        } else {
            out += "\xEF\xBF\xBD";
            i += std::max<size_t>(have, 1);
        }
    }
    pending.erase(0, i);
    return out;
}

size_t
findTurnMarker(const std::string &text, size_t from) {
    size_t first = std::string::npos;
    for (const std::string &marker : TURN_MARKERS) {
        first = std::min(first, text.find(marker, from));
    }
    return first;
}

size_t
maxTurnMarkerLength() {
    size_t longest = 0;
    for (const std::string &marker : TURN_MARKERS) {
        longest = std::max(longest, marker.size());
    }
    return longest;
}

} // namespace chatformat
