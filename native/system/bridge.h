// SPDX-License-Identifier: AGPL-3.0-or-later
#pragma once
#define NOMINMAX
#include <windows.h>
#include <wrl/client.h>
#include <functional>
#include <memory>
#include <mutex>
#include <deque>
#include <map>
#include <atomic>
#include <string>

#define EXPORT extern "C" __declspec(dllexport)
using Microsoft::WRL::ComPtr;
using Text = std::wstring;
using Event = int (*)(const wchar_t*, const wchar_t*);
using ID = long long;

// Only the apartment thread may use a controller or a WinRT object. Copy
// commands from the JVM, never dereference memory sent by a window message.
struct Command {
    Text op, a, b, c, d;
    ID x = 0, y = 0, z = 0;
    std::string bytes;
};
struct Mailbox {
    static constexpr UINT wake = WM_APP + 10;
    static inline std::mutex guard;
    static inline std::map<ID, Mailbox*> boxes;
    HWND hwnd = nullptr;
    std::deque<Command> queue;
    ID id;
    Event event;
    Mailbox(ID key, Event callback) : id(key), event(callback) {}
    void attach(HWND h) {
        std::lock_guard lock(guard);
        hwnd = h;
        boxes[id] = this;
    }
    void detach() {
        std::lock_guard lock(guard);
        boxes.erase(id);
        hwnd = nullptr;
        event = nullptr;
    }
    static int post(ID id, Command cmd) {
        std::lock_guard lock(guard);
        auto it = boxes.find(id);
        if (it == boxes.end()) return 0;
        auto box = it->second;
        if (box->queue.size() >= 128 && cmd.op != L"exit") return 0;
        if (!PostMessageW(box->hwnd, wake, 0, 0)) return 0;
        if (cmd.op == L"exit") box->queue.clear();
        box->queue.push_back(std::move(cmd));
        return 1;
    }
    bool next(Command &cmd) {
        std::lock_guard lock(guard);
        if (queue.empty()) return false;
        cmd = std::move(queue.front());
        queue.pop_front();
        return true;
    }
};

template<class I, class... A>
struct Handler final : I {
    std::atomic_ulong count{1};
    // WebView2 handlers close over apartment-affine state. Only explicitly
    // thread-safe delegates may advertise the WinRT agile marker.
    bool agile = false;
    std::function<HRESULT(A...)> fn;
    explicit Handler(std::function<HRESULT(A...)> f) : fn(std::move(f)) {}
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID iid, void **out) override {
        if (!out) return E_POINTER;
        *out = nullptr;
        if (iid != __uuidof(IUnknown) && iid != __uuidof(I) && (!agile || iid != __uuidof(IAgileObject)))
            return E_NOINTERFACE;
        *out = static_cast<I*>(this);
        AddRef();
        return S_OK;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return ++count; }
    ULONG STDMETHODCALLTYPE Release() override {
        auto n = --count;
        if (!n) delete this;
        return n;
    }
    HRESULT STDMETHODCALLTYPE Invoke(A... args) override {
        try { return fn(args...); } catch (...) { return E_FAIL; }
    }
};
template<class I, class... A, class F>
ComPtr<I> handle(F f, bool agile = false) {
    ComPtr<I> ptr;
    auto *handler = new Handler<I, A...>(std::move(f));
    handler->agile = agile;
    ptr.Attach(handler);
    return ptr;
}
