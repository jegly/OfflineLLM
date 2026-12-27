#ifndef CHATFORMAT_H
#define CHATFORMAT_H

#include <cstddef>
#include <string>
#include <vector>

// Prompt formatting and streaming-text helpers. Kept free of JNI and of any model
// state so they can be exercised on a desktop.
namespace chatformat {

struct Message {
    std::string role; // "system" | "user" | "assistant"
    std::string content;
};

// Renders a conversation with the model's chat template. Uses llama.cpp's built-in
// template matcher, adds Gemma 4 (which that matcher does not recognise), and falls
// back to plain "role: content" lines for anything else.
std::string format(const std::string &chatTemplate, const std::vector<Message> &messages,
                   bool addAssistantPrefix);

// The rendered conversation up to and including the part of the last reply that has been
// decoded, i.e. what the KV cache stands for in the template's own words. Templates put
// their own whitespace around a reply, so the text that was literally decoded is often not
// a prefix of the next prompt while this is. Empty if the two can't be matched up.
std::string renderedUpTo(const std::string &chatTemplate, const std::vector<Message> &messages,
                         const std::string &decoded);

// Moves every complete UTF-8 character out of `pending` and returns them. A character
// still waiting for bytes stays in `pending`; bytes that can never become valid are
// replaced with U+FFFD, so one bad byte can't hold back the rest of the reply.
std::string takeCompleteUtf8(std::string &pending);

// Position of the first turn marker at or after `from`, or npos.
size_t findTurnMarker(const std::string &text, size_t from);

// Longest marker findTurnMarker() looks for.
size_t maxTurnMarkerLength();

std::string trim(const std::string &text);

} // namespace chatformat

#endif // CHATFORMAT_H
