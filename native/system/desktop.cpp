// SPDX-License-Identifier: AGPL-3.0-or-later
#include "bridge.h"
#include <dxgi.h>
#include <GL/gl.h>
#include <roapi.h>
#include <string_view>
#include <winstring.h>
#include <windows.media.h>
#include <systemmediatransportcontrolsinterop.h>
#include "tray.h"

namespace M = ABI::Windows::Media;
namespace F = ABI::Windows::Foundation;
namespace S = ABI::Windows::Storage::Streams;
using Buttons = F::ITypedEventHandler<M::SystemMediaTransportControls*, M::SystemMediaTransportControlsButtonPressedEventArgs*>;
using Controls = M::ISystemMediaTransportControls;

// The MinGW Windows.Media header lacks these UniversalApiContract additions.
// WinRT ABI prefixes, in metadata order. TimeSpan is a signed count of 100 ns.
struct Timeline : IInspectable {
    virtual HRESULT get_StartTime(ID*) = 0;
    virtual HRESULT put_StartTime(ID) = 0;
    virtual HRESULT get_EndTime(ID*) = 0;
    virtual HRESULT put_EndTime(ID) = 0;
    virtual HRESULT get_MinSeekTime(ID*) = 0;
    virtual HRESULT put_MinSeekTime(ID) = 0;
    virtual HRESULT get_MaxSeekTime(ID*) = 0;
    virtual HRESULT put_MaxSeekTime(ID) = 0;
    virtual HRESULT get_Position(ID*) = 0;
    virtual HRESULT put_Position(ID) = 0;
};
__CRT_UUID_DECL(Timeline,0x5125316a,0xc3a2,0x475b,0x85,7,0x93,0x53,0x4d,0xc8,0x8f,0x15)
struct SeekArgs : IInspectable { virtual HRESULT get_RequestedPlaybackPosition(ID*) = 0; };
struct SeekHandler : IUnknown { virtual HRESULT Invoke(Controls*, SeekArgs*) = 0; };
__CRT_UUID_DECL(SeekHandler,0x44e34f15,0xbdc0,0x50a7,0xac,0xe4,0x39,0xe9,0x1f,0xb7,0x53,0xf1)
struct Controls2 : IInspectable {
    virtual HRESULT get_AutoRepeatMode(int*) = 0;
    virtual HRESULT put_AutoRepeatMode(int) = 0;
    virtual HRESULT get_ShuffleEnabled(boolean*) = 0;
    virtual HRESULT put_ShuffleEnabled(boolean) = 0;
    virtual HRESULT get_PlaybackRate(double*) = 0;
    virtual HRESULT put_PlaybackRate(double) = 0;
    virtual HRESULT UpdateTimelineProperties(Timeline*) = 0;
    virtual HRESULT add_PlaybackPositionChangeRequested(SeekHandler*, EventRegistrationToken*) = 0;
    virtual HRESULT remove_PlaybackPositionChangeRequested(EventRegistrationToken) = 0;
};
__CRT_UUID_DECL(Controls2,0xea98d2f6,0x7f3c,0x4af2,0xa5,0x86,0x72,0x88,0x98,0x08,0xef,0xb1)
struct ThumbnailFactory : IInspectable {
    virtual HRESULT CreateFromFile(IInspectable*, S::IRandomAccessStreamReference**) = 0;
    virtual HRESULT CreateFromUri(F::IUriRuntimeClass*, S::IRandomAccessStreamReference**) = 0;
};
__CRT_UUID_DECL(ThumbnailFactory,0x857309dc,0x3fbf,0x4e7d,0x98,0x6f,0xef,0x3b,0x1a,0x07,0xa9,0x64)

struct StringHandle {
    HSTRING s = nullptr;
    StringHandle(const Text& text) { WindowsCreateString(text.data(), text.size(), &s); }
    ~StringHandle() { WindowsDeleteString(s); }
    operator HSTRING() const { return s; }
};
static void artwork(M::ISystemMediaTransportControlsDisplayUpdater* updater, const Text& uri) {
    if (uri.empty()) return;
    ComPtr<F::IUriRuntimeClassFactory> uris;
    ComPtr<F::IUriRuntimeClass> src;
    ComPtr<ThumbnailFactory> images;
    S::IRandomAccessStreamReference *image = nullptr;
    if (SUCCEEDED(RoGetActivationFactory(StringHandle(L"Windows.Foundation.Uri"), IID_PPV_ARGS(&uris))) &&
        SUCCEEDED(uris->CreateUri(StringHandle(uri), &src)) &&
        SUCCEEDED(RoGetActivationFactory(StringHandle(L"Windows.Storage.Streams.RandomAccessStreamReference"), IID_PPV_ARGS(&images))) &&
        SUCCEEDED(images->CreateFromUri(src.Get(), &image)) && image) {
        updater->put_Thumbnail(image);
        reinterpret_cast<IUnknown*>(image)->Release();
    }
}

