// SPDX-License-Identifier: AGPL-3.0-or-later
#include "bridge.h"
#include <WebView2.h>
#include <web-iids.h>
#include <shlwapi.h>

using Browser = ICoreWebView2;
using Controller = ICoreWebView2Controller;
using Environment = ICoreWebView2Environment;
#define TRY(call) do { auto result_ = (call); if (FAILED(result_)) return result_; } while (false)
struct Wide {
    LPWSTR ptr = nullptr;
    LPWSTR* operator&() { return &ptr; }
    ~Wide() { CoTaskMemFree(ptr); }
    operator LPCWSTR() const { return ptr ? ptr : L""; }
};

static Text quote(LPCWSTR value) {
    static constexpr wchar_t hex[] = L"0123456789abcdef";
    Text out = L"\"";
    for (; *value; ++value) {
        wchar_t ch = *value;
        if (ch == L'"' || ch == L'\\') {
            out += L'\\';
            out += ch;
        } else if (ch < 32) {
            out += L"\\u00";
            out += hex[(ch >> 4) & 0xf];
            out += hex[ch & 0xf];
        } else {
            out += ch;
        }
    }
    return out + L'"';
}
static HRESULT cookieJson(ICoreWebView2CookieList* list, Text& out) {
    UINT count;
    TRY(list->get_Count(&count));
    if (count > 2048) return E_FAIL;
    out = L"[";
    for (UINT i=0;i<count;i++) {
        ComPtr<ICoreWebView2Cookie> item;
        Wide name, value, domain, path;
        TRY(list->GetValueAtIndex(i,&item));
        TRY(item->get_Name(&name));
        TRY(item->get_Value(&value));
        TRY(item->get_Domain(&domain));
        TRY(item->get_Path(&path));
        if (i) out += L",";
        out += L"{\"name\":" + quote(name) + L",\"value\":" + quote(value) +
               L",\"domain\":" + quote(domain) + L",\"path\":" + quote(path) + L"}";
        if (out.size() > 1048576) return E_FAIL;
    }
    out += L"]";
    return S_OK;
}

