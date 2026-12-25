#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>
#include <utility>

namespace {
constexpr float kPi = 3.14159265358979323846f;
constexpr float kSpeedOfSound = 343.0f;

struct Engine {
    int sampleRate = 48000;
    int centerHz = 14000;
    float gain = 0.30f;
    float threshold = 0.22f;
    float maxRangeM = 8.0f;
    std::vector<float> templateSignal;
    std::vector<float> correlation;
    std::vector<float> peaks; // [count, relativeSample, level, ...]
};

void makeTemplate(Engine& e) {
    // Short, windowed frequency sweep. A sweep gives a more distinctive
    // matched-filter response than a single pure tone.
    constexpr float durationMs = 2.6f;
    const int count = std::max(32, static_cast<int>(std::lround(e.sampleRate * durationMs / 1000.0f)));
    const float bandwidth = 2400.0f;
    const float nyquistLimit = static_cast<float>(e.sampleRate) * 0.45f;
    const float f0 = std::clamp(e.centerHz - bandwidth * 0.5f, 500.0f, nyquistLimit - 100.0f);
    const float f1 = std::clamp(e.centerHz + bandwidth * 0.5f, f0 + 100.0f, nyquistLimit);
    const float duration = static_cast<float>(count) / static_cast<float>(e.sampleRate);
    const float slope = (f1 - f0) / duration;

    e.templateSignal.resize(static_cast<size_t>(count));
    for (int i = 0; i < count; ++i) {
        const float t = static_cast<float>(i) / static_cast<float>(e.sampleRate);
        const float window = 0.5f - 0.5f * std::cos(2.0f * kPi * static_cast<float>(i) / static_cast<float>(count - 1));
        const float phase = 2.0f * kPi * (f0 * t + 0.5f * slope * t * t);
        e.templateSignal[static_cast<size_t>(i)] = std::sin(phase) * window * e.gain;
    }
}

float localMax(const std::vector<float>& values, int i) {
    if (i <= 0 || i + 1 >= static_cast<int>(values.size())) return 0.0f;
    return values[static_cast<size_t>(i)];
}
} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_example_acousticranger_NativeDsp_nativeCreate(JNIEnv*, jobject,
                                                        jint sampleRate,
                                                        jint centerHz,
                                                        jint levelPercent,
                                                        jint thresholdPercent,
                                                        jfloat maxRangeM) {
    auto* e = new Engine();
    e->sampleRate = std::max(8000, static_cast<int>(sampleRate));
    e->centerHz = static_cast<int>(centerHz);
    e->gain = std::clamp(static_cast<float>(levelPercent) / 100.0f * 0.70f, 0.02f, 0.70f);
    e->threshold = std::clamp(static_cast<float>(thresholdPercent) / 100.0f, 0.04f, 0.90f);
    e->maxRangeM = std::clamp(static_cast<float>(maxRangeM), 0.5f, 30.0f);
    makeTemplate(*e);
    return reinterpret_cast<jlong>(e);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_acousticranger_NativeDsp_nativeConfigure(JNIEnv*, jobject, jlong handle,
                                                           jint centerHz,
                                                           jint levelPercent,
                                                           jint thresholdPercent) {
    auto* e = reinterpret_cast<Engine*>(handle);
    if (!e) return;
    e->centerHz = static_cast<int>(centerHz);
    e->gain = std::clamp(static_cast<float>(levelPercent) / 100.0f * 0.70f, 0.02f, 0.70f);
    e->threshold = std::clamp(static_cast<float>(thresholdPercent) / 100.0f, 0.04f, 0.90f);
    makeTemplate(*e);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_acousticranger_NativeDsp_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<Engine*>(handle);
}

extern "C" JNIEXPORT jshortArray JNICALL
Java_com_example_acousticranger_NativeDsp_nativeMakePulse(JNIEnv* env, jobject, jlong handle) {
    auto* e = reinterpret_cast<Engine*>(handle);
    if (!e) return env->NewShortArray(0);

    const jsize count = static_cast<jsize>(e->templateSignal.size());
    std::vector<jshort> pcm(static_cast<size_t>(count));
    for (jsize i = 0; i < count; ++i) {
        const float value = std::clamp(e->templateSignal[static_cast<size_t>(i)], -0.95f, 0.95f);
        pcm[static_cast<size_t>(i)] = static_cast<jshort>(std::lround(value * 32767.0f));
    }

    jshortArray result = env->NewShortArray(count);
    if (result) env->SetShortArrayRegion(result, 0, count, pcm.data());
    return result;
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_example_acousticranger_NativeDsp_nativeProcess(JNIEnv* env, jobject, jlong handle,
                                                         jshortArray inputArray) {
    auto* e = reinterpret_cast<Engine*>(handle);
    if (!e || !inputArray) return env->NewFloatArray(0);

    const jsize inputCount = env->GetArrayLength(inputArray);
    const jsize templateCount = static_cast<jsize>(e->templateSignal.size());
    if (inputCount <= templateCount + 4) return env->NewFloatArray(0);

    std::vector<jshort> pcm(static_cast<size_t>(inputCount));
    env->GetShortArrayRegion(inputArray, 0, inputCount, pcm.data());

    // Sliding-window normalized matched filter. The normalization keeps the
    // trace comparable when the microphone gain changes between devices.
    const int corrCount = inputCount - templateCount + 1;
    float templateEnergy = 1.0e-12f;
    for (float v : e->templateSignal) templateEnergy += v * v;

    std::vector<float> signal(static_cast<size_t>(inputCount));
    std::vector<double> prefixEnergy(static_cast<size_t>(inputCount + 1), 0.0);
    for (int i = 0; i < inputCount; ++i) {
        const float v = static_cast<float>(pcm[static_cast<size_t>(i)]) / 32768.0f;
        signal[static_cast<size_t>(i)] = v;
        prefixEnergy[static_cast<size_t>(i + 1)] = prefixEnergy[static_cast<size_t>(i)] + static_cast<double>(v) * v;
    }

    e->correlation.assign(static_cast<size_t>(corrCount), 0.0f);
    for (int lag = 0; lag < corrCount; ++lag) {
        double dot = 0.0;
        for (int j = 0; j < templateCount; ++j) {
            dot += static_cast<double>(signal[static_cast<size_t>(lag + j)]) *
                   static_cast<double>(e->templateSignal[static_cast<size_t>(j)]);
        }
        const double segmentEnergy = prefixEnergy[static_cast<size_t>(lag + templateCount)] -
                                     prefixEnergy[static_cast<size_t>(lag)];
        const double denom = std::sqrt(std::max(1.0e-18, segmentEnergy * templateEnergy));
        e->correlation[static_cast<size_t>(lag)] = static_cast<float>(std::clamp(std::abs(dot) / denom, 0.0, 1.0));
    }

    // Establish a per-sweep time origin from the first confident arrival. This
    // compensates for much of the device's output/input pipeline offset. It is
    // a relative reference, not a factory calibration of absolute distance.
    int referenceLag = -1;
    const float referenceThreshold = std::max(0.25f, e->threshold * 0.80f);
    const int referenceClusterGap = std::max(12, static_cast<int>(templateCount * 0.55f));
    int firstCandidate = -1;
    int strongestInFirstCluster = -1;
    for (int i = 1; i + 1 < corrCount; ++i) {
        const float v = localMax(e->correlation, i);
        const bool isPeak = v >= referenceThreshold &&
            v >= e->correlation[static_cast<size_t>(i - 1)] &&
            v >= e->correlation[static_cast<size_t>(i + 1)];
        if (!isPeak) continue;
        if (firstCandidate < 0) {
            firstCandidate = i;
            strongestInFirstCluster = i;
        } else if (i - firstCandidate <= referenceClusterGap) {
            if (v > e->correlation[static_cast<size_t>(strongestInFirstCluster)]) {
                strongestInFirstCluster = i;
            }
        } else {
            break;
        }
    }
    // Use the strongest lobe in the first compact cluster, not an earlier
    // correlation sidelobe. This keeps the distance origin aligned to the
    // main arrival and preserves millisecond-scale echo separation.
    referenceLag = strongestInFirstCluster;
    if (referenceLag < 0) {
        referenceLag = static_cast<int>(std::distance(e->correlation.begin(),
            std::max_element(e->correlation.begin(), e->correlation.end())));
    }

    const int maxRelativeSamples = static_cast<int>(std::ceil(
        e->maxRangeM * 2.0f * static_cast<float>(e->sampleRate) / kSpeedOfSound));
    const int profileCount = std::max(1, maxRelativeSamples + 1);

    // Keep a fixed X-axis scale even if a particular capture ends early; the
    // unavailable tail is padded with zero instead of stretching the trace.
    // The UI replaces the whole profile on the next pulse and never scrolls it.
    std::vector<jfloat> output(static_cast<size_t>(profileCount + 2));
    output[0] = static_cast<float>(referenceLag);
    output[1] = static_cast<float>(profileCount);
    for (int i = 0; i < profileCount; ++i) {
        const int sourceIndex = referenceLag + i;
        output[static_cast<size_t>(i + 2)] = sourceIndex < corrCount
            ? e->correlation[static_cast<size_t>(sourceIndex)] : 0.0f;
    }

    // Local maxima above the configured threshold are returned separately for
    // hit-testing and details. A modest refractory window suppresses chirp
    // sidelobes while still allowing distinct echoes a few milliseconds apart.
    std::vector<std::pair<int, float>> candidates;
    const int minSeparation = std::max(12, static_cast<int>(templateCount * 0.55f));
    for (int i = referenceLag + minSeparation; i + 1 < referenceLag + profileCount; ++i) {
        const float v = e->correlation[static_cast<size_t>(i)];
        if (v >= e->threshold && v >= e->correlation[static_cast<size_t>(i - 1)] &&
            v >= e->correlation[static_cast<size_t>(i + 1)]) {
            candidates.emplace_back(i - referenceLag, v);
        }
    }

    std::vector<std::pair<int, float>> filtered;
    for (const auto& candidate : candidates) {
        if (filtered.empty() || candidate.first - filtered.back().first >= minSeparation) {
            filtered.push_back(candidate);
        } else if (candidate.second > filtered.back().second) {
            filtered.back() = candidate;
        }
    }

    e->peaks.clear();
    e->peaks.push_back(static_cast<float>(filtered.size()));
    for (const auto& peak : filtered) {
        e->peaks.push_back(static_cast<float>(peak.first));
        e->peaks.push_back(peak.second);
    }

    jfloatArray result = env->NewFloatArray(static_cast<jsize>(output.size()));
    if (result) env->SetFloatArrayRegion(result, 0, static_cast<jsize>(output.size()), output.data());
    return result;
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_example_acousticranger_NativeDsp_nativeGetPeaks(JNIEnv* env, jobject, jlong handle) {
    auto* e = reinterpret_cast<Engine*>(handle);
    if (!e || e->peaks.empty()) return env->NewFloatArray(0);
    const jsize count = static_cast<jsize>(e->peaks.size());
    jfloatArray result = env->NewFloatArray(count);
    if (result) env->SetFloatArrayRegion(result, 0, count, e->peaks.data());
    return result;
}
