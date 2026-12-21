// SPDX-License-Identifier: AGPL-3.0-or-later
#include "bridge.h"
#include <commctrl.h>
#include <dwmapi.h>
#include <windowsx.h>
#include <cstdlib>

namespace {
// The HWND keeps WS_CAPTION, WS_THICKFRAME and its system menu. Only the client
// rectangle changes. All subclass operations run on the AWT native window thread.
constexpr UINT_PTR id = 1;
UINT configureMessage() {
    static const UINT value = RegisterWindowMessageW(L"Coda.Window.TitleBar.1");
    return value;
}
struct Caption {
    int left, rightInset, height, handle;
    RECT zoom;
    Event callback = nullptr;
    int hovered = 0;
    int pressed = 0;
};
std::mutex guard;
std::map<HWND, Caption> regions;
std::atomic<HWND> installing = nullptr;
std::atomic<int> activeButtons{0};

bool owned(HWND h) {
    DWORD process = 0;
    return h && GetWindowThreadProcessId(h, &process) && process == GetCurrentProcessId();
}

int button(int zone) {
    return zone == HTMINBUTTON || zone == HTMAXBUTTON || zone == HTCLOSE ? zone : 0;
}

// While captured, keep the original target even if the pointer leaves it.
// Only changes to the visible state need a trip to the Swing event queue.
bool syncButton(HWND h, int hovered, int pressed = 0, bool tracking = false) {
    Event cb = nullptr;
    {
        std::lock_guard lock(guard);
        auto it = regions.find(h);
        if (it == regions.end()) return false;
        auto& r = it->second;
        if (tracking && r.pressed) return false;
        if (r.hovered == hovered && r.pressed == pressed) return false;
        if (!(r.hovered || r.pressed)) ++activeButtons;
        else if (!(hovered || pressed)) --activeButtons;
        const bool changed = r.hovered != hovered || (hovered && r.pressed != pressed);
        r.hovered = hovered;
        r.pressed = pressed;
        if (changed) cb = r.callback;
    }
    if (cb) cb(L"caption", std::to_wstring(pressed ? -hovered : hovered).c_str());
    return true;
}

int pressedButton(HWND h) {
    std::lock_guard lock(guard);
    auto it = regions.find(h);
    return it == regions.end() ? 0 : it->second.pressed;
}

int hit(HWND frame, POINT p) {
    RECT bounds{};
    if (!GetClientRect(frame, &bounds) || !ScreenToClient(frame, &p) || !PtInRect(&bounds, p))
        return HTNOWHERE;
    std::lock_guard lock(guard);
    auto it = regions.find(frame);
    if (it == regions.end()) return HTNOWHERE;
    const auto& r = it->second;
    // Equal-width buttons stay anchored during live resizing. Use the actual
    // measured pixels, including AWT scale overrides and fractional DPI.
    const int width = r.zoom.right - r.zoom.left;
    if (!IsZoomed(frame)) {
        const int grip = (width * 5 + 23) / 46;
        if (p.y < grip) {
            if (p.x < grip * 2) return HTTOPLEFT;
            if (p.x >= bounds.right - grip * 2) return HTTOPRIGHT;
            return HTTOP;
        }
    }
    if (width > 0 && p.y >= r.zoom.top && p.y < r.zoom.bottom) {
        const int right = bounds.right - p.x;
        if (right <= width) return HTCLOSE;
        if (right <= 2 * width) return HTMAXBUTTON;
        if (right <= 3 * width) return HTMINBUTTON;
    }
    if (p.y < r.height && p.x >= r.left && p.x < bounds.right - r.rightInset &&
        (r.handle == 0 || std::abs(2 * p.x - bounds.right) >= r.handle)) return HTCAPTION;
    return HTCLIENT;
}

POINT screenPoint(LPARAM lp) { return {GET_X_LPARAM(lp), GET_Y_LPARAM(lp)}; }

// Skiko may put a heavyweight canvas between the frame and the mouse. Let
// Windows continue hit testing through it only over actual non-client areas.
LRESULT CALLBACK canvasProc(HWND h, UINT msg, WPARAM wp, LPARAM lp, UINT_PTR, DWORD_PTR parent) {
    if (msg == WM_NCHITTEST) {
        int zone = hit(reinterpret_cast<HWND>(parent), screenPoint(lp));
        if (zone != HTCLIENT && zone != HTNOWHERE) return HTTRANSPARENT;
    } else if (msg == WM_MOUSEMOVE && activeButtons.load(std::memory_order_relaxed) > 0) {
        syncButton(reinterpret_cast<HWND>(parent), 0, 0, true);
    }
    if (msg == WM_NCDESTROY) RemoveWindowSubclass(h, canvasProc, id);
    return DefSubclassProc(h, msg, wp, lp);
}

BOOL CALLBACK canvas(HWND child, LPARAM parent) {
    if (GetWindowThreadProcessId(child, nullptr) == GetCurrentThreadId()) {
        if (parent) SetWindowSubclass(child, canvasProc, id, parent);
        else RemoveWindowSubclass(child, canvasProc, id);
    }
    return TRUE;
}

LRESULT CALLBACK frameProc(HWND, UINT, WPARAM, LPARAM, UINT_PTR, DWORD_PTR);

void detach(HWND h, bool refresh) {
    Event cb = nullptr;
    bool notifyClear = false;
    {
        std::lock_guard lock(guard);
        auto it = regions.find(h);
        if (it != regions.end()) {
            if (it->second.hovered || it->second.pressed) {
                --activeButtons;
                notifyClear = true;
            }
            cb = it->second.callback;
            regions.erase(it);
        }
    }
    EnumChildWindows(h, canvas, 0);
    RemoveWindowSubclass(h, frameProc, id);
    if (notifyClear && cb) cb(L"caption", L"0");
    if (refresh) SetWindowPos(h, nullptr, 0,0,0,0, SWP_FRAMECHANGED | SWP_NOZORDER | SWP_NOACTIVATE | SWP_NOSIZE | SWP_NOMOVE);
}

LRESULT CALLBACK frameProc(HWND h, UINT msg, WPARAM wp, LPARAM lp, UINT_PTR, DWORD_PTR) {
    if (msg == configureMessage()) {
        if (!wp) {
            detach(h, true);
            return 1;
        }
        if (installing != h) return 0;
        {
            std::lock_guard lock(guard);
            regions.try_emplace(h);
        }
        EnumChildWindows(h, canvas, reinterpret_cast<LPARAM>(h));
        if (SetWindowPos(h, nullptr, 0,0,0,0, SWP_FRAMECHANGED | SWP_NOZORDER | SWP_NOACTIVATE | SWP_NOSIZE | SWP_NOMOVE))
            return 1;
        detach(h, false);
        return 0;
    }
    switch (msg) {
    case WM_NCCALCSIZE: {
        // Both forms start with the proposed window RECT. Keep the system's
        // side/bottom borders and the hidden resize margin when maximized.
        auto rect = reinterpret_cast<RECT*>(lp);
        const RECT proposed = *rect;
        DefSubclassProc(h, msg, wp, lp);
        rect->top = proposed.top;
        if (IsZoomed(h)) {
            // AWT can place the maximized window asymmetrically outside the
            // work area, so the bottom resize margin need not match the top.
            MONITORINFO monitor{};
            monitor.cbSize = sizeof(monitor);
            if (GetMonitorInfoW(MonitorFromRect(&proposed, MONITOR_DEFAULTTONEAREST), &monitor) &&
                monitor.rcWork.top >= proposed.top && monitor.rcWork.top < rect->bottom)
                rect->top = monitor.rcWork.top;
            else
                rect->top += proposed.bottom - rect->bottom;
        }
        return 0;
    }
    case WM_NCHITTEST: {
        int zone = hit(h, screenPoint(lp));
        if (zone != HTNOWHERE) return zone;
        break;
    }
    case WM_NCMOUSEMOVE: {
        const int target = button(static_cast<int>(wp));
        if (syncButton(h, target, 0, true) && target) {
            TRACKMOUSEEVENT tme{sizeof(tme), TME_NONCLIENT | TME_LEAVE, h, 0};
            TrackMouseEvent(&tme);
        }
        // Let Windows handle HTMAXBUTTON hover for Windows 11 Snap Layouts.
        break;
    }
    case WM_NCMOUSELEAVE:
        syncButton(h, 0, 0, true);
        break;
    case WM_PARENTNOTIFY:
        if (LOWORD(wp) == WM_CREATE) EnumChildWindows(h, canvas, reinterpret_cast<LPARAM>(h));
        break;
    case WM_NCLBUTTONDOWN:
    case WM_NCLBUTTONDBLCLK:
        if (const int target = button(static_cast<int>(wp))) {
            SetCapture(h);
            syncButton(h, target, GetCapture() == h ? target : 0);
            return 0;
        }
        break;
    case WM_MOUSEMOVE:
    case WM_LBUTTONUP: {
        if (!activeButtons.load(std::memory_order_relaxed)) break;
        const int pressed = pressedButton(h);
        if (!pressed || GetCapture() != h) break;
        POINT p = screenPoint(lp);
        ClientToScreen(h, &p);
        const int target = button(hit(h, p));
        if (msg == WM_MOUSEMOVE) {
            syncButton(h, target == pressed ? target : 0, pressed);
        } else {
            syncButton(h, target);
            ReleaseCapture();
            if (target == pressed) {
                const auto command = target == HTCLOSE ? SC_CLOSE : target == HTMINBUTTON ? SC_MINIMIZE :
                                     IsZoomed(h) ? SC_RESTORE : SC_MAXIMIZE;
                PostMessageW(h, WM_SYSCOMMAND, command, 0);
            }
        }
        return 0;
    }
    case WM_CAPTURECHANGED:
        // ReleaseCapture also sends this synchronously on a successful click.
        if (pressedButton(h)) syncButton(h, 0);
        break;
    case WM_CANCELMODE:
    case WM_KILLFOCUS:
        syncButton(h, 0);
        break;
    case WM_NCDESTROY:
        detach(h, false);
        break;
    }
    return DefSubclassProc(h, msg, wp, lp);
}

// Swing's EDT is not the owner of its native HWND. Use a one-message rendezvous
// on that window's thread. No pointers or Java callbacks cross the message queue.
LRESULT CALLBACK attach(int code, WPARAM wp, LPARAM lp) {
    if (code == HC_ACTION) {
        auto m = reinterpret_cast<const CWPSTRUCT*>(lp);
        if (m->message == WM_NULL && m->hwnd == installing)
            SetWindowSubclass(m->hwnd, frameProc, id, 0);
    }
    return CallNextHookEx(nullptr, code, wp, lp);
}
}