struct Desktop : Mailbox {
    using Mailbox::Mailbox;
    Tray tray;
    ComPtr<Controls> controls;
    ComPtr<Controls2> advanced;
    ComPtr<Timeline> timeline;
    EventRegistrationToken buttons{}, seek{};
    Command last;
    bool buttonsRegistered = false, seekRegistered = false, keysEnabled = false, mediaUpdated = false;
    void disconnect() {
        if (seekRegistered) advanced->remove_PlaybackPositionChangeRequested(seek);
        if (buttonsRegistered) controls->remove_ButtonPressed(buttons);
        if (controls) controls->put_IsEnabled(false);
        seekRegistered = buttonsRegistered = mediaUpdated = false;
        timeline.Reset();
        advanced.Reset();
        controls.Reset();
    }

    bool initMedia() {
        ComPtr<ISystemMediaTransportControlsInterop> factory;
        if (FAILED(RoGetActivationFactory(StringHandle(L"Windows.Media.SystemMediaTransportControls"),
                                          IID_PPV_ARGS(&factory))) ||
            FAILED(factory->GetForWindow(hwnd, IID_PPV_ARGS(&controls)))) return false;

        auto onButton = handle<Buttons,Controls*,M::ISystemMediaTransportControlsButtonPressedEventArgs*>(
            [key=id](Controls*, auto* args) {
                M::SystemMediaTransportControlsButton b;
                const wchar_t* ops[] = {L"play", L"pause", L"stop", nullptr, nullptr, nullptr, L"next", L"previous"};
                if (SUCCEEDED(args->get_Button(&b)) && unsigned(b) < 8 && ops[b]) post(key, {L"action", ops[b]});
                return S_OK;
            }, true);
        if (FAILED(controls->add_ButtonPressed(onButton.Get(), &buttons))) return false;
        buttonsRegistered = true;
        controls->put_IsPlayEnabled(true);
        controls->put_IsPauseEnabled(true);
        controls->put_IsStopEnabled(true);
        controls->put_IsNextEnabled(true);
        controls->put_IsPreviousEnabled(true);
        ComPtr<IInspectable> instance;
        if (SUCCEEDED(controls.As(&advanced)) &&
            SUCCEEDED(RoActivateInstance(StringHandle(L"Windows.Media.SystemMediaTransportControlsTimelineProperties"), &instance)) &&
            SUCCEEDED(instance.As(&timeline))) {
            auto request = handle<SeekHandler,Controls*,SeekArgs*>([key=id](Controls*, SeekArgs* args) {
                ID ticks;
                if (SUCCEEDED(args->get_RequestedPlaybackPosition(&ticks)) && ticks >= 0)
                    post(key, {L"action", L"seek:" + std::to_wstring(ticks/10000)});
                return S_OK;
            }, true);
            seekRegistered = SUCCEEDED(advanced->add_PlaybackPositionChangeRequested(request.Get(), &seek));
        }
        return true;
    }
    void update(const Command& c) {
        if (!controls) return;
        const bool hadTrack = !last.a.empty();
        const bool hasTrack = !c.a.empty();
        const bool wasPlaying = last.z != 0;
        const bool isPlaying = c.z != 0;
        if (!mediaUpdated || c.a != last.a || c.b != last.b || c.c != last.c || c.d != last.d) {
            ComPtr<M::ISystemMediaTransportControlsDisplayUpdater> updater;
            ComPtr<M::IMusicDisplayProperties> music;
            if (SUCCEEDED(controls->get_DisplayUpdater(&updater))) {
                updater->ClearAll();
                updater->put_Type(M::MediaPlaybackType_Music);
                if (SUCCEEDED(updater->get_MusicProperties(&music))) {
                    music->put_Title(StringHandle(c.a));
                    music->put_Artist(StringHandle(c.b));
                    ComPtr<M::IMusicDisplayProperties2> album;
                    if (SUCCEEDED(music.As(&album))) album->put_AlbumTitle(StringHandle(c.c));
                }
                artwork(updater.Get(), c.d);
                updater->Update();
            }
        }
        const bool timelineChanged = !mediaUpdated || c.x != last.x || c.y != last.y;
        if (!mediaUpdated || hasTrack != hadTrack) controls->put_IsEnabled(hasTrack);
        if (!mediaUpdated || hasTrack != hadTrack || (hasTrack && isPlaying != wasPlaying)) {
            controls->put_PlaybackStatus(!hasTrack ? M::MediaPlaybackStatus_Closed :
                isPlaying ? M::MediaPlaybackStatus_Playing : M::MediaPlaybackStatus_Paused);
        }
        if (timeline && timelineChanged) {
            timeline->put_StartTime(0);
            timeline->put_EndTime(c.y*10000);
            timeline->put_MinSeekTime(0);
            timeline->put_MaxSeekTime(c.y*10000);
            timeline->put_Position(c.x*10000);
            advanced->UpdateTimelineProperties(timeline.Get());
        }
        mediaUpdated = true;
        last = c;
    }
    ~Desktop() { disconnect(); }
};