struct Web : Mailbox, std::enable_shared_from_this<Web> {
    using Mailbox::Mailbox;
    ComPtr<Environment> environment;
    ComPtr<Controller> controller;
    ComPtr<ICoreWebView2_18> browser;
    ComPtr<ICoreWebView2CookieManager> jar;
    Text profile, html, agent, caption, origin;
    struct Pending {
        ComPtr<ICoreWebView2WebResourceRequestedEventArgs> args;
        ComPtr<ICoreWebView2Deferral> deferral;
    };
    std::map<Text, Pending> resources;
    static constexpr size_t maxPendingResources = 64;
    ID sequence = 0;
    HRESULT respond(const Command& cmd) {
        auto entry = resources.extract(cmd.a);
        if (!entry) return S_OK; // cancelled document
        auto& pending = entry.mapped();
        ComPtr<IStream> stream;
        if (cmd.x == 200 && !cmd.bytes.empty()) stream.Attach(SHCreateMemStream(
            reinterpret_cast<const BYTE*>(cmd.bytes.data()), cmd.bytes.size()));
        const bool ok = cmd.x == 200 && (cmd.bytes.empty() || stream);
        ComPtr<ICoreWebView2WebResourceResponse> response;
        Text headers = L"Content-Type: " + cmd.b + L"\r\nCache-Control: no-store";
        if (ok && cmd.y == 1) headers += L"\r\nAccess-Control-Allow-Origin: " + origin;
        HRESULT hr = environment->CreateWebResourceResponse(stream.Get(), ok ? 200 : 403,
            ok ? L"OK" : L"Blocked",headers.c_str(),&response);
        if (SUCCEEDED(hr)) hr = pending.args->put_Response(response.Get());
        if (FAILED(hr)) browser->Stop();
        pending.deferral->Complete();
        return hr;
    }
    void cancelResources() {
        while (!resources.empty()) respond({L"resource", resources.begin()->first, L"text/plain"});
    }
    HWND confirm = nullptr;
    bool allowNavigation = false, serveDocument = false, loaded = false;
    void resize() {
        RECT bounds{};
        if (!hwnd || !GetClientRect(hwnd,&bounds)) return;
        if (confirm) {
            bounds.bottom = std::max<LONG>(0,bounds.bottom-44);
            MoveWindow(confirm,8,bounds.bottom+4,std::max<LONG>(1,bounds.right-16),36,true);
        }
        if (controller) controller->put_Bounds(bounds);
    }
    void show(bool visible) {
        if (controller) controller->put_IsVisible(visible);
        ShowWindow(hwnd,visible ? SW_SHOWNORMAL : SW_HIDE);
        if (visible) SetForegroundWindow(hwnd);
    }
    void title() {
        const auto label = html.empty() ? L"Coda 登录  |  " : L"Coda 插件脚本验证  |  ";
        SetWindowTextW(hwnd,(label + origin + L"  —  " + caption).c_str());
    }
    void fail(LPCWSTR code = L"page-lost") {
        if (event) event(L"error",code);
        if (hwnd) PostMessageW(hwnd,WM_APP+1,0,0);
    }
    HRESULT serve(ICoreWebView2WebResourceRequestedEventArgs* args) {
        ComPtr<ICoreWebView2WebResourceRequest> request;
        COREWEBVIEW2_WEB_RESOURCE_CONTEXT context;
        Wide url,method;
        TRY(args->get_Request(&request));
        TRY(request->get_Uri(&url));
        TRY(request->get_Method(&method));
        TRY(args->get_ResourceContext(&context));
        bool document = context == COREWEBVIEW2_WEB_RESOURCE_CONTEXT_DOCUMENT;
        bool synthetic = !html.empty() && document && serveDocument && event(L"document",url);
        if (html.empty() && event(L"resource",url)) return S_OK;
        // Programmable pages never issue native network requests. The host
        // resolves and validates every GET and returns bytes on this STA.
        if (!html.empty() && !document && !wcscmp(method,L"GET") && resources.size() < maxPendingResources &&
            (context == COREWEBVIEW2_WEB_RESOURCE_CONTEXT_IMAGE || context == COREWEBVIEW2_WEB_RESOURCE_CONTEXT_FONT ||
             context == COREWEBVIEW2_WEB_RESOURCE_CONTEXT_STYLESHEET || context == COREWEBVIEW2_WEB_RESOURCE_CONTEXT_SCRIPT)) {
            ComPtr<ICoreWebView2HttpRequestHeaders> headers;
            Wide requestedOrigin;
            const bool cors = SUCCEEDED(request->get_Headers(&headers)) && headers &&
                SUCCEEDED(headers->GetHeader(L"Origin", &requestedOrigin)) && origin == static_cast<LPCWSTR>(requestedOrigin);
            Text token = (cors ? L"asset-cors-" : L"asset-") + std::to_wstring(++sequence);
            Pending pending;
            pending.args = args;
            TRY(args->GetDeferral(&pending.deferral));
            resources.emplace(token, std::move(pending));
            if (!event(token.c_str(),url)) return respond({L"resource",token,L"text/plain"});
            return S_OK;
        }
        ComPtr<ICoreWebView2WebResourceResponse> response;
        ComPtr<IStream> stream;
        if (synthetic) {
            serveDocument = false;
            int n = WideCharToMultiByte(CP_UTF8,0,html.data(),html.size(),nullptr,0,nullptr,nullptr);
            std::string bytes(n,0);
            WideCharToMultiByte(CP_UTF8,0,html.data(),html.size(),bytes.data(),n,nullptr,nullptr);
            stream.Attach(SHCreateMemStream(reinterpret_cast<const BYTE*>(bytes.data()),n));
            if (!stream) return E_OUTOFMEMORY;
        }
        TRY(environment->CreateWebResourceResponse(stream.Get(),synthetic ? 200 : 403,
            synthetic ? L"OK" : L"Blocked", L"Content-Type: text/html; charset=UTF-8\r\nCache-Control: no-store\r\nX-DNS-Prefetch-Control: off",&response));
        return args->put_Response(response.Get());
    }
    HRESULT configure(Controller* created) {
        controller = created;
        ComPtr<ICoreWebView2Controller4> drop;
        TRY(controller.As(&drop));
        TRY(drop->put_AllowExternalDrop(false));
        ComPtr<Browser> base;
        TRY(controller->get_CoreWebView2(&base));
        TRY(base.As(&browser));
        TRY(browser->get_CookieManager(&jar));
        ComPtr<ICoreWebView2Settings> settings;
        ComPtr<ICoreWebView2Settings4> secure;
        TRY(browser->get_Settings(&settings));
        TRY(settings.As(&secure));
        TRY(secure->put_AreDevToolsEnabled(false));
        TRY(secure->put_IsStatusBarEnabled(false));
        TRY(secure->put_IsBuiltInErrorPageEnabled(false));
        TRY(secure->put_AreHostObjectsAllowed(false));
        TRY(secure->put_AreDefaultContextMenusEnabled(false));
        TRY(secure->put_AreDefaultScriptDialogsEnabled(false));
        TRY(secure->put_AreBrowserAcceleratorKeysEnabled(false));
        TRY(secure->put_IsGeneralAutofillEnabled(false));
        TRY(secure->put_IsPasswordAutosaveEnabled(false));
        TRY(secure->put_IsWebMessageEnabled(!html.empty()));
        if (!agent.empty()) TRY(secure->put_UserAgent(agent.c_str()));
        Wide actual;
        TRY(secure->get_UserAgent(&actual));
        EventRegistrationToken token;
        // Keep callbacks weak. Commands and all WebView callbacks run on this STA.
#define ON(name,arg,...) do { \
    auto handler = handle<ICoreWebView2##arg##EventHandler,Browser*,ICoreWebView2##arg##EventArgs*>( \
        [weak=weak_from_this()](Browser*,auto* args) -> HRESULT { \
            auto self = weak.lock(); if (!self || !self->event) return E_ABORT; \
            __VA_ARGS__ }); \
    TRY(browser->add_##name(handler.Get(),&token)); \
} while(false)
        ON(PermissionRequested,PermissionRequested, return args->put_State(COREWEBVIEW2_PERMISSION_STATE_DENY););
        ON(BasicAuthenticationRequested,BasicAuthenticationRequested, return args->put_Cancel(true););
        ON(ClientCertificateRequested,ClientCertificateRequested,
            TRY(args->put_Cancel(true));
            return args->put_Handled(true););
        ON(DownloadStarting,DownloadStarting, return args->put_Cancel(true););
        ON(LaunchingExternalUriScheme,LaunchingExternalUriScheme,
            TRY(args->put_Cancel(true));
            Wide url;
            TRY(args->get_Uri(&url));
            if (self->html.empty()) self->event(L"scheme",url);
            return S_OK;);
        ON(NewWindowRequested,NewWindowRequested, return args->put_Handled(true););
        ON(ProcessFailed,ProcessFailed,
            COREWEBVIEW2_PROCESS_FAILED_KIND kind;
            TRY(args->get_ProcessFailedKind(&kind));
            if (!self->html.empty() && kind == COREWEBVIEW2_PROCESS_FAILED_KIND_RENDER_PROCESS_EXITED)
                self->event(L"lost",L"");
            else self->fail();
            return S_OK;);
        ON(NavigationStarting,NavigationStarting,
            TRY(args->put_Cancel(true));
            Wide url;
            TRY(args->get_Uri(&url));
            if ((!self->html.empty() && !self->allowNavigation) || !self->event(L"nav",url)) return S_OK;
            self->allowNavigation = false;
            self->loaded = false;
            if (self->confirm) EnableWindow(self->confirm,false);
            return args->put_Cancel(false););
        ON(FrameNavigationStarting,NavigationStarting,
            TRY(args->put_Cancel(true));
            Wide url;
            TRY(args->get_Uri(&url));
            if (self->html.empty() && (!wcscmp(url,L"about:blank") || self->event(L"frame",url)))
                return args->put_Cancel(false);
            return S_OK;);
        ON(SourceChanged,SourceChanged,
            Wide url;
            TRY(self->browser->get_Source(&url));
            self->event(L"source",url);
            return S_OK;);
        ON(NavigationCompleted,NavigationCompleted,
            BOOL success = false;
            COREWEBVIEW2_WEB_ERROR_STATUS status;
            TRY(args->get_IsSuccess(&success));
            if (!success) {
                TRY(args->get_WebErrorStatus(&status));
                if (status != COREWEBVIEW2_WEB_ERROR_STATUS_OPERATION_CANCELED) self->fail(L"network");
            } else {
                self->loaded = true;
                if (self->confirm) EnableWindow(self->confirm,true);
            }
            return S_OK;);
        TRY(browser->AddWebResourceRequestedFilter(L"*",COREWEBVIEW2_WEB_RESOURCE_CONTEXT_ALL));
        ON(WebResourceRequested,WebResourceRequested,
            HRESULT hr = self->serve(args);
            if (FAILED(hr)) { self->browser->Stop(); self->fail(); }
            return hr;);
        if (!html.empty()) {
            ON(WebMessageReceived,WebMessageReceived,
                Wide url, data;
                TRY(args->get_Source(&url));
                if (!self->event(L"document",url)) return S_OK;
                TRY(args->TryGetWebMessageAsString(&data));
                if (wcslen(data) <= 1048576) self->event(L"message",data);
                else self->fail(L"invalid-argument");
                return S_OK;);
        }
#undef ON
        resize();
        TRY(controller->put_IsVisible(false));
        event(L"ready",actual);
        return S_OK;
    }
    HRESULT create(Environment* env) {
        environment = env;
        ComPtr<ICoreWebView2Environment10> modern;
        ComPtr<ICoreWebView2ControllerOptions> opts;
        TRY(environment.As(&modern));
        Wide folder;
        TRY(modern->get_UserDataFolder(&folder));
        Text actualFolder = static_cast<LPCWSTR>(folder);
        while (!profile.empty() && profile.back() == L'\\') profile.pop_back();
        while (!actualFolder.empty() && actualFolder.back() == L'\\') actualFolder.pop_back();
        if (profile.empty() || CompareStringOrdinal(profile.c_str(),-1,actualFolder.c_str(),-1,true) != CSTR_EQUAL)
            return E_ACCESSDENIED;
        TRY(modern->CreateCoreWebView2ControllerOptions(&opts));
        TRY(opts->put_IsInPrivateModeEnabled(true));
        auto done = handle<ICoreWebView2CreateCoreWebView2ControllerCompletedHandler,HRESULT,Controller*>(
            [weak=weak_from_this()](HRESULT hr,Controller* c) {
                if (auto s=weak.lock(); s && s->event && (FAILED(hr) || !c || FAILED(s->configure(c))))
                    s->fail(L"unsupported");
                return S_OK;
            });
        return modern->CreateCoreWebView2ControllerWithOptions(hwnd,opts.Get(),done.Get());
    }
    HRESULT command(const Command& c) {
        if (!browser) return E_ABORT;
        if (c.op == L"resource") return respond(c);
        if (c.op == L"navigate") {
            cancelResources();
            if (!html.empty()) html = c.b;
            allowNavigation = serveDocument = true;
            if (html.empty()) show(true);
            return browser->Navigate(c.a.c_str());
        }
        if (c.op == L"show") { caption = c.a; title(); show(true); event(L"shown",c.b.c_str()); }
        if (c.op == L"hide") show(false);
        if (c.op == L"origin") { origin = c.a; title(); }
        if (!html.empty() && c.op == L"eval") return browser->ExecuteScript(c.a.c_str(),nullptr);
        if (!html.empty() && c.op == L"reply") return browser->PostWebMessageAsString(c.a.c_str());
        if (c.op == L"cookie") {
            ComPtr<ICoreWebView2Cookie> cookie;
            TRY(jar->CreateCookie(c.a.c_str(),c.b.c_str(),c.c.c_str(),c.d.c_str(),&cookie));
            TRY(cookie->put_IsSecure(c.x!=0));
            TRY(cookie->put_IsHttpOnly(c.y!=0));
            if (c.z) TRY(cookie->put_Expires(c.z/1000.0));
            return jar->AddOrUpdateCookie(cookie.Get());
        }
        if (c.op == L"cookies") {
            auto done = handle<ICoreWebView2GetCookiesCompletedHandler,HRESULT,ICoreWebView2CookieList*>(
                [weak=weak_from_this(),key=c.b](HRESULT hr,ICoreWebView2CookieList* list) {
                    auto s=weak.lock();
                    if (s && s->event) {
                        Text rows;
                        if (FAILED(hr) || !list || FAILED(cookieJson(list,rows))) s->fail(L"session-lost");
                        else s->event(key.c_str(),rows.c_str());
                    }
                    return S_OK;
                });
            return jar->GetCookies(c.a.c_str(),done.Get());
        }
        return S_OK;
    }
};

