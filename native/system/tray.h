// SPDX-License-Identifier: AGPL-3.0-or-later
#pragma once
#include "bridge.h"
#include <shellapi.h>

// Owned exclusively by the desktop STA. Use the shell's Unicode menu rendering
// instead of the AWT Windows menu peer's logical-font character conversion.
struct Tray {
    static constexpr UINT callback = WM_APP + 11;
    const UINT taskbarCreated = RegisterWindowMessageW(L"TaskbarCreated");
    NOTIFYICONDATAW icon{};
    bool tracking = false;
    ULONGLONG lastClick = 0;

    bool add() {
        if (!icon.hIcon) return false;
        icon.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP | NIF_SHOWTIP;
        if (!Shell_NotifyIconW(NIM_ADD, &icon)) return false;
        icon.uVersion = NOTIFYICON_VERSION_4;
        if (Shell_NotifyIconW(NIM_SETVERSION, &icon)) return true;
        Shell_NotifyIconW(NIM_DELETE, &icon);
        return false;
    }

    bool open(HWND h, const Text& launcher) {
        if (icon.hIcon) close();
        icon.cbSize = sizeof(icon);
        icon.hWnd = h;
        icon.uID = 1;
        icon.uCallbackMessage = callback;
        wcscpy_s(icon.szTip, L"Coda");
        // The launcher contains the full multi-resolution Coda icon.
        return ExtractIconExW(launcher.c_str(), 0, nullptr, &icon.hIcon, 1) == 1 && add();
    }

    void close() {
        if (!icon.hIcon) return;
        Shell_NotifyIconW(NIM_DELETE, &icon);
        DestroyIcon(icon.hIcon);
        icon.hIcon = nullptr;
    }
    ~Tray() { close(); }

    void tooltip(const Text& label) {
        if (!icon.hIcon || label == icon.szTip) return;
        icon.uFlags = NIF_TIP | NIF_SHOWTIP;
        wcsncpy_s(icon.szTip, label.c_str(), _TRUNCATE);
        Shell_NotifyIconW(NIM_MODIFY, &icon);
    }

    void notify(const Text& title, const Text& text) {
        if (!icon.hIcon) return;
        auto data = icon;
        data.uFlags = NIF_INFO | NIF_SHOWTIP;
        data.dwInfoFlags = NIIF_INFO;
        wcsncpy_s(data.szInfoTitle, title.c_str(), _TRUNCATE);
        wcsncpy_s(data.szInfo, text.c_str(), _TRUNCATE);
        Shell_NotifyIconW(NIM_MODIFY, &data);
    }

    void handle(WPARAM w, LPARAM l, Event event) {
        if (!icon.hIcon || HIWORD(l) != icon.uID) return;
        switch (LOWORD(l)) {
        case NIN_SELECT:
        case WM_LBUTTONDBLCLK: {
            const auto now = GetTickCount64();
            if (!lastClick || now - lastClick > GetDoubleClickTime()) event(L"command", L"show");
            lastClick = now;
            return;
        }
        case NIN_KEYSELECT:
        case NIN_BALLOONUSERCLICK:
            event(L"command", L"show");
            return;
        case WM_CONTEXTMENU: break;
        default: return;
        }
        if (tracking) return;
        // Version 4 gives the shell's anchor for mouse and keyboard invocation.
        // Coordinates are signed on displays above or left of the primary one.
        POINT p{static_cast<SHORT>(LOWORD(w)), static_cast<SHORT>(HIWORD(w))};
        if (p.x == -1 && p.y == -1) {
            NOTIFYICONIDENTIFIER id{sizeof(id), icon.hWnd, icon.uID, {}};
            RECT r{};
            if (SUCCEEDED(Shell_NotifyIconGetRect(&id, &r))) p = {r.left, r.top};
            else GetCursorPos(&p);
        }

        static constexpr struct { LPCWSTR text, command; } entries[] = {
            {L"显示 Coda", L"show"}, {L"播放 / 暂停", L"toggle"}, {L"上一首", L"previous"},
            {L"下一首", L"next"}, {L"显示 / 隐藏桌面歌词", L"lyrics-toggle"},
            {L"解锁桌面歌词", L"lyrics-unlock"}, {L"退出", L"quit"}
        };
        HMENU menu = CreatePopupMenu();
        if (!menu) return;
        UINT count = 0;
        for (auto entry : entries) {
            if (!AppendMenuW(menu, MF_STRING, ++count, entry.text)) {
                DestroyMenu(menu);
                return;
            }
        }
        SetMenuDefaultItem(menu, 1, FALSE);
        InsertMenuW(menu, 6, MF_BYPOSITION | MF_SEPARATOR, 0, nullptr);
        InsertMenuW(menu, 1, MF_BYPOSITION | MF_SEPARATOR, 0, nullptr);
        tracking = true;
        SetForegroundWindow(icon.hWnd);
        auto selection = TrackPopupMenuEx(menu, TPM_RETURNCMD | TPM_NONOTIFY | TPM_RIGHTBUTTON,
                                         p.x, p.y, icon.hWnd, nullptr);
        PostMessageW(icon.hWnd, WM_NULL, 0, 0);
        DestroyMenu(menu);
        tracking = false;
        if (selection > 0 && UINT(selection) <= count) event(L"command", entries[selection-1].command);
        else Shell_NotifyIconW(NIM_SETFOCUS, &icon);
    }
};