static bool hotkeys(HWND h, bool enable) {
    UINT keys[] = {VK_SPACE, VK_LEFT, VK_RIGHT};
    for (int i=0;i<3;i++) UnregisterHotKey(h,i+1);
    if (enable) for (int i=0;i<3;i++) {
        if (!RegisterHotKey(h,i+1,MOD_CONTROL|MOD_ALT|MOD_NOREPEAT,keys[i])) {
            hotkeys(h,false);
            return false;
        }
    }
    return true;
}
static LRESULT CALLBACK systemProc(HWND h, UINT msg, WPARAM w, LPARAM l) {
    if (msg == WM_NCCREATE)
        SetWindowLongPtrW(h, GWLP_USERDATA, LONG_PTR(reinterpret_cast<CREATESTRUCTW*>(l)->lpCreateParams));
    auto d = reinterpret_cast<Desktop*>(GetWindowLongPtrW(h, GWLP_USERDATA));
    if (d && d->event && msg && msg == d->tray.taskbarCreated) {
        d->tray.add();
        return 0;
    }
    if (d && d->event) switch(msg) {
    case Tray::callback:
        d->tray.handle(w, l, d->event);
        return 0;
    case Mailbox::wake: {
        Command c;
        while (d->next(c)) {
            if (c.op == L"exit") {
                if (d->tray.tracking) EndMenu();
                PostQuitMessage(0);
                break;
            }
            if (c.op == L"tray") {
                bool ok = d->tray.open(h, c.a);
                // A timed-out caller has already switched to its fallback.
                if (!d->event(L"tray", ok ? L"1" : L"0") || !ok) d->tray.close();
            }
            if (c.op == L"tooltip") d->tray.tooltip(c.a);
            if (c.op == L"notify") d->tray.notify(c.a, c.b);
            if (c.op == L"media") d->update(c);
            if (c.op == L"action") d->event(L"command",c.a.c_str());
            if (c.op == L"keys") {
                bool ok = hotkeys(h,c.x!=0);
                d->keysEnabled = ok && c.x!=0;
                d->event(L"keys",ok ? L"1" : L"0");
            }
        }
        return 0;
    }
    case WM_HOTKEY:
        if (d->keysEnabled && w >= 1 && w <= 3) d->event(L"command",w == 1 ? L"toggle" : w == 2 ? L"previous" : L"next");
        return 0;
    case WM_POWERBROADCAST:
        if (w == PBT_APMSUSPEND) d->event(L"command", L"suspend");
        if (w == PBT_APMRESUMEAUTOMATIC) d->event(L"command", L"resume");
        return TRUE;
    case WM_CLOSE: d->event(L"command", L"quit"); return 0;
    case WM_DESTROY: hotkeys(h,false); PostQuitMessage(0); return 0;
    }
    return DefWindowProcW(h,msg,w,l);
}

