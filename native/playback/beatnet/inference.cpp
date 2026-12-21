// SPDX-License-Identifier: GPL-3.0-only
// BeatNet generic CRNN, Mojtaba Heydari. Architecture and gate mapping from
// MeloX Tools/BeatNet/convert_beatnet.py and Coda v0.1.6 BeatNetBDA/model.mil.
#include "beatnet.h"
#include <algorithm>
#include <cmath>
#include <cstring>
#include <memory>
#include <mutex>

namespace beatnet {
namespace {
// All Android ABIs, including ARMv7 without FP16 instructions. The packaged
// weights are finite. Expand once per distinct payload and accumulate in FP32.
float expand(uint16_t bits) {
    const int exponent = (bits >> 10) & 31;
    const int fraction = bits & 1023;
    const float value = std::ldexp(float(fraction + (exponent ? 1024 : 0)), std::max(1, exponent) - 25);
    return bits & 0x8000 ? -value : value;
}

// Transpose on unpack. Contiguous, independent output elements allow SIMD
// without changing the reduction order or requiring a CPU-specific library.
template<int rows, int columns>
struct Matrix {
    std::vector<float> w;
    explicit Matrix(const uint16_t*& src) : w(rows * columns) {
        for (int i = 0; i < rows; ++i)
            for (int j = 0; j < columns; ++j) w[j * rows + i] = expand(*src++);
    }

    void add(const float* x, float* __restrict y) const {
        for (int j = 0; j < columns; ++j) {
            const float* column = w.data() + j * rows;
            const float value = x[j];
            for (int i = 0; i < rows; ++i) y[i] += column[i] * value;
        }
    }

    // Batch non-recurrent projections while preserving the exact per-frame summation order over j.
    template<int strideY, int strideX>
    void addBatch(const float* x, float* __restrict y, int count) const {
        for (int j = 0; j < columns; ++j) {
            const float* column = w.data() + j * rows;
            for (int b = 0; b < count; ++b) {
                const float value = x[b * strideX + j];
                float* out = y + b * strideY;
                for (int i = 0; i < rows; ++i) out[i] += column[i] * value;
            }
        }
    }
};

template<int size>
struct Vector {
    float v[size];
    explicit Vector(const uint16_t*& src) {
        for (auto& x : v) x = expand(*src++);
    }
};

float sigmoid(float x) { return 1.f / (1.f + std::exp(-x)); }

struct LstmWeights {
    Matrix<gates, hidden> input, recurrent;
    Vector<gates> bias;
    explicit LstmWeights(const uint16_t*& src) : input(src), recurrent(src), bias(src) {}
};

struct LstmState {
    float state[hidden] = {}, cell[hidden] = {};

    void stepWithPreInput(const LstmWeights& w, const float* preInput, float* __restrict stateOut) {
        float z[gates];
        std::copy_n(preInput, gates, z);
        w.recurrent.add(state, z);
        // Core ML uses I,F,O,G and a single fused bias. No state crosses a window.
        for (int i = 0; i < hidden; ++i) {
            cell[i] = sigmoid(z[i + hidden]) * cell[i] +
                      sigmoid(z[i]) * std::tanh(z[i + 3 * hidden]);
            state[i] = sigmoid(z[i + 2 * hidden]) * std::tanh(cell[i]);
            stateOut[i] = state[i];
        }
    }
};

struct Model {
    Vector<20> kernels;
    Vector<2> biases;
    Matrix<hidden, 262> projection;
    Vector<hidden> offset;
    LstmWeights first, second;
    Matrix<3, hidden> classifier;
    Vector<3> bias;

    explicit Model(const uint16_t* half)
        : kernels(half), biases(half), projection(half), offset(half),
          first(half), second(half), classifier(half), bias(half) {}
};

std::shared_ptr<const Model> loadModel(const uint16_t* half) {
    static std::mutex cacheMutex;
    static std::vector<uint16_t> cachedKey;
    static std::shared_ptr<const Model> cachedModel;
    const size_t bytes = size_t(weights) * sizeof(uint16_t);
    {
        std::lock_guard<std::mutex> lock(cacheMutex);
        if (cachedModel && cachedKey.size() == weights &&
            std::memcmp(cachedKey.data(), half, bytes) == 0) {
            return cachedModel;
        }
    }
    auto built = std::make_shared<Model>(half);
    std::vector<uint16_t> key(half, half + weights);
    std::lock_guard<std::mutex> lock(cacheMutex);
    if (cachedModel && cachedKey.size() == weights &&
        std::memcmp(cachedKey.data(), key.data(), bytes) == 0) {
        return cachedModel;
    }
    cachedKey = std::move(key);
    cachedModel = built;
    return built;
}
} // namespace

void predict(const uint16_t* half, const float* input, float* beat, float* downbeat) {
    const auto model = loadModel(half);
    LstmState firstState, secondState;
    constexpr int batch = 32;
    for (int base = 0; base < frames; base += batch) {
        const int count = std::min(batch, frames - base);
        float pooled[batch][262];
        float projected[batch][hidden];
        float gateInputs[batch][gates];
        float hiddenBuf[batch][hidden];
        float logits[batch][3];

        for (int b = 0; b < count; ++b) {
            const float* frameInput = input + (base + b) * features;
            // Conv1d(1,2,10) -> ReLU -> MaxPool1d(2). The last unpaired bin is discarded.
            for (int c = 0; c < 2; ++c) {
                for (int j = 0; j < 131; ++j) {
                    float x0 = model->biases.v[c], x1 = x0;
                    for (int k = 0; k < 10; ++k) {
                        const float w = model->kernels.v[c * 10 + k];
                        x0 += frameInput[2 * j + k] * w;
                        x1 += frameInput[2 * j + k + 1] * w;
                    }
                    pooled[b][c * 131 + j] = std::max({x0, x1, 0.f});
                }
            }
            std::copy_n(model->offset.v, hidden, projected[b]);
        }

        model->projection.addBatch<hidden, 262>(&pooled[0][0], &projected[0][0], count);

        for (int b = 0; b < count; ++b) std::copy_n(model->first.bias.v, gates, gateInputs[b]);
        model->first.input.addBatch<gates, hidden>(&projected[0][0], &gateInputs[0][0], count);
        for (int b = 0; b < count; ++b) firstState.stepWithPreInput(model->first, gateInputs[b], hiddenBuf[b]);

        for (int b = 0; b < count; ++b) std::copy_n(model->second.bias.v, gates, gateInputs[b]);
        model->second.input.addBatch<gates, hidden>(&hiddenBuf[0][0], &gateInputs[0][0], count);
        for (int b = 0; b < count; ++b) secondState.stepWithPreInput(model->second, gateInputs[b], hiddenBuf[b]);

        for (int b = 0; b < count; ++b) std::copy_n(model->bias.v, 3, logits[b]);
        model->classifier.addBatch<3, hidden>(&hiddenBuf[0][0], &logits[0][0], count);

        for (int b = 0; b < count; ++b) {
            const float peak = std::max({logits[b][0], logits[b][1], logits[b][2]});
            for (auto& value : logits[b]) value = std::exp(value - peak);
            const float total = logits[b][0] + logits[b][1] + logits[b][2];
            beat[base + b] = logits[b][0] / total;
            downbeat[base + b] = logits[b][1] / total;
        }
    }
}
} // namespace beatnet
