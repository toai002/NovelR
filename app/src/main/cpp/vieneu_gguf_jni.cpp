#include <jni.h>
#include <android/log.h>
#include "audiocpp.h"

#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#define LOG_TAG "VieNeuGgufJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct NativeVieNeuContext {
    std::mutex mutex;
    audiocpp_registry * registry = nullptr;
    audiocpp_model * model = nullptr;
    audiocpp_session * session = nullptr;

    ~NativeVieNeuContext() {
        if (session) {
            audiocpp_session_free(session);
            session = nullptr;
        }
        if (model) {
            audiocpp_model_free(model);
            model = nullptr;
        }
        if (registry) {
            audiocpp_registry_free(registry);
            registry = nullptr;
        }
    }
};

std::string jstringToStdString(JNIEnv * env, jstring jstr) {
    if (!jstr) return {};
    const char * chars = env->GetStringUTFChars(jstr, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return out;
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_novelr_reader_service_vieneu_VieNeuGgufBridge_nativeInit(
    JNIEnv * env,
    jobject /* thiz */,
    jstring jModelPath,
    jint threads
) {
    const std::string modelPath = jstringToStdString(env, jModelPath);
    if (modelPath.empty()) {
        LOGE("nativeInit: empty model path");
        return 0;
    }

    auto * ctx = new NativeVieNeuContext();

    audiocpp_status st = audiocpp_registry_create(nullptr, &ctx->registry);
    if (st != AUDIOCPP_OK || !ctx->registry) {
        LOGE("audiocpp_registry_create failed (%d): %s", static_cast<int>(st), audiocpp_last_error());
        delete ctx;
        return 0;
    }

    audiocpp_model_config modelCfg{};
    modelCfg.family_hint = "vieneu_v3_turbo";
    modelCfg.config_id = nullptr;
    modelCfg.weight_id = nullptr;
    modelCfg.model_spec_override = nullptr;

    st = audiocpp_model_load(ctx->registry, modelPath.c_str(), &modelCfg, nullptr, &ctx->model);
    if (st != AUDIOCPP_OK || !ctx->model) {
        LOGE("audiocpp_model_load failed (%d): %s", static_cast<int>(st), audiocpp_last_error());
        delete ctx;
        return 0;
    }

    audiocpp_backend_config backendCfg{};
    backendCfg.backend = "cpu";
    backendCfg.device = 0;
    backendCfg.threads = threads > 0 ? threads : 3;

    audiocpp_options * sessionOpts = audiocpp_options_create();
    if (sessionOpts) {
        audiocpp_options_set(sessionOpts, "vieneu_v3_turbo.voice_prompt_cache_slots", "4");
        audiocpp_options_set(sessionOpts, "vieneu_v3_turbo.weight_type", "native");
    }

    st = audiocpp_session_create(
        ctx->model,
        "tts",
        "offline",
        &backendCfg,
        sessionOpts,
        &ctx->session
    );
    if (sessionOpts) {
        audiocpp_options_free(sessionOpts);
    }

    if (st != AUDIOCPP_OK || !ctx->session) {
        LOGE("audiocpp_session_create failed (%d): %s", static_cast<int>(st), audiocpp_last_error());
        delete ctx;
        return 0;
    }

    LOGI("Initialized native VieNeu GGUF Q4_K session (threads=%d, path=%s)", backendCfg.threads, modelPath.c_str());
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_novelr_reader_service_vieneu_VieNeuGgufBridge_nativeSynthesize(
    JNIEnv * env,
    jobject /* thiz */,
    jlong handle,
    jstring jPhonemes,
    jstring jSpeakerEmbCsv,
    jstring jRefCodesCsv,
    jfloat temperature,
    jint topK,
    jfloat topP,
    jfloat repetitionPenalty
) {
    if (handle == 0) return nullptr;
    auto * ctx = reinterpret_cast<NativeVieNeuContext *>(handle);

    const std::string phonemes = jstringToStdString(env, jPhonemes);
    const std::string spkCsv = jstringToStdString(env, jSpeakerEmbCsv);
    const std::string refCodesCsv = jstringToStdString(env, jRefCodesCsv);
    if (phonemes.empty()) return nullptr;

    std::lock_guard<std::mutex> lock(ctx->mutex);
    if (!ctx->session) return nullptr;

    audiocpp_request * req = audiocpp_request_create();
    if (!req) return nullptr;

    audiocpp_request_set_text(req, phonemes.c_str(), nullptr);
    if (!spkCsv.empty()) {
        audiocpp_request_set_option(req, "speaker_embedding", spkCsv.c_str());
    }
    if (!refCodesCsv.empty()) {
        audiocpp_request_set_option(req, "reference_codes", refCodesCsv.c_str());
    }

    char buf[64];
    std::snprintf(buf, sizeof(buf), "%.3f", static_cast<double>(temperature));
    audiocpp_request_set_option(req, "temperature", buf);

    std::snprintf(buf, sizeof(buf), "%d", static_cast<int>(topK));
    audiocpp_request_set_option(req, "top_k", buf);

    std::snprintf(buf, sizeof(buf), "%.3f", static_cast<double>(topP));
    audiocpp_request_set_option(req, "top_p", buf);

    std::snprintf(buf, sizeof(buf), "%.3f", static_cast<double>(repetitionPenalty));
    audiocpp_request_set_option(req, "repetition_penalty", buf);

    audiocpp_request_set_option(req, "repetition_window", "64");
    audiocpp_request_set_option(req, "auto_frame_cap", "true");
    audiocpp_request_set_option(req, "babble_retries", "1");

    audiocpp_result * res = nullptr;
    audiocpp_status st = audiocpp_session_run(ctx->session, req, &res);
    audiocpp_request_free(req);

    if (st != AUDIOCPP_OK || !res) {
        LOGE("audiocpp_session_run failed (%d): %s", static_cast<int>(st), audiocpp_last_error());
        return nullptr;
    }

    const float * samples = nullptr;
    size_t frames = 0;
    int sampleRate = 0;
    int channels = 0;
    st = audiocpp_result_audio(res, &samples, &frames, &sampleRate, &channels);
    if (st != AUDIOCPP_OK || !samples || frames == 0 || channels <= 0) {
        LOGE("audiocpp_result_audio failed (%d): %s", static_cast<int>(st), audiocpp_last_error());
        audiocpp_result_free(res);
        return nullptr;
    }

    std::vector<float> mono(frames);
    if (channels >= 2) {
        for (size_t i = 0; i < frames; ++i) {
            const size_t base = i * static_cast<size_t>(channels);
            mono[i] = 0.5f * (samples[base] + samples[base + 1]);
        }
    } else {
        std::memcpy(mono.data(), samples, frames * sizeof(float));
    }

    audiocpp_result_free(res);

    jfloatArray outArr = env->NewFloatArray(static_cast<jsize>(frames));
    if (!outArr) return nullptr;
    env->SetFloatArrayRegion(outArr, 0, static_cast<jsize>(frames), mono.data());
    return outArr;
}

extern "C" JNIEXPORT void JNICALL
Java_com_novelr_reader_service_vieneu_VieNeuGgufBridge_nativeRelease(
    JNIEnv * /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle == 0) return;
    auto * ctx = reinterpret_cast<NativeVieNeuContext *>(handle);
    {
        std::lock_guard<std::mutex> lock(ctx->mutex);
        // Wait for any in-flight run to finish before destroying context
    }
    delete ctx;
    LOGI("Released native VieNeu GGUF Q4_K session");
}