static LRESULT CALLBACK webProc(HWND h, UINT msg, WPARAM w, LPARAM l) {
    if (msg == WM_NCCREATE)
        SetWindowLongPtrW(h,GWLP_USERDATA,LONG_PTR(reinterpret_cast<CREATESTRUCTW*>(l)->lpCreateParams));
    auto s = reinterpret_cast<Web*>(GetWindowLongPtrW(h,GWLP_USERDATA));
    if (s && s->event) switch(msg) {
    case Mailbox::wake: {
        Command c;
        while (s->next(c)) {
            if (c.op == L"exit") { PostQuitMessage(0); break; }
            if (FAILED(s->command(c))) { s->fail(); break; }
        }
        return 0;
    }
    case WM_SIZE: s->resize(); return 0;
    case WM_MOVE: if (s->controller) s->controller->NotifyParentWindowPositionChanged(); break;
    case WM_COMMAND:
        if (s->confirm && HWND(l) == s->confirm && s->loaded) s->event(L"confirm",L"");
        return 0;
    case WM_CLOSE:
        if (s->html.empty()) s->fail(L"cancelled");
        else {
            s->show(false);
            s->event(L"dismiss",L"");
            if (s->browser) s->browser->ExecuteScript(L"window.dispatchEvent(new Event('coda:dismiss'))",nullptr);
        }
        return 0;
    case WM_APP+1: PostQuitMessage(0); return 0;
    }
    return DefWindowProcW(h,msg,w,l);
}

