// SPDX-License-Identifier: AGPL-3.0-or-later
#include "bridge.h"
#include <shobjidl.h>

namespace {
constexpr HRESULT cancelled = HRESULT_FROM_WIN32(ERROR_CANCELLED);

// IFileDialog::Show runs a nested message loop. Poll the request from that
// apartment so a revoked plugin never calls into shell COM objects from Java.
struct Poll {
    IFileDialog* dialog;
    Event event;
    HWND owner;
    UINT_PTR timer;
    bool closing = false;
    static inline thread_local Poll* current = nullptr;

    static void CALLBACK tick(HWND, UINT, UINT_PTR timer, DWORD) {
        auto* self = current;
        if (!self || timer != self->timer || self->closing) return;
        if ((!self->owner || IsWindow(self->owner)) && !self->event(L"cancel", L"")) return;
        // Closing synchronously inside a timer can re-enter the shell's modal loop.
        // Queue the same Cancel command as the dialog button, on this STA only.
        self->closing = true;
        ComPtr<IOleWindow> window;
        HWND handle = nullptr;
        if (SUCCEEDED(self->dialog->QueryInterface(IID_PPV_ARGS(&window))) &&
            SUCCEEDED(window->GetWindow(&handle)) && handle &&
            GetWindowThreadProcessId(handle, nullptr) == GetCurrentThreadId() &&
            PostMessageW(handle, WM_COMMAND, MAKEWPARAM(IDCANCEL, BN_CLICKED), 0)) return;
        if (FAILED(self->dialog->Close(cancelled))) self->closing = false;
    }
    HRESULT show() {
        if (event(L"cancel",L"") || (owner && !IsWindow(owner))) return cancelled;
        timer = SetTimer(nullptr, 0, 100, tick);
        if (!timer) return E_FAIL;
        current = this;
        HRESULT hr = dialog->Show(owner);
        current = nullptr;
        KillTimer(nullptr,timer);
        return hr;
    }
};

HRESULT emit(IShellItem* item, Event event) {
    PWSTR path = nullptr;
    HRESULT hr = item->GetDisplayName(SIGDN_FILESYSPATH, &path);
    if (FAILED(hr)) return hr;
    const auto stop = event(L"file", path);
    CoTaskMemFree(path);
    return stop ? cancelled : S_OK;
}

HRESULT pick(HWND owner, Event event, LPCWSTR title, bool folder, bool multi,
             LPCWSTR save, LPCWSTR pattern, LPCWSTR extension) {
    ComPtr<IFileDialog> dialog;
    HRESULT hr = CoCreateInstance(save ? CLSID_FileSaveDialog : CLSID_FileOpenDialog,
                                   nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&dialog));
    if (FAILED(hr)) return hr;
    FILEOPENDIALOGOPTIONS flags;
    if (FAILED(hr = dialog->GetOptions(&flags))) return hr;
    flags |= FOS_FORCEFILESYSTEM | FOS_NOCHANGEDIR | FOS_PATHMUSTEXIST | FOS_DONTADDTORECENT;
    if (folder) flags |= FOS_PICKFOLDERS;
    if (multi) flags |= FOS_ALLOWMULTISELECT;
    if (save) {
        // Session checks the final path *after* its extension normalization.
        flags &= ~FOS_OVERWRITEPROMPT;
        flags |= FOS_NOTESTFILECREATE;
    } else flags |= FOS_FILEMUSTEXIST;
    if (FAILED(hr = dialog->SetOptions(flags))) return hr;
    if (FAILED(hr = dialog->SetTitle(title))) return hr;
    if (!folder && *pattern) {
        const auto label = wcsstr(pattern, L"*.mp3") ? L"音频文件" :
            wcsstr(pattern, L"*.codaplug") ? L"插件与音源" :
            !wcscmp(pattern, L"*.json") ? L"JSON 文件" : pattern;
        COMDLG_FILTERSPEC filters[] = {{label, pattern}, {L"所有文件", L"*.*"}};
        if (FAILED(hr = dialog->SetFileTypes(save ? 1 : 2, filters))) return hr;
    }
    if (save) {
        if (FAILED(hr = dialog->SetFileName(save))) return hr;
        if (*extension && FAILED(hr = dialog->SetDefaultExtension(extension))) return hr;
    }
    Poll poll{dialog.Get(),event,owner,0};
    if (FAILED(hr = poll.show())) return hr;
    if (!multi) {
        ComPtr<IShellItem> item;
        if (FAILED(hr = dialog->GetResult(&item))) return hr;
        return emit(item.Get(),event);
    }
    ComPtr<IFileOpenDialog> open;
    ComPtr<IShellItemArray> items;
    if (FAILED(hr = dialog.As(&open))) return hr;
    if (FAILED(hr = open->GetResults(&items))) return hr;
    DWORD count = 0;
    if (FAILED(hr = items->GetCount(&count))) return hr;
    for (DWORD i = 0; i < count; ++i) {
        ComPtr<IShellItem> item;
        if (FAILED(hr = items->GetItemAt(i,&item))) return hr;
        if (FAILED(hr = emit(item.Get(),event))) return hr;
    }
    return S_OK;
}
}

EXPORT HRESULT codaPick(HWND owner, Event event, LPCWSTR title, int folder, int multi,
                        LPCWSTR save, LPCWSTR pattern, LPCWSTR extension) {
    if (!event || !title || !pattern || !extension || (save && (folder || multi))) return E_INVALIDARG;
    HRESULT hr = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED | COINIT_DISABLE_OLE1DDE);
    if (FAILED(hr)) return hr;
    try { hr = pick(owner,event,title,folder,multi,save,pattern,extension); }
    catch (...) { hr = E_FAIL; }
    CoUninitialize();
    return hr;
}
