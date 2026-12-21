// SPDX-License-Identifier: AGPL-3.0-or-later
#define NOMINMAX
#include <windows.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <avrt.h>
#include <jni.h>
#include <propsys.h>
#include <atomic>
#include <string>
#include <vector>
#include <new>
#include <cwchar>
#include "pcm_format.h"

static_assert(sizeof(void*) == 8 && sizeof(jfloat) == 4 && sizeof(jint) == 4);
static_assert(sizeof(WAVEFORMATEX) == 18 && offsetof(WAVEFORMATEX, cbSize) == 16);
namespace {
struct DefaultWatch final : IMMNotificationClient {
    std::atomic<ULONG> refs{1};
    std::atomic<bool> dirty{false};

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppv) override {
        if (!ppv) return E_POINTER;
        if (riid == __uuidof(IUnknown) || riid == __uuidof(IMMNotificationClient)) {
            *ppv = static_cast<IMMNotificationClient*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return refs.fetch_add(1, std::memory_order_relaxed) + 1; }
    ULONG STDMETHODCALLTYPE Release() override {
        const ULONG next = refs.fetch_sub(1, std::memory_order_acq_rel) - 1;
        if (next == 0) delete this;
        return next;
    }
    HRESULT STDMETHODCALLTYPE OnDeviceStateChanged(LPCWSTR, DWORD) override {
        dirty.store(true, std::memory_order_release);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE OnDeviceAdded(LPCWSTR) override { return S_OK; }
    HRESULT STDMETHODCALLTYPE OnDeviceRemoved(LPCWSTR) override {
        dirty.store(true, std::memory_order_release);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE OnDefaultDeviceChanged(EDataFlow flow, ERole role, LPCWSTR) override {
        if (flow == eRender && role == eMultimedia) dirty.store(true, std::memory_order_release);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE OnPropertyValueChanged(LPCWSTR, const PROPERTYKEY) override { return S_OK; }
};

struct Output {
    IMMDeviceEnumerator* devices = nullptr;
    IMMDevice* device = nullptr;
    IAudioClient* client = nullptr;
    IAudioRenderClient* render = nullptr;
    DefaultWatch* watch = nullptr;
    bool watchRegistered = false;
    LPWSTR id = nullptr;
    UINT32 capacity = 0;
    bool running = false;
    HANDLE audioTask = nullptr;

    // The JVM keeps this platform thread across pauses and device changes.
    // Only enroll it while rendering. Playback still works with MMCSS disabled.
    void leaveAudioTask() {
        if (audioTask && AvRevertMmThreadCharacteristics(audioTask)) audioTask = nullptr;
    }

    HRESULT play(bool start) {
        if (running == start) return S_OK;
        if (start && !audioTask) {
            DWORD index = 0;
            audioTask = AvSetMmThreadCharacteristicsW(L"Audio", &index);
        }
        const HRESULT hr = start ? client->Start() : client->Stop();
        if (SUCCEEDED(hr)) running = start;
        if (!running) leaveAudioTask();
        return hr;
    }

    bool pinned = false;
    int stride = 0;
    bool stereoFloat = false;

    HRESULT activate() {
        if (client) {
            client->Release();
            client = nullptr;
        }
        return device->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr,
                                reinterpret_cast<void**>(&client));
    }

    HRESULT openClient(const coda::PcmFormat& format) {
        WAVEFORMATEXTENSIBLE wave{};
        WAVEFORMATEX& pcm = wave.Format;
        const WORD tag = format.floating() ? WAVE_FORMAT_IEEE_FLOAT : WAVE_FORMAT_PCM;
        pcm = {tag, WORD(format.channels), DWORD(format.rate), DWORD(format.rate * format.stride()),
               WORD(format.stride()), WORD(format.bits()), 0};
        stride = format.stride();
        stereoFloat = format.floating() && format.channels == 2;
        if (!format.exclusive) {
            // Keep system resampling strictly on the shared mixer path.
            const DWORD flags = AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY;
            // The pump normally queues 60 ms in the foreground and at most
            // 160 ms while hidden. Reserve another 40 ms for clustered stalls
            // without requiring older drivers to accept a larger buffer.
            for (REFERENCE_TIME duration : {2000000LL, 1600000LL, 600000LL}) {
                if (FAILED(activate())) return E_FAIL;
                if (SUCCEEDED(client->Initialize(AUDCLNT_SHAREMODE_SHARED, flags, duration, 0, &pcm, nullptr)))
                    return S_OK;
            }
            return E_FAIL;
        }

        if (FAILED(activate())) return E_FAIL;
        pcm.wFormatTag = WAVE_FORMAT_EXTENSIBLE;
        pcm.cbSize = sizeof(wave) - sizeof(pcm);
        wave.Samples.wValidBitsPerSample = WORD(format.validBits());
        wave.dwChannelMask = DWORD(format.mask);
        wave.SubFormat = {tag, 0, 0x0010, {0x80,0,0,0xaa,0,0x38,0x9b,0x71}};
        HRESULT hr = client->IsFormatSupported(AUDCLNT_SHAREMODE_EXCLUSIVE, &pcm, nullptr);
        if ((hr == AUDCLNT_E_UNSUPPORTED_FORMAT || hr == S_FALSE || hr == E_INVALIDARG) && format.legacy()) {
            // Some USB drivers recognize mono/stereo only as WAVEFORMATEX.
            pcm.wFormatTag = tag;
            pcm.cbSize = 0;
            hr = client->IsFormatSupported(AUDCLNT_SHAREMODE_EXCLUSIVE, &pcm, nullptr);
        }
        if (hr != S_OK) return hr == S_FALSE || hr == E_INVALIDARG ? AUDCLNT_E_UNSUPPORTED_FORMAT : hr;

        // Timer-driven exclusive mode uses the same padding contract as the
        // shared pump. Do not enable event-callback or system conversion flags.
        REFERENCE_TIME normal = 0, minimum = 0;
        hr = client->GetDevicePeriod(&normal, &minimum);
        if (FAILED(hr)) return hr;
        const REFERENCE_TIME period = normal < minimum ? minimum : normal;
        REFERENCE_TIME duration = period > 1600000LL ? period : 1600000LL;
        hr = client->Initialize(AUDCLNT_SHAREMODE_EXCLUSIVE, 0, duration, period, &pcm, nullptr);
        if (hr == AUDCLNT_E_BUFFER_SIZE_NOT_ALIGNED || hr == AUDCLNT_E_BUFFER_SIZE_ERROR) {
            if (hr == AUDCLNT_E_BUFFER_SIZE_NOT_ALIGNED) {
                UINT32 frames = 0;
                if (FAILED(client->GetBufferSize(&frames)) || !frames) return hr;
                duration = format.duration(frames);
            } else {
                duration = period > 600000LL ? period : 600000LL;
            }
            // An IAudioClient that rejected Initialize cannot be reused.
            if (FAILED(activate())) return E_FAIL;
            hr = client->Initialize(AUDCLNT_SHAREMODE_EXCLUSIVE, 0, duration,
                                    period > duration ? duration : period, &pcm, nullptr);
        }
        return hr;
    }

    HRESULT init(const wchar_t* requested, const coda::PcmFormat& format) {
        pinned = requested != nullptr;
        if (FAILED(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL,
                                    IID_PPV_ARGS(&devices)))) return E_FAIL;
        if (!pinned) {
            watch = new (std::nothrow) DefaultWatch;
            if (watch) watchRegistered = SUCCEEDED(devices->RegisterEndpointNotificationCallback(watch));
        }
        if (FAILED(pinned ? devices->GetDevice(requested, &device)
                          : devices->GetDefaultAudioEndpoint(eRender, eMultimedia, &device))
            || FAILED(device->GetId(&id))) return E_FAIL;
        const HRESULT hr = openClient(format);
        if (hr != S_OK) return hr;
        if (FAILED(client->GetBufferSize(&capacity)) || capacity == 0 || capacity > INT_MAX) return E_FAIL;
        return client->GetService(IID_PPV_ARGS(&render));
    }

    bool current() {
        if (pinned) {
            DWORD state = 0;
            return SUCCEEDED(device->GetState(&state)) && state == DEVICE_STATE_ACTIVE;
        }
        if (watchRegistered && !watch->dirty.exchange(false, std::memory_order_acq_rel)) {
            return true;
        }
        IMMDevice* now = nullptr;
        LPWSTR name = nullptr;
        if (FAILED(devices->GetDefaultAudioEndpoint(eRender, eMultimedia, &now))) return false;
        bool same = SUCCEEDED(now->GetId(&name)) && std::wcscmp(name, id) == 0;
        CoTaskMemFree(name);
        now->Release();
        return same;
    }

    ~Output() {
        if (running) client->Stop();
        leaveAudioTask();
        if (watchRegistered && devices) devices->UnregisterEndpointNotificationCallback(watch);
        if (watch) watch->Release();
        if (render) render->Release();
        if (client) client->Release();
        if (device) device->Release();
        if (devices) devices->Release();
        CoTaskMemFree(id);
    }
};
// Every operation runs on the same JVM platform thread. No native address escapes.
thread_local Output* sink = nullptr;
}

#define API(name) extern "C" JNIEXPORT jint JNICALL Java_coda_playback_Wasapi_##name
API(open)(JNIEnv* env, jobject, jstring requested, jboolean exclusive, jint rate,
          jint channels, jint mask, jint encoding) {
    const coda::PcmFormat format{rate, channels, mask, encoding, exclusive == JNI_TRUE};
    if (!format.valid()) return -2;
    // JNI UTF-16 is length-delimited. IMMDeviceEnumerator::GetDevice expects a terminator.
    wchar_t name[2049] = {};
    if (requested) {
        jsize size = env->GetStringLength(requested);
        if (size < 1 || size > 2048) return -1;
        env->GetStringRegion(requested, 0, size, reinterpret_cast<jchar*>(name));
        if (env->ExceptionCheck() || std::wcslen(name) != size_t(size)) return -1;
    }
    if (sink || FAILED(CoInitializeEx(nullptr, COINIT_MULTITHREADED))) return -1;
    sink = new (std::nothrow) Output;
    const HRESULT hr = sink ? sink->init(requested ? name : nullptr, format) : E_OUTOFMEMORY;
    if (hr == S_OK) return sink->capacity;
    delete sink;
    sink = nullptr;
    CoUninitialize();
    if (hr == AUDCLNT_E_UNSUPPORTED_FORMAT) return -2;
    if (hr == AUDCLNT_E_DEVICE_IN_USE) return -3;
    if (hr == AUDCLNT_E_EXCLUSIVE_MODE_NOT_ALLOWED) return -4;
    return -1;
}

// Identify the endpoint actually bound to this client. Enumerating the
// current default again would race a change between opens.
extern "C" JNIEXPORT jstring JNICALL Java_coda_playback_Wasapi_activeEndpoint(JNIEnv* env, jobject) {
    if (!sink || !sink->id) return nullptr;
    const size_t length = std::wcslen(sink->id);
    if (!length || length > 2048) return nullptr;
    return env->NewString(reinterpret_cast<const jchar*>(sink->id), static_cast<jsize>(length));
}

API(padding)(JNIEnv*, jobject, jboolean probe) {
    UINT32 frames = 0;
    if (!sink || (probe && !sink->current())
        || FAILED(sink->client->GetCurrentPadding(&frames))) return -1;
    return frames;
}

API(write)(JNIEnv* env, jobject, jfloatArray samples, jint frames) {
    if (!sink || !sink->stereoFloat || !samples || frames <= 0 || frames > env->GetArrayLength(samples) / 2) return -1;
    BYTE* buffer = nullptr;
    if (FAILED(sink->render->GetBuffer(frames, &buffer))) return -1;
    env->GetFloatArrayRegion(samples, 0, frames * 2, reinterpret_cast<jfloat*>(buffer));
    if (env->ExceptionCheck()) {
        sink->render->ReleaseBuffer(0, 0);
        return -1;
    }
    if (FAILED(sink->render->ReleaseBuffer(frames, 0))) return -1;
    return frames;
}

API(writeBytes)(JNIEnv* env, jobject, jbyteArray samples, jint frames) {
    if (!sink || !samples || frames <= 0 || frames > env->GetArrayLength(samples) / sink->stride) return -1;
    BYTE* buffer = nullptr;
    if (FAILED(sink->render->GetBuffer(frames, &buffer))) return -1;
    env->GetByteArrayRegion(samples, 0, frames * sink->stride, reinterpret_cast<jbyte*>(buffer));
    if (env->ExceptionCheck()) {
        sink->render->ReleaseBuffer(0, 0);
        return -1;
    }
    return SUCCEEDED(sink->render->ReleaseBuffer(frames, 0)) ? frames : -1;
}

API(play)(JNIEnv*, jobject, jboolean run) {
    return sink && SUCCEEDED(sink->play(run == JNI_TRUE)) ? 0 : -1;
}

API(close)(JNIEnv*, jobject) {
    if (sink) {
        delete sink;
        sink = nullptr;
        CoUninitialize();
    }
    return 0;
}

// Enumeration is independent of the renderer. No endpoint COM interfaces cross threads.
namespace {
template <typename T> struct Com {
    T* ptr = nullptr;
    ~Com() { if (ptr) ptr->Release(); }
};
struct Name {
    LPWSTR text = nullptr;
    ~Name() { CoTaskMemFree(text); }
};
struct Value {
    PROPVARIANT value{};
    ~Value() { PropVariantClear(&value); }
};
struct Apartment {
    bool owns = false;
    ~Apartment() { if (owns) CoUninitialize(); }
};
const PROPERTYKEY Friendly = {{0xa45c254e,0xdf1c,0x4efd,{0x80,0x20,0x67,0xd1,0x46,0xa8,0x50,0xe0}},14};
}

extern "C" JNIEXPORT jobjectArray JNICALL Java_coda_playback_Wasapi_endpoints(JNIEnv* env, jobject) {
    HRESULT com = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    if (FAILED(com) && com != RPC_E_CHANGED_MODE) return nullptr;
    Apartment apartment{SUCCEEDED(com)};
    Com<IMMDeviceEnumerator> devices;
    Com<IMMDeviceCollection> list;
    Com<IMMDevice> active;
    UINT count = 0;
    if (FAILED(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL,
                                IID_PPV_ARGS(&devices.ptr))) ||
        FAILED(devices.ptr->EnumAudioEndpoints(eRender, DEVICE_STATE_ACTIVE, &list.ptr)) ||
        FAILED(list.ptr->GetCount(&count)) || count > 1024) return nullptr;
    Name selected;
    if (SUCCEEDED(devices.ptr->GetDefaultAudioEndpoint(eRender, eMultimedia, &active.ptr)))
        active.ptr->GetId(&selected.text);
    auto type = env->FindClass("java/lang/String");
    if (!type) return nullptr;
    auto result = env->NewObjectArray(1 + 2 * count, type, nullptr);
    if (!result) return nullptr;
    auto put = [&](UINT at, LPCWSTR text) {
        auto value = env->NewString(reinterpret_cast<const jchar*>(text), std::wcslen(text));
        if (!value) return false;
        env->SetObjectArrayElement(result, at, value);
        env->DeleteLocalRef(value);
        return !env->ExceptionCheck();
    };
    if (selected.text && !put(0, selected.text)) return nullptr;
    for (UINT i = 0; i < count; ++i) {
        Com<IMMDevice> device;
        Com<IPropertyStore> props;
        Name id;
        Value label;
        if (FAILED(list.ptr->Item(i, &device.ptr)) || FAILED(device.ptr->GetId(&id.text))) continue;
        LPCWSTR display = id.text;
        if (SUCCEEDED(device.ptr->OpenPropertyStore(STGM_READ, &props.ptr)) &&
            SUCCEEDED(props.ptr->GetValue(Friendly, &label.value)) && label.value.vt == VT_LPWSTR &&
            label.value.pwszVal) display = label.value.pwszVal;
        if (!put(i * 2 + 1, id.text) || !put(i * 2 + 2, display)) return nullptr;
    }
    return result;
}
