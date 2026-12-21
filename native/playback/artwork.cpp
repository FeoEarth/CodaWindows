// SPDX-License-Identifier: AGPL-3.0-or-later
// Software path for ArtworkFlow.sksl, adapted from Coda v0.1.7.
// Hoist the affine transforms and the six spectrum lenses out of the
// pixel loop. Keep the same sampling, warp, colour grading and dithering.
#include <algorithm>
#include <cmath>
#include <jni.h>

namespace {
using Byte = unsigned char;
struct Point {
    float x, y;
    Point operator+(Point p) const { return {x + p.x, y + p.y}; }
    Point operator-(Point p) const { return {x - p.x, y - p.y}; }
    Point operator*(Point p) const { return {x * p.x, y * p.y}; }
    Point operator*(float a) const { return {x * a, y * a}; }
    float length2() const { return x * x + y * y; }
    float length() const { return std::sqrt(length2()); }
};
constexpr Point middle{.5f, .5f};
struct Rotation {
    float c, s;
    explicit Rotation(float a) : c(std::cos(a)), s(std::sin(a)) {}
    Point operator()(Point p) const { return {c * p.x + s * p.y, c * p.y - s * p.x}; }
};
float unit(float v) { return std::clamp(v, 0.f, 1.f); }
float smooth(float a, float b, float x) {
    const float t = unit((x - a) / (b - a));
    return t * t * (3 - 2 * t);
}
float fract(float x) { return x - std::floor(x); }
float margin(float x) { return std::min(x, 1 - x); }
struct Color {
    float r, g, b;
    float luminance() const { return .299f * r + .587f * g + .114f * b; }
    Color operator*(float a) const { return {r * a, g * a, b * a}; }
    Color operator+(Color c) const { return {r + c.r, g + c.g, b + c.b}; }
};
Color mix(Color a, Color b, float w) { return a * (1 - w) + b * w; }

struct Texture {
    const Byte* data;
    int w, h;
    Color pixel(int x, int y) const {
        const auto p = data + (y * w + x) * 4;
        return {float(p[2]), float(p[1]), float(p[0])};
    }
    Color sample(Point uv) const {
        const float x = std::clamp(uv.x * w - .5f, 0.f, float(w - 1));
        const float y = std::clamp(uv.y * h - .5f, 0.f, float(h - 1));
        const int x0 = int(x), y0 = int(y);
        const int x1 = std::min(x0 + 1, w - 1), y1 = std::min(y0 + 1, h - 1);
        return mix(mix(pixel(x0, y0), pixel(x1, y0), x - x0),
                   mix(pixel(x0, y1), pixel(x1, y1), x - x0), y - y0) * (1.f / 255.f);
    }
};

struct Lens {
    Point center{}, scale{};
    Rotation rotation{0};
    float strength{}, magnify{}, twist{};
    void prepare(int i, float time, float level) {
        constexpr Point home[] = {{.24f, .82f}, {.78f, .76f}, {.30f, .48f}, {.72f, .42f}, {.46f, .20f}, {.82f, .14f}};
        constexpr float radii[] = {.60f, .54f, .46f, .42f, .37f, .32f};
        constexpr float lens[] = {.413f, .387f, .333f, .32f, .307f, .307f};
        constexpr float twists[] = {.336f, -.304f, .288f, -.288f, .304f, -.32f};
        const Point d = home[i] - middle;
        const float phase = i * 1.7f;
        const Point drift{std::sin(time * .07f + phase), std::cos(time * .06f + phase * 1.3f)};
        center = home[i] + drift * .07f + d * (level * .12f / d.length());
        rotation = Rotation(time * .05f + i * 1.1f);
        const float radius = radii[i] * (.9f + level * .15f);
        scale = {1 / ((1 + level * .6f) * radius), (1 + level * .2f) / radius};
        strength = level;
        magnify = lens[i];
        twist = twists[i];
    }
    void apply(Point pos, Point aspect, Point& shift, float& pull) const {
        const auto d = (pos - center) * aspect;
        const float falloff = strength * std::exp(-(rotation(d) * scale).length2());
        const float weight = falloff * magnify;
        shift = shift + (Rotation(twist * falloff)(d) * (1 - weight) - d);
        pull += weight;
    }
};

struct Frame {
    Texture image, prior;
    Point size, aspect, inverseAspect;
    float time, blend, fold, ripple, baseScale, layerScale, brightness, allowance, ceiling, contrast;
    bool dark;
    Point drift, center, motifScale, offsets[2];
    Rotation base{0}, tilt{0}, warp{0}, layers[2]{Rotation(0), Rotation(0)};
    Lens lenses[6];
    int count = 0;

