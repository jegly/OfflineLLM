#include "gguf.h"
#include <jni.h>
#include <string>

extern "C" JNIEXPORT jlong JNICALL
Java_com_jegly_offlineLLM_smollm_GGUFReader_getGGUFContextNativeHandle(JNIEnv* env, jobject thiz, jstring modelPath) {
    jboolean         isCopy        = true;
    const char*      modelPathCStr = env->GetStringUTFChars(modelPath, &isCopy);
    gguf_init_params initParams    = { .no_alloc = true, .ctx = nullptr };
    gguf_context*    ggufContext   = gguf_init_from_file(modelPathCStr, initParams);
    env->ReleaseStringUTFChars(modelPath, modelPathCStr);
    return reinterpret_cast<jlong>(ggufContext);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_jegly_offlineLLM_smollm_GGUFReader_getContextSize(JNIEnv* env, jobject thiz, jlong nativeHandle) {
    gguf_context* ggufContext       = reinterpret_cast<gguf_context*>(nativeHandle);
    int64_t       architectureKeyId = gguf_find_key(ggufContext, "general.architecture");
    if (architectureKeyId == -1 || gguf_get_kv_type(ggufContext, architectureKeyId) != GGUF_TYPE_STRING)
        return -1;
    std::string architecture       = gguf_get_val_str(ggufContext, architectureKeyId);
    std::string contextLengthKey   = architecture + ".context_length";
    int64_t     contextLengthKeyId = gguf_find_key(ggufContext, contextLengthKey.c_str());
    if (contextLengthKeyId == -1)
        return -1;
    // The typed getters abort the process on a type mismatch.
    switch (gguf_get_kv_type(ggufContext, contextLengthKeyId)) {
        case GGUF_TYPE_UINT32: return gguf_get_val_u32(ggufContext, contextLengthKeyId);
        case GGUF_TYPE_INT32:  return gguf_get_val_i32(ggufContext, contextLengthKeyId);
        case GGUF_TYPE_UINT64: return (jlong) gguf_get_val_u64(ggufContext, contextLengthKeyId);
        default:               return -1;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_jegly_offlineLLM_smollm_GGUFReader_getChatTemplate(JNIEnv* env, jobject thiz, jlong nativeHandle) {
    gguf_context* ggufContext       = reinterpret_cast<gguf_context*>(nativeHandle);
    int64_t       chatTemplateKeyId = gguf_find_key(ggufContext, "tokenizer.chat_template");
    std::string   chatTemplate;
    if (chatTemplateKeyId == -1 || gguf_get_kv_type(ggufContext, chatTemplateKeyId) != GGUF_TYPE_STRING) {
        chatTemplate = "";
    } else {
        chatTemplate = gguf_get_val_str(ggufContext, chatTemplateKeyId);
    }
    return env->NewStringUTF(chatTemplate.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_jegly_offlineLLM_smollm_GGUFReader_closeNative(JNIEnv* env, jobject thiz, jlong nativeHandle) {
    gguf_free(reinterpret_cast<gguf_context*>(nativeHandle));
}
