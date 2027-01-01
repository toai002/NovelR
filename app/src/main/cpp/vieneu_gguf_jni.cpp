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

void appendStereoToMono(const float * samples, size_t frames, int channels, std::vector<float> & dst) {
    if (!samples || frames == 0 || channels <= 0) return;
    const size_t oldSize = dst.size();
    dst.resize(oldSize + frames);
    float * out = dst.data() + oldSize;
    if (channels >= 2) {
        for (size_t i = 0; i < frames; ++i) {
            const size_t base = i * static_cast<size_t>(channels);
            out[i] = 0.5f * (samples[base] + samples[base + 1]);
        }
    } else {
        std::memcpy(out, samples, frames * sizeof(float));
    }
}

audiocpp_request * buildTtsRequest(
    const std::string & phonemes,
    const std::string & spkCsv,
    const std::string & refCodesCsv,
    float temperature,
    int topK,
    float topP,
    float repetitionPenalty
) {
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

    std::snprintf(buf, sizeof(buf), "%d", topK);
    audiocpp_request_set_option(req, "top_k", buf);

    std::snprintf(buf, sizeof(buf), "%.3f", static_cast<double>(topP));
    audiocpp_request_set_option(req, "top_p", buf);

    std::snprintf(buf, sizeof(buf), "%.3f", static_cast<double>(repetitionPenalty));
    audiocpp_request_set_option(req, "repetition_penalty", buf);

    audiocpp_request_set_option(req, "repetition_window", "64");
    audiocpp_request_set_option(req, "auto_frame_cap", "true");
    audiocpp_request_set_option(req, "babble_retries", "1");
    return req;
}

struct StreamCallbackState {
    JNIEnv * env = nullptr;
    jobject callbackObj = nullptr;
    jmethodID onChunkMid = nullptr;
    size_t minChunkSamples = 15360; // ~320ms at 48kHz
    std::vector<float> pendingMono;
    size_t totalEmitted = 0;
    bool cancelled = false;
};

void flushPendingChunk(StreamCallbackState & st) {
    if (st.cancelled || st.pendingMono.empty() || !st.env || !st.callbackObj || !st.onChunkMid) {
        st.pendingMono.clear();
        return;
    }
    jfloatArray jArr = st.env->NewFloatArray(static_cast<jsize>(st.pendingMono.size()));
    if (!jArr) {
        st.cancelled = true;
        st.pendingMono.clear();
        return;
    }
    st.env->SetFloatArrayRegion(jArr, 0, static_cast<jsize>(st.pendingMono.size()), st.pendingMono.data());
    jboolean keepGoing = st.env->CallBooleanMethod(st.callbackObj, st.onChunkMid, jArr);
    st.env->DeleteLocalRef(jArr);
    if (st.env->ExceptionCheck()) {
        st.env->ExceptionClear();
        st.cancelled = true;
    } else if (!keepGoing) {
        st.cancelled = true;
    }
    st.totalEmitted += st.pendingMono.size();
    st.pendingMono.clear();
}

void onNativeStreamEvent(const audiocpp_event * event, void * user_data) {
    auto * st = static_cast<StreamCallbackState *>(user_data);
    if (!st || !event || st->cancelled) return;
    const audiocpp_result * res = audiocpp_event_as_result(event);
    if (!res) return;

    const float * samples = nullptr;
    size_t frames = 0;
    int sr = 0;
    int channels = 0;
    if (audiocpp_result_audio(res, &samples, &frames, &sr, &channels) == AUDIOCPP_OK && samples && frames > 0) {
        appendStereoToMono(samples, frames, channels, st->pendingMono);
        if (st->pendingMono.size() >= st->minChunkSamples) {
            flushPendingChunk(*st);
        }
    }
}

struct CollectAllState {
    std::vector<float> allMono;
};

