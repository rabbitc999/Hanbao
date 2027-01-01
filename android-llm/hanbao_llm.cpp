// 憨包本机大模型推理桥：把 llama.cpp 的 C API 包成几个 JNI 方法给 Kotlin 用。
//
// 设计取舍：
//   - 一次只加载一个模型（手机内存有限），handle 由 Kotlin 侧单例持有并串行调用；
//   - 每次生成都清空 KV 缓存，把完整拼好的 ChatML 提示词整个 decode，不做跨轮缓存，
//     逻辑简单、换模型/换上下文不会带脏状态，代价是每轮重算提示词；
//   - 提示词与结果都走 byte[]（标准 UTF-8）：JNI 的 NewStringUTF 是 modified UTF-8，
//     四字节字符（emoji 等）会坏，统一用字节数组避坑；
//   - 采样用 llama.cpp common 的 common_sampler，参数与 CLI 口径一致。
#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "common.h"
#include "ggml-backend.h"
#include "llama.h"
#include "sampling.h"

namespace {

constexpr const char * TAG = "HanbaoLlm";

void android_log_callback(enum ggml_log_level level, const char * text, void * /*user_data*/) {
    if (text == nullptr) return;
    int prio = ANDROID_LOG_DEBUG;
    switch (level) {
        case GGML_LOG_LEVEL_ERROR: prio = ANDROID_LOG_ERROR; break;
        case GGML_LOG_LEVEL_WARN:  prio = ANDROID_LOG_WARN;  break;
        case GGML_LOG_LEVEL_INFO:  prio = ANDROID_LOG_INFO;  break;
        default:                   prio = ANDROID_LOG_DEBUG; break;
    }
    __android_log_print(prio, TAG, "%s", text);
}

struct LlmHandle {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
};

std::once_flag g_init_once;
std::mutex g_gen_mutex;  // 加载 / 释放 / 生成三者互斥，同一时刻只跑一件事
std::atomic<bool> g_cancel{false};
std::string g_last_error;

void set_error(const std::string & msg) {
    g_last_error = msg;
    __android_log_print(ANDROID_LOG_ERROR, TAG, "%s", msg.c_str());
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_rabbitc_hanbao_core_local_LocalLlmNative_nativeInit(
        JNIEnv * env, jobject /*thiz*/, jstring jlib_dir) {
    const char * lib_dir_chars = env->GetStringUTFChars(jlib_dir, nullptr);
    std::string lib_dir(lib_dir_chars != nullptr ? lib_dir_chars : "");
    env->ReleaseStringUTFChars(jlib_dir, lib_dir_chars);
    std::call_once(g_init_once, [&]() {
        llama_log_set(android_log_callback, nullptr);
        // 动态后端（ggml-cpu 各指令集变体）都在 nativeLibraryDir 里，按目录整体加载。
        if (!lib_dir.empty()) {
            ggml_backend_load_all_from_path(lib_dir.c_str());
        }
        llama_backend_init();
        __android_log_print(ANDROID_LOG_INFO, TAG, "backend ready, lib dir: %s", lib_dir.c_str());
    });
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_com_rabbitc_hanbao_core_local_LocalLlmNative_nativeSystemInfo(
        JNIEnv * env, jobject /*thiz*/) {
    const char * info = llama_print_system_info();
    return env->NewStringUTF(info != nullptr ? info : "");
}

JNIEXPORT jlong JNICALL
Java_com_rabbitc_hanbao_core_local_LocalLlmNative_nativeLoad(
        JNIEnv * env, jobject /*thiz*/, jstring jpath, jint n_ctx, jint n_threads) {
    std::lock_guard<std::mutex> lock(g_gen_mutex);

    const char * path_chars = env->GetStringUTFChars(jpath, nullptr);
    std::string path(path_chars != nullptr ? path_chars : "");
    env->ReleaseStringUTFChars(jpath, path_chars);

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;  // 只走 CPU：Android 上没有编 GPU/加速后端

    llama_model * model = llama_model_load_from_file(path.c_str(), mp);
    if (model == nullptr) {
        set_error("模型加载失败：" + path);
        return 0;
    }

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = n_ctx > 0 ? (uint32_t) n_ctx : 4096u;
    cp.n_batch = 512;
    cp.n_ubatch = 512;
    cp.n_seq_max = 1;
    cp.n_threads = n_threads > 0 ? n_threads : 4;
    cp.n_threads_batch = cp.n_threads;
    cp.no_perf = true;

    llama_context * ctx = llama_init_from_model(model, cp);
    if (ctx == nullptr) {
        llama_model_free(model);
        set_error("上下文创建失败（内存不足？）");
        return 0;
    }

    auto * handle = new LlmHandle();
    handle->model = model;
    handle->ctx = ctx;
    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT void JNICALL
Java_com_rabbitc_hanbao_core_local_LocalLlmNative_nativeFree(
        JNIEnv * /*env*/, jobject /*thiz*/, jlong handle) {
    auto * h = reinterpret_cast<LlmHandle *>(handle);
    if (h == nullptr) return;
    {
        std::lock_guard<std::mutex> lock(g_gen_mutex);
        if (h->ctx != nullptr) {
            llama_free(h->ctx);
            h->ctx = nullptr;
        }
        if (h->model != nullptr) {
            llama_model_free(h->model);
            h->model = nullptr;
        }
    }
    delete h;
}

JNIEXPORT void JNICALL
Java_com_rabbitc_hanbao_core_local_LocalLlmNative_nativeStop(
        JNIEnv * /*env*/, jobject /*thiz*/, jlong /*handle*/) {
    g_cancel.store(true);
}

// 生成一次回复：prompt 是完整 ChatML 文本的 UTF-8 字节；返回生成的原始字节（可能含 <think>）。
// 返回 null 表示失败或被取消且没有产出任何字符；具体原因用 nativeLastError 取。
JNIEXPORT jbyteArray JNICALL
Java_com_rabbitc_hanbao_core_local_LocalLlmNative_nativeComplete(
        JNIEnv * env, jobject /*thiz*/, jlong handle, jbyteArray jprompt,
        jint max_tokens, jfloat temperature, jfloat top_p, jint top_k,
        jfloat repeat_penalty, jint seed) {
    auto * h = reinterpret_cast<LlmHandle *>(handle);
    if (h == nullptr || h->ctx == nullptr) {
        set_error("模型尚未加载");
        return nullptr;
    }

    std::lock_guard<std::mutex> lock(g_gen_mutex);
    g_cancel.store(false);
    g_last_error.clear();

    const jsize prompt_len = env->GetArrayLength(jprompt);
    std::string prompt((size_t) prompt_len, '\0');
    if (prompt_len > 0) {
        env->GetByteArrayRegion(jprompt, 0, prompt_len, reinterpret_cast<jbyte *>(prompt.data()));
    }

    const llama_vocab * vocab = llama_model_get_vocab(h->model);
    const int n_ctx = (int) llama_n_ctx(h->ctx);

    // ---- 分词 ----
    int n = llama_tokenize(vocab, prompt.data(), (int32_t) prompt.size(), nullptr, 0, false, true);
    if (n < 0) n = -n;
    if (n <= 0) {
        set_error("提示词分词失败");
        return nullptr;
    }
    std::vector<llama_token> tokens((size_t) n);
    n = llama_tokenize(vocab, prompt.data(), (int32_t) prompt.size(), tokens.data(), n, false, true);
    if (n <= 0) {
        set_error("提示词分词失败");
        return nullptr;
    }
    tokens.resize((size_t) n);

    // 上下文放不下时只保留尾部（Kotlin 侧已按预算裁过历史，这里兜底防崩）。
    const int budget = std::max(64, n_ctx - (int) max_tokens - 8);
    if ((int) tokens.size() > budget) {
        tokens.erase(tokens.begin(), tokens.end() - budget);
    }

    llama_memory_clear(llama_get_memory(h->ctx), true);

    common_batch batch(h->ctx);
    const int n_batch = 512;
    const int n_prompt = (int) tokens.size();
    for (int i = 0; i < n_prompt; i += n_batch) {
        const int cur = std::min(n_batch, n_prompt - i);
        batch.clear();
        for (int j = 0; j < cur; ++j) {
            batch.add(tokens[(size_t) (i + j)], (llama_pos) (i + j), 0, i + j == n_prompt - 1);
        }
        if (llama_process(h->ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) {
            set_error("提示词推理失败（可能内存不足）");
            return nullptr;
        }
    }

    // ---- 采样参数 ----
    common_params_sampling sparams;
    sparams.seed = (uint32_t) seed;
    sparams.temp = temperature;
    sparams.top_p = top_p;
    sparams.top_k = top_k;
    sparams.min_p = 0.0f;
    sparams.penalty_repeat = repeat_penalty;
    sparams.penalty_last_n = 64;
    sparams.no_perf = true;
    common_sampler * smpl = common_sampler_init(h->model, sparams);
    if (smpl == nullptr) {
        set_error("采样器初始化失败");
        return nullptr;
    }

    // ---- 逐 token 生成 ----
    std::string out;
    out.reserve(1024);
    llama_pos pos = (llama_pos) n_prompt;
    bool aborted = false;
    for (int i = 0; i < (int) max_tokens; ++i) {
        if (g_cancel.load()) {
            aborted = true;
            break;
        }
        const llama_token id = common_sampler_sample(smpl, h->ctx, -1);
        if (id < 0 || llama_vocab_is_eog(vocab, id)) break;
        common_sampler_accept(smpl, id, true);
        out += common_token_to_piece(h->ctx, id);
        if (i + 1 >= (int) max_tokens) break;
        batch.clear();
        batch.add(id, pos, 0, true);
        if (llama_process(h->ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) {
            set_error("生成过程推理失败（可能内存不足）");
            break;
        }
        pos++;
    }
    common_sampler_free(smpl);

    if (aborted && out.empty()) return nullptr;

    jbyteArray result = env->NewByteArray((jsize) out.size());
    if (result != nullptr && !out.empty()) {
        env->SetByteArrayRegion(
                result, 0, (jsize) out.size(), reinterpret_cast<const jbyte *>(out.data()));
    }
    return result;
}

JNIEXPORT jstring JNICALL
Java_com_rabbitc_hanbao_core_local_LocalLlmNative_nativeLastError(
        JNIEnv * env, jobject /*thiz*/) {
    return env->NewStringUTF(g_last_error.c_str());
}

}  // extern "C"