EXPORT int codaPost(ID id, LPCWSTR op, LPCWSTR a, LPCWSTR b, LPCWSTR c, LPCWSTR d, ID x, ID y, ID z) {
    return Mailbox::post(id,{op,a,b,c,d,x,y,z});
}
EXPORT void codaDesktop(ID id, Event event) {
    auto initialized = RoInitialize(RO_INIT_SINGLETHREADED);
    {
        Desktop desktop(id,event);
        WNDCLASSW wc{};
        wc.hInstance = GetModuleHandleW(nullptr);
        wc.lpfnWndProc = systemProc;
        wc.lpszClassName = L"Coda.SystemEvents";
        RegisterClassW(&wc);
        auto h = CreateWindowW(wc.lpszClassName,L"Coda",WS_OVERLAPPED,0,0,1,1,nullptr,nullptr,wc.hInstance,&desktop);
        if (h) {
            desktop.attach(h);
            event(L"ready",SUCCEEDED(initialized) && desktop.initMedia() ? L"1": L"0");
            MSG msg;
            while (GetMessageW(&msg,nullptr,0,0)>0) { TranslateMessage(&msg); DispatchMessageW(&msg); }
            desktop.tray.close();
            desktop.detach();
            // Remove WinRT handlers on their owning STA before destroying
            // the window used in GetForWindow. No JVM callbacks after detach.
            desktop.disconnect();
            hotkeys(h,false);
            if (IsWindow(h)) DestroyWindow(h);
        }
    }
    if (SUCCEEDED(initialized)) RoUninitialize();
}

static bool mesaSoftwareGL(HDC dc) {
    PIXELFORMATDESCRIPTOR format{};
    format.nSize = sizeof(format);
    format.nVersion = 1;
    format.dwFlags = PFD_DRAW_TO_WINDOW | PFD_SUPPORT_OPENGL;
    format.iPixelType = PFD_TYPE_RGBA;
    format.cColorBits = 24;
    int index = ChoosePixelFormat(dc, &format);
    if (!index || !SetPixelFormat(dc, index, &format)) return false;
    HGLRC context = wglCreateContext(dc);
    if (!context) return false;
    bool software = false;
    if (wglMakeCurrent(dc, context)) {
        if (auto name = glGetString(GL_RENDERER)) {
            std::string_view renderer(reinterpret_cast<const char*>(name));
            software = renderer.starts_with("llvmpipe") || renderer.starts_with("softpipe");
        }
        wglMakeCurrent(nullptr, nullptr);
    }
    wglDeleteContext(context);
    return software;
}

// Wine can expose a virtual hardware adapter even when Mesa draws entirely
// on the CPU. Only probe there, without disturbing a caller's active context.
// Real GPUs and an inconclusive probe retain the normal Skiko selection.
static bool wineSoftwareGL() {
    auto ntdll = GetModuleHandleW(L"ntdll.dll");
    if (!ntdll || !GetProcAddress(ntdll, "wine_get_version") || wglGetCurrentContext()) return false;
    HWND window = CreateWindowExW(0, L"STATIC", L"", WS_POPUP, 0, 0, 1, 1, nullptr, nullptr, nullptr, nullptr);
    if (!window) return false;
    HDC dc = GetDC(window);
    const bool software = dc && mesaSoftwareGL(dc);
    if (dc) ReleaseDC(window, dc);
    DestroyWindow(window);
    return software;
}

// A WARP device accepts Direct3D commands but evaluates every pixel on the
// CPU. Prefer the application's cached software path if DXGI sees no GPU.
static int dxgiAdapter() {
    ComPtr<IDXGIFactory1> factory;
    if (FAILED(CreateDXGIFactory1(IID_PPV_ARGS(&factory)))) return -1;
    for (UINT index = 0; ; ++index) {
        ComPtr<IDXGIAdapter1> adapter;
        const HRESULT found = factory->EnumAdapters1(index, &adapter);
        if (found == DXGI_ERROR_NOT_FOUND) return 0;
        DXGI_ADAPTER_DESC1 info{};
        if (FAILED(found) || FAILED(adapter->GetDesc1(&info))) return -1;
        if (!(info.Flags & DXGI_ADAPTER_FLAG_SOFTWARE) &&
            !(info.VendorId == 0x1414 && info.DeviceId == 0x008c)) return 1;
    }
}

EXPORT int codaGraphicsAdapter() {
    const int adapter = dxgiAdapter();
    // A software GL driver alone does not rule out explicit Direct3D.
    return adapter == 1 && wineSoftwareGL() ? 2 : adapter;
}
