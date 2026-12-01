#include <jni.h>
#include <android/log.h>
#include <chrono>
#include "llama.h"
#include "ggml-backend.h"
#include <algorithm>
#include <cctype>
#include <mutex>
#include <regex>
#include <string>
#include <vector>

struct BonsaiHandle {
    llama_model * model = nullptr;
    uint32_t context_size = 2048;
    int threads = 4;
    bool opencl = false;
    std::string acceleration_status;
    std::mutex metrics_mutex;
    int last_prompt_tokens = 0;
    int last_generated_tokens = 0;
    long long last_context_create_ms = 0;
    long long last_prompt_ms = 0;
    long long last_generation_ms = 0;
};

static std::mutex model_log_mutex;
static std::string model_load_log;

static void capture_model_log(enum ggml_log_level, const char * message, void *) {
    if (!message) return;
    std::lock_guard<std::mutex> lock(model_log_mutex);
    model_load_log.append(message);
}

static void throw_java(JNIEnv * env, const char * message) {
    jclass type = env->FindClass("java/lang/IllegalStateException");
    if (type) env->ThrowNew(type, message);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_shev_agent_model_BonsaiJni_nativeLoad(JNIEnv * env, jclass, jstring model_path, jstring runtime_dir, jint context_size, jint threads) {
    const char * path = env->GetStringUTFChars(model_path, nullptr);
    if (!path) return 0;
    const char * runtime = env->GetStringUTFChars(runtime_dir, nullptr);
    if (!runtime) { env->ReleaseStringUTFChars(model_path, path); return 0; }
    llama_backend_init();
    ggml_backend_load_all_from_path(runtime);
    env->ReleaseStringUTFChars(runtime_dir, runtime);
    bool has_opencl = false;
    for (size_t i = 0; i < ggml_backend_reg_count(); ++i) {
        auto reg = ggml_backend_reg_get(i);
        const char * name = ggml_backend_reg_name(reg);
        if (!name || ggml_backend_reg_dev_count(reg) <= 0) continue;
        std::string normalized(name);
        std::transform(normalized.begin(), normalized.end(), normalized.begin(),
            [](unsigned char ch) { return static_cast<char>(std::toupper(ch)); });
        if (normalized.find("OPENCL") != std::string::npos) { has_opencl = true; break; }
    }
    {
        std::lock_guard<std::mutex> lock(model_log_mutex);
        model_load_log.clear();
    }
    llama_log_set(capture_model_log, nullptr);
    auto params = llama_model_default_params();
    params.n_gpu_layers = has_opencl ? -1 : 0;
    llama_model * model = llama_model_load_from_file(path, params);
    if (!model && has_opencl) {
        params.n_gpu_layers = 0;
        model = llama_model_load_from_file(path, params);
        has_opencl = false;
    }
    env->ReleaseStringUTFChars(model_path, path);
    if (!model) {
        throw_java(env, "Не удалось загрузить веса Bonsai.");
        return 0;
    }
    auto * handle = new BonsaiHandle();
    handle->model = model;
    handle->context_size = static_cast<uint32_t>(context_size);
    handle->threads = std::max(1, static_cast<int>(threads));
    handle->opencl = has_opencl;
    std::string load_log;
    {
        std::lock_guard<std::mutex> lock(model_log_mutex);
        load_log = model_load_log;
    }
    std::smatch offload_match;
    const std::regex offload_pattern("offloaded ([0-9]+)/([0-9]+) layers to GPU");
    if (has_opencl && std::regex_search(load_log, offload_match, offload_pattern) && std::stoi(offload_match[1].str()) > 0) {
        handle->acceleration_status = "GPU OpenCL: выгружено " + offload_match[1].str() + "/" +
            offload_match[2].str() + " слоёв; CPU-потоков: " + std::to_string(handle->threads);
    } else if (has_opencl) {
        handle->acceleration_status = "OpenCL-устройство найдено, но выгрузка слоёв модели на GPU не подтверждена; CPU-потоков: " +
            std::to_string(handle->threads) + ". Возможна несовместимость квантования.";
    } else {
        handle->acceleration_status = "CPU-режим: OpenCL GPU недоступен; CPU-потоков: " + std::to_string(handle->threads);
    }
    return reinterpret_cast<jlong>(handle);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_shev_agent_model_BonsaiJni_nativeGenerate(JNIEnv * env, jclass, jlong raw, jstring prompt, jint max_tokens) {
    auto * handle = reinterpret_cast<BonsaiHandle *>(raw);
    if (!handle || !handle->model) {
        throw_java(env, "Bonsai runtime не загружен.");
        return nullptr;
    }
    const char * input = env->GetStringUTFChars(prompt, nullptr);
    if (!input) return nullptr;
    const int32_t input_size = env->GetStringUTFLength(prompt);
    const auto * vocab = llama_model_get_vocab(handle->model);
    std::vector<llama_token> tokens(static_cast<size_t>(input_size) + 32);
    int32_t token_count = llama_tokenize(vocab, input, input_size, tokens.data(),
        static_cast<int32_t>(tokens.size()), true, true);
    if (token_count < 0) {
        tokens.resize(static_cast<size_t>(-token_count));
        token_count = llama_tokenize(vocab, input, input_size, tokens.data(),
            static_cast<int32_t>(tokens.size()), true, true);
    }
    env->ReleaseStringUTFChars(prompt, input);
    if (token_count <= 0) {
        throw_java(env, "Не удалось токенизировать запрос Bonsai.");
        return nullptr;
    }
    const int generation_budget = std::clamp(
        static_cast<int>(max_tokens), 1,
        std::max(1, static_cast<int>(handle->context_size / 2)));
    const int max_prompt_tokens = std::max(
        1, static_cast<int>(handle->context_size) - generation_budget - 1);
    if (token_count > max_prompt_tokens) {
        const int drop = token_count - max_prompt_tokens;
        std::move(tokens.begin() + 1 + drop, tokens.begin() + token_count, tokens.begin() + 1);
        token_count = max_prompt_tokens;
    }

    using BonsaiClock = std::chrono::steady_clock;
    const auto context_start = BonsaiClock::now();
    auto context_params = llama_context_default_params();
    context_params.n_ctx = handle->context_size;
    context_params.n_batch = std::min<uint32_t>(handle->context_size, std::max<uint32_t>(256, static_cast<uint32_t>(token_count)));
    context_params.n_ubatch = context_params.n_batch;
    context_params.n_threads = handle->threads;
    context_params.n_threads_batch = handle->threads;
    llama_context * context = llama_init_from_model(handle->model, context_params);
    const auto context_ready = BonsaiClock::now();
    if (!context) {
        __android_log_print(ANDROID_LOG_ERROR, "MegaAgent-Bonsai",
            "context_create_failed context=%u prompt_tokens=%d threads=%d opencl=%d",
            handle->context_size, token_count, handle->threads, handle->opencl ? 1 : 0);
        throw_java(env, "Не удалось создать контекст Bonsai. Освободи память или уменьши контекст.");
        return nullptr;
    }

    std::string result;
    llama_sampler * sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(sampler, llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, 1.0f, 0.0f, 0.0f));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_k(20));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_p(0.95f, 1));
    llama_sampler_chain_add(sampler, llama_sampler_init_min_p(0.05f, 1));
    llama_sampler_chain_add(sampler, llama_sampler_init_temp(1.0f));
    llama_sampler_chain_add(sampler, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    const auto prefill_start = BonsaiClock::now();
    int status = llama_decode(context, llama_batch_get_one(tokens.data(), token_count));
    const auto prefill_done = BonsaiClock::now();
    int generated_tokens = 0;
    const auto generation_start = prefill_done;
    if (status == 0) {
        const int generation_limit = std::max(1, std::min(
            std::clamp(static_cast<int>(max_tokens), 1, 2048),
            static_cast<int>(handle->context_size) - token_count - 1));
        for (int i = 0; i < generation_limit; ++i) {
            const llama_token token = llama_sampler_sample(sampler, context, -1);
            if (llama_vocab_is_eog(vocab, token)) break;
            ++generated_tokens;
            char piece[512];
            int32_t piece_size = llama_token_to_piece(vocab, token, piece, sizeof(piece), 0, true);
            if (piece_size < 0) {
                std::vector<char> large(static_cast<size_t>(-piece_size));
                piece_size = llama_token_to_piece(vocab, token, large.data(), static_cast<int32_t>(large.size()), 0, true);
                if (piece_size > 0) result.append(large.data(), static_cast<size_t>(piece_size));
            } else if (piece_size > 0) {
                result.append(piece, static_cast<size_t>(piece_size));
            }
            if (llama_decode(context, llama_batch_get_one(const_cast<llama_token *>(&token), 1)) != 0) break;
        }
    }
    const auto generation_done = BonsaiClock::now();
    {
        std::lock_guard<std::mutex> metrics_lock(handle->metrics_mutex);
        handle->last_prompt_tokens = token_count;
        handle->last_generated_tokens = generated_tokens;
        handle->last_context_create_ms = std::chrono::duration_cast<std::chrono::milliseconds>(context_ready - context_start).count();
        handle->last_prompt_ms = std::chrono::duration_cast<std::chrono::milliseconds>(prefill_done - prefill_start).count();
        handle->last_generation_ms = std::chrono::duration_cast<std::chrono::milliseconds>(generation_done - generation_start).count();
    }
    llama_sampler_free(sampler);
    llama_free(context);
    const auto cleanup_done = BonsaiClock::now();
    const auto ms = [](BonsaiClock::time_point a, BonsaiClock::time_point b) {
        return std::chrono::duration_cast<std::chrono::milliseconds>(b - a).count();
    };
    const double generation_seconds = std::max(0.001, ms(generation_start, generation_done) / 1000.0);
    __android_log_print(ANDROID_LOG_INFO, "MegaAgent-Bonsai",
        "inference context_create_ms=%lld prefill_ms=%lld generation_ms=%lld cleanup_ms=%lld prompt_tokens=%d output_tokens=%d output_tokens_per_sec=%.2f token_limit=%d context=%u threads=%d opencl=%d decode_status=%d",
        static_cast<long long>(ms(context_start, context_ready)),
        static_cast<long long>(ms(prefill_start, prefill_done)),
        static_cast<long long>(ms(generation_start, generation_done)),
        static_cast<long long>(ms(generation_done, cleanup_done)),
        token_count, generated_tokens, generated_tokens / generation_seconds,
        max_tokens, handle->context_size, handle->threads, handle->opencl ? 1 : 0, status);
    if (status != 0) {
        throw_java(env, "Ошибка декодирования Bonsai.");
        return nullptr;
    }
    return env->NewStringUTF(result.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_shev_agent_model_BonsaiJni_nativeRuntimeInfo(JNIEnv * env, jclass, jlong raw) {
    auto * handle = reinterpret_cast<BonsaiHandle *>(raw);
    if (!handle) return env->NewStringUTF("Bonsai runtime не загружен.");
    std::string report;
    {
        std::lock_guard<std::mutex> metrics_lock(handle->metrics_mutex);
        const double generation_tps = handle->last_generation_ms > 0
            ? 1000.0 * handle->last_generated_tokens / handle->last_generation_ms : 0.0;
        report = handle->acceleration_status +
            "; последний запрос: context=" + std::to_string(handle->last_context_create_ms) +
            " мс, prompt=" + std::to_string(handle->last_prompt_tokens) + " токенов/" +
            std::to_string(handle->last_prompt_ms) + " мс, ответ=" +
            std::to_string(handle->last_generated_tokens) + " токенов/" +
            std::to_string(handle->last_generation_ms) + " мс (" +
            std::to_string(generation_tps) + " ток/с)";
    }
    return env->NewStringUTF(report.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_shev_agent_model_BonsaiJni_nativeRelease(JNIEnv *, jclass, jlong raw) {
    auto * handle = reinterpret_cast<BonsaiHandle *>(raw);
    if (!handle) return;
    if (handle->model) llama_model_free(handle->model);
    delete handle;
}