    Frame(Texture front, Texture back, int width, int height, const float* params)
        : image(front), prior(back), size{float(width), float(height)} {
        time = params[0];
        const float energy = params[1], pulse = params[2], accent = params[3], melody = params[4];
        ripple = params[5] * .008f;
        blend = params[6];
        dark = params[7] != 0;
        contrast = params[8] * .1f;
        const float* levels = params + 9;
        const float swell = levels[0] * .6f + levels[1] * .4f;
        const float shortSide = std::min(width, height);
        aspect = size * (1 / shortSide);
        inverseAspect = {1 / aspect.x, 1 / aspect.y};
        for (int i = 0; i < 6; ++i) {
            if (levels[i] >= .001f) lenses[count++].prepare(i, time, levels[i]);
        }
        const float zoom = 1 + energy * .02f + swell * .053f + pulse * .06f + accent * .03f;
        baseScale = 1 / (size.length() * zoom);
        layerScale = 1 / (std::max(width, height) * zoom);
        base = Rotation(time * .065f);
        layers[0] = Rotation(-time * .085f + 1.7f);
        layers[1] = Rotation(time * .055f + 3.8f);
        for (int i = 0; i < 2; ++i) {
            const Point origin = i ? Point{.32f, .30f} : Point{-.36f, -.27f};
            const Point move{std::sin(time * .09f + (i + 1)), std::cos(time * .07f + (i + 1))};
            offsets[i] = origin + move * (.12f + melody * .045f);
        }
        const float breathing = 1 + energy * .013f + swell * .06f + pulse * .027f;
        const float factor = std::max(image.w, image.h) / (shortSide * 1.42f * breathing);
        motifScale = {factor / image.w, factor / image.h};
        center = {.5f + .15f * smooth(1, 1.6f, size.x / size.y), .48f};
        drift = {std::sin(time * .27f) * .085f * shortSide, std::sin(time * .21f) * .055f * shortSide};
        tilt = Rotation(std::sin(time * .19f) * .11f);
        fold = .065f + energy * .02f + swell * .08f + pulse * .06f + melody * .04f + accent * .028f;
        warp = Rotation(std::sin(time * .10f) * .13f + pulse * .04f);
        brightness = dark ? .73f : .98f;
        allowance = !dark && contrast == 0 ? .65f : 0;
        ceiling = (dark ? .68f : .80f) - contrast;
    }

    Color sample(Point p) const {
        const auto next = image.sample(p);
        return blend >= .999f ? next : mix(prior.sample(p), next, blend);
    }
    Color compose(Point pos) const {
        Point shift{};
        float pull = 0;
        for (int i = 0; i < count; ++i) lenses[i].apply(pos, aspect, shift, pull);
        const auto lens = pos + (shift * inverseAspect) * (pull > .44f ? .44f / pull : 1);
        Point p = lens - middle;
        const auto waves = Point{std::sin(p.y * 7 + time * .31f), std::cos(p.x * 6 - time * .27f)} * ripple;
        const auto folds = Point{std::sin(p.y * 4.8f + time * .13f), std::cos(p.x * 4.1f - time * .11f)} * fold;
        const auto point = warp(p + waves + folds) * .84f * size;
        auto color = sample(base(point) * baseScale + middle);
        for (int i = 0; i < 2; ++i) {
            const auto uv = layers[i](point * layerScale - offsets[i]) + middle;
            const float edge = std::min(margin(uv.x), margin(uv.y));
            if (edge > 0) color = mix(color, sample(uv), smooth(0, .24f, edge) * .78f);
        }
        const auto motif = tilt((lens - center) * size - drift) * motifScale + middle;
        const auto feather = smooth(0, .18f, margin(motif.x)) * smooth(0, .18f, margin(motif.y));
        return feather > 0 ? mix(color, sample(motif), .54f * feather) : color;
    }