EXPORT int codaTitleBar(HWND h, int enable) {
    const UINT configure = configureMessage();
    if (!configure || !owned(h) || GetAncestor(h, GA_ROOT) != h) return 0;
    HHOOK hook = nullptr;
    if (enable) {
        BOOL composited = FALSE;
        auto style = GetWindowLongPtrW(h, GWL_STYLE);
        constexpr auto required = WS_CAPTION | WS_THICKFRAME | WS_MAXIMIZEBOX | WS_MINIMIZEBOX;
        if ((style & required) != required || FAILED(DwmIsCompositionEnabled(&composited)) || !composited) return 0;
        // Some desktops report composition globally but still draw an external
        // caption over the extended client area. Keep the system frame there.
        BOOL rendersFrame = FALSE;
        if (FAILED(DwmGetWindowAttribute(h, DWMWA_NCRENDERING_ENABLED, &rendersFrame, sizeof(rendersFrame))) ||
            !rendersFrame) return 0;
        HWND expected = nullptr;
        if (!installing.compare_exchange_strong(expected, h)) return 0;
        auto thread = GetWindowThreadProcessId(h, nullptr);
        if (thread) hook = SetWindowsHookExW(WH_CALLWNDPROC, attach, nullptr, thread);
        if (!hook) { installing = nullptr; return 0; }
        SendMessageTimeoutW(h, WM_NULL, 0, 0, SMTO_ABORTIFHUNG | SMTO_ERRORONEXIT, 1000, nullptr);
        UnhookWindowsHookEx(hook);
    }
    DWORD_PTR result = 0;
    auto sent = SendMessageTimeoutW(h, configure, enable, 0, SMTO_ABORTIFHUNG | SMTO_ERRORONEXIT, 1000, &result);
    if (hook) installing = nullptr;
    if (!sent || (enable && result != 1)) PostMessageW(h, configure, 0, 0);
    return sent && result == 1;
}

EXPORT void codaTitleArea(HWND h, int left, int rightInset, int height, int handle,
                          int x, int y, int endX, int endY) {
    std::lock_guard lock(guard);
    auto it = regions.find(h);
    if (it != regions.end()) {
        it->second.left = left;
        it->second.rightInset = rightInset;
        it->second.height = height;
        it->second.handle = handle;
        it->second.zoom = {x, y, endX, endY};
    }
}

EXPORT void codaTitleWatch(HWND h, Event callback) {
    if (!owned(h)) return;
    std::lock_guard lock(guard);
    auto it = regions.find(h);
    if (it != regions.end()) it->second.callback = callback;
}