static HMODULE webLoader(LPCWSTR loader) {
    // Keep a successful load resident for outstanding asynchronous COM callbacks.
    static std::mutex guard;
    static HMODULE dll = nullptr;
    std::lock_guard lock(guard);
    if (!dll) dll = LoadLibraryExW(loader, nullptr, LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_SYSTEM32);
    return dll;
}

EXPORT void codaWeb(ID id, Event event, LPCWSTR loader, LPCWSTR profile, LPCWSTR html,
                    LPCWSTR agent, LPCWSTR caption, LPCWSTR button, LPCWSTR origin) {
    if (FAILED(CoInitializeEx(nullptr,COINIT_APARTMENTTHREADED))) return;
    HMODULE dll = webLoader(loader);
    auto create=dll ? reinterpret_cast<decltype(&CreateCoreWebView2EnvironmentWithOptions)>(
        GetProcAddress(dll,"CreateCoreWebView2EnvironmentWithOptions")) : nullptr;
    auto s=std::make_shared<Web>(id,event);
    s->profile=profile; s->html=html; s->agent=agent; s->caption=caption; s->origin=origin;
    WNDCLASSW wc{};
    wc.hInstance=GetModuleHandleW(nullptr);
    wc.lpfnWndProc=webProc;
    wc.lpszClassName=L"Coda.SignIn";
    wc.hCursor=LoadCursor(nullptr,IDC_ARROW);
    wc.hbrBackground=HBRUSH(COLOR_WINDOW+1);
    RegisterClassW(&wc);
    RECT rect{};
    SystemParametersInfoW(SPI_GETWORKAREA,0,&rect,0);
    int width=std::min<int>(840,rect.right-rect.left), height=std::min<int>(780,rect.bottom-rect.top);
    HWND h=CreateWindowW(wc.lpszClassName,L"Coda",WS_OVERLAPPEDWINDOW,
        (rect.right+rect.left-width)/2,(rect.top+rect.bottom-height)/2,width,height,nullptr,nullptr,wc.hInstance,s.get());
    if (h && create) {
        s->attach(h);
        s->title();
        if (*button) s->confirm=CreateWindowW(L"BUTTON",button,WS_CHILD|WS_VISIBLE|WS_DISABLED|BS_PUSHBUTTON,
            0,0,1,1,h,nullptr,wc.hInstance,nullptr);
        auto done=handle<ICoreWebView2CreateCoreWebView2EnvironmentCompletedHandler,HRESULT,Environment*>(
            [weak=s->weak_from_this()](HRESULT hr,Environment* env) {
                if (auto self=weak.lock(); self && self->event && (FAILED(hr) || !env || FAILED(self->create(env))))
                    self->fail(L"unsupported");
                return S_OK;
            });
        if (event(L"attached",L"") && SUCCEEDED(create(nullptr,profile,nullptr,done.Get()))) {
            MSG msg;
            while (GetMessageW(&msg,nullptr,0,0)>0) { TranslateMessage(&msg); DispatchMessageW(&msg); }
        } else event(L"error",L"unsupported");
        s->detach();
        s->cancelResources();
        if (s->controller) s->controller->Close();
    } else event(L"error",L"unsupported");
    if (h) DestroyWindow(h);
    s.reset();
    CoUninitialize();
}

EXPORT int codaResource(ID id, LPCWSTR token, LPCWSTR mime, const char *data, int size, int status, int cors) {
    if (size < 0 || size > 4194304 || (status != 200 && status != 403) ||
        (size > 0 && (!data || status != 200))) return 0;
    Command command{L"resource", token, mime};
    command.x = status;
    command.y = cors;
    if (size > 0) command.bytes.assign(data, size);
    return Mailbox::post(id,std::move(command));
}