    void draw(Byte* dest, int width, int height) const {
        for (int y = 0; y < height; ++y) {
            const float row = (y + .5f) / height;
            const float bottom = dark ? smooth(.15f, 1, row) * .14f : smooth(.55f, 1, row) * .05f;
            for (int x = 0; x < width; ++x) {
                const Point pos{(x + .5f) / width, row};
                const auto color = compose(pos);
                const float luma = color.luminance();
                const auto grade = [&](float c) { return unit(luma + (c - luma) * 1.65f) * brightness; };
                const Color rgb{grade(color.r), grade(color.g), grade(color.b)};
                const float peak = std::max({rgb.r, rgb.g, rgb.b});
                const float highlight = (1 - allowance) * peak + allowance * rgb.luminance();
                const float edge = dark ? smooth(.28f, .75f, (pos - middle).length()) * .1f : 0;
                const float scale = std::min(1.f, ceiling / std::max(highlight, .001f)) * (1 - bottom - edge - contrast);
                const float noise = fract(52.9829189f * fract((x + .5f) * .06711056f + (y + .5f) * .00583715f)) - .5f;
                const auto channel = [&](float c) {
                    return Byte((std::max(c * scale, .015f) * 255 + noise) * (.76f + .02f * row) + .5f);
                };
                // Opaque BGRA is the native display format on Windows.
                *dest++ = channel(rgb.b);
                *dest++ = channel(rgb.g);
                *dest++ = channel(rgb.r);
                *dest++ = 255;
            }
        }
    }
};

// Skia owns all three buffers. Reject unsupported layouts before reading any
// pixels, and never keep an address past this synchronous JNI call.
Byte* pixels(JNIEnv* env, jobject values, int w, int h, int max) {
    if (!values || w <= 0 || h <= 0 || w > max || h > max ||
        env->GetDirectBufferCapacity(values) != w * h * 4) return nullptr;
    return static_cast<Byte*>(env->GetDirectBufferAddress(values));
}
}

extern "C" JNIEXPORT jboolean JNICALL Java_coda_ui_ArtworkRaster_renderPixels(
    JNIEnv* env, jobject, jobject dest, jint w, jint h, jobject front, jint fw, jint fh,
    jobject back, jint bw, jint bh, jfloatArray motion) {
    if (!motion || env->GetArrayLength(motion) != 15) return JNI_FALSE;
    float params[15];
    env->GetFloatArrayRegion(motion, 0, 15, params);
    if (env->ExceptionCheck()) return JNI_FALSE;
    for (int i = 0; i < 15; ++i) {
        if (!std::isfinite(params[i]) || params[i] < 0 || params[i] > (i ? 1.f : 1.e12f)) return JNI_FALSE;
    }
    auto output = pixels(env, dest, w, h, 480);
    const Texture image{pixels(env, front, fw, fh, 320), fw, fh};
    if (!output || !image.data) return JNI_FALSE;
    const auto previous = params[6] < .999f ? Texture{pixels(env, back, bw, bh, 320), bw, bh} : image;
    if (!previous.data) return JNI_FALSE;
    Frame(image, previous, w, h, params).draw(output, w, h);
    return JNI_TRUE;
}