void onCollectAllEvent(const audiocpp_event * event, void * user_data) {
    auto * st = static_cast<CollectAllState *>(user_data);
    if (!st || !event) return;
    const audiocpp_result * res = audiocpp_event_as_result(event);
    if (!res) return;

    const float * samples = nullptr;
    size_t frames = 0;
    int sr = 0;
    int channels = 0;
    if (audiocpp_result_audio(res, &samples, &frames, &sr, &channels) == AUDIOCPP_OK && samples && frames > 0) {
        appendStereoToMono(samples, frames, channels, st->allMono);
    }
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

    // Create streaming session so both low-latency True Streaming (~0.3s first audio)
    // and one-shot background prefetch share ONE single KV-cache/graph arena in RAM.
    st = audiocpp_session_create(
        ctx->model,
        "tts",
        "streaming",
        &backendCfg,
        sessionOpts,
        &ctx->session
    );
    if (sessionOpts) {
        audiocpp_options_free(sessionOpts);
    }

    if (st != AUDIOCPP_OK || !ctx->session) {
        LOGE("audiocpp_session_create(streaming) failed (%d): %s", static_cast<int>(st), audiocpp_last_error());
        delete ctx;
        return 0;
    }

    LOGI("Initialized native VieNeu GGUF Q4_K streaming session (threads=%d, path=%s)", backendCfg.threads, modelPath.c_str());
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

    audiocpp_request * req = buildTtsRequest(
        phonemes, spkCsv, refCodesCsv, temperature, static_cast<int>(topK), topP, repetitionPenalty
    );
    if (!req) return nullptr;

    CollectAllState collectState;
    collectState.allMono.reserve(48000 * 4);
    audiocpp_stream_set_event_callback(ctx->session, onCollectAllEvent, &collectState);

    audiocpp_status st = audiocpp_stream_start(ctx->session, req);
    audiocpp_request_free(req);

    audiocpp_result * finalRes = nullptr;
    if (st == AUDIOCPP_OK) {
        st = audiocpp_stream_finish(ctx->session, &finalRes);
    } else {
        LOGE("audiocpp_stream_start failed (%d): %s", static_cast<int>(st), audiocpp_last_error());
    }
    audiocpp_stream_set_event_callback(ctx->session, nullptr, nullptr);

    if (st == AUDIOCPP_OK && collectState.allMono.empty() && finalRes) {
        const float * samples = nullptr;
        size_t frames = 0;
        int sr = 0;
        int channels = 0;
        if (audiocpp_result_audio(finalRes, &samples, &frames, &sr, &channels) == AUDIOCPP_OK && samples && frames > 0) {
            appendStereoToMono(samples, frames, channels, collectState.allMono);
        }
    }
    if (finalRes) {
        audiocpp_result_free(finalRes);
    }
    audiocpp_stream_reset(ctx->session);

    if (collectState.allMono.empty()) {
        return nullptr;
    }

    jfloatArray outArr = env->NewFloatArray(static_cast<jsize>(collectState.allMono.size()));
    if (!outArr) return nullptr;
    env->SetFloatArrayRegion(
        outArr, 0, static_cast<jsize>(collectState.allMono.size()), collectState.allMono.data()
    );
    return outArr;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_novelr_reader_service_vieneu_VieNeuGgufBridge_nativeSynthesizeStreaming(
    JNIEnv * env,
    jobject /* thiz */,
    jlong handle,
    jstring jPhonemes,
    jstring jSpeakerEmbCsv,
    jstring jRefCodesCsv,
    jfloat temperature,
    jint topK,
    jfloat topP,
    jfloat repetitionPenalty,
    jint minChunkSamples,
    jobject callbackObj
) {
    if (handle == 0 || !callbackObj) return JNI_FALSE;
    auto * ctx = reinterpret_cast<NativeVieNeuContext *>(handle);

    const std::string phonemes = jstringToStdString(env, jPhonemes);
    const std::string spkCsv = jstringToStdString(env, jSpeakerEmbCsv);
    const std::string refCodesCsv = jstringToStdString(env, jRefCodesCsv);
    if (phonemes.empty()) return JNI_FALSE;

    jclass cbClass = env->GetObjectClass(callbackObj);
    if (!cbClass) return JNI_FALSE;
    jmethodID onChunkMid = env->GetMethodID(cbClass, "onChunk", "([F)Z");
    env->DeleteLocalRef(cbClass);
    if (!onChunkMid) {
        LOGE("nativeSynthesizeStreaming: failed to find onChunk([F)Z method");
        return JNI_FALSE;
    }

    std::lock_guard<std::mutex> lock(ctx->mutex);
    if (!ctx->session) return JNI_FALSE;

    audiocpp_request * req = buildTtsRequest(
        phonemes, spkCsv, refCodesCsv, temperature, static_cast<int>(topK), topP, repetitionPenalty
    );
    if (!req) return JNI_FALSE;

    StreamCallbackState cbState;
    cbState.env = env;
    cbState.callbackObj = callbackObj;
    cbState.onChunkMid = onChunkMid;
    cbState.minChunkSamples = minChunkSamples > 3840 ? static_cast<size_t>(minChunkSamples) : 15360;
    cbState.pendingMono.reserve(cbState.minChunkSamples + 7680);

    audiocpp_stream_set_event_callback(ctx->session, onNativeStreamEvent, &cbState);

    audiocpp_status st = audiocpp_stream_start(ctx->session, req);
    audiocpp_request_free(req);

    audiocpp_result * finalRes = nullptr;
    if (st == AUDIOCPP_OK) {
        st = audiocpp_stream_finish(ctx->session, &finalRes);
    } else {
        LOGE("audiocpp_stream_start(streaming) failed (%d): %s", static_cast<int>(st), audiocpp_last_error());
    }
    audiocpp_stream_set_event_callback(ctx->session, nullptr, nullptr);

    if (st == AUDIOCPP_OK && !cbState.cancelled) {
        if (!cbState.pendingMono.empty()) {
            flushPendingChunk(cbState);
        } else if (cbState.totalEmitted == 0 && finalRes) {
            const float * samples = nullptr;
            size_t frames = 0;
            int sr = 0;
            int channels = 0;
            if (audiocpp_result_audio(finalRes, &samples, &frames, &sr, &channels) == AUDIOCPP_OK && samples && frames > 0) {
                appendStereoToMono(samples, frames, channels, cbState.pendingMono);
                flushPendingChunk(cbState);
            }
        }
    }

    if (finalRes) {
        audiocpp_result_free(finalRes);
    }
    audiocpp_stream_reset(ctx->session);

    return (cbState.totalEmitted > 0) ? JNI_TRUE : JNI_FALSE;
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
    }
    delete ctx;
    LOGI("Released native VieNeu GGUF Q4_K streaming session");
}
