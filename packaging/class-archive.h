// SPDX-License-Identifier: AGPL-3.0-or-later
#pragma once
#include <windows.h>
#include <string>

// HotSpot archives are tied to the runtime and the exact application classpath.
// Train locally once. Use only relative ASCII arguments in the launcher's
// working directory, even when the installation path contains Unicode.
class ClassArchive {
    static constexpr auto image = L"runtime\\coda-desktop.jsa";
    static constexpr auto interrupt = L"Local\\FeoEarth.Coda.Archive";
    std::wstring home, folder, profile, output;

    static bool regular(const std::wstring& path, DWORD minimumBytes) {
        WIN32_FILE_ATTRIBUTE_DATA data{};
        return GetFileAttributesExW(path.c_str(), GetFileExInfoStandard, &data) &&
            !(data.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) &&
            data.nFileSizeHigh == 0 && data.nFileSizeLow >= minimumBytes;
    }

    bool spaceAvailable() const {
        ULARGE_INTEGER free{};
        return GetDiskFreeSpaceExW(home.c_str(), &free, nullptr, nullptr) &&
            free.QuadPart >= 256ull * 1024 * 1024;
    }

    static bool canBuild() {
        if (auto setup = OpenMutexW(SYNCHRONIZE, FALSE, L"Local\\FeoEarth.Coda.Setup")) {
            CloseHandle(setup);
            return false;
        }
        MEMORYSTATUSEX memory{};
        memory.dwLength = sizeof(memory);
        return GlobalMemoryStatusEx(&memory) && memory.ullAvailPhys >= 512ull * 1024 * 1024;
    }

    bool build(const std::wstring& java, const std::wstring& options) const {
        // Advertise cancellation before checking for a concurrent setup.
        auto cancel = CreateEventW(nullptr, TRUE, FALSE, interrupt);
        if (!cancel) return false;
        STARTUPINFOW si{};
        si.cb = sizeof(si);
        PROCESS_INFORMATION pi{};
        auto cmd = options + L"-Xshare:dump -XX:ActiveProcessorCount=2 -XX:ErrorFile=NUL "
            L"-XX:SharedClassListFile=" + profile + L" -XX:SharedArchiveFile=" + output + L" -cp app\\*";
        bool ready = false;
        if (canBuild() && WaitForSingleObject(cancel, 0) == WAIT_TIMEOUT &&
            CreateProcessW(java.c_str(), cmd.data(), nullptr, nullptr, FALSE,
                CREATE_NO_WINDOW | BELOW_NORMAL_PRIORITY_CLASS, nullptr, home.c_str(), &si, &pi)) {
            CloseHandle(pi.hThread);
            const HANDLE handles[]{pi.hProcess, cancel};
            DWORD code = 1;
            // Leave headroom within the 30 s shutdown budget. Fresh launches
            // and setup interrupt immediately, even during the final write.
            DWORD result = WAIT_TIMEOUT;
            for (int second = 0; second < 27; ++second) {
                result = WaitForMultipleObjects(2, handles, FALSE, 1000);
                if (result != WAIT_TIMEOUT || !canBuild()) break;
            }
            if (result == WAIT_OBJECT_0) {
                ready = GetExitCodeProcess(pi.hProcess, &code) && code == 0;
            } else {
                // Only this disposable dump process writes the unpublished file.
                TerminateProcess(pi.hProcess, ERROR_CANCELLED);
                WaitForSingleObject(pi.hProcess, 1000);
            }
            CloseHandle(pi.hProcess);
        }
        CloseHandle(cancel);
        return ready;
    }

public:
    explicit ClassArchive(const std::wstring& root) : home(root) {
        if (auto event = OpenEventW(EVENT_MODIFY_STATE, FALSE, interrupt)) {
            SetEvent(event);
            CloseHandle(event);
        }
    }

    std::wstring options(bool primary) {
        // Secondary launches just hand off a command. Avoid mapping the UI.
        if (!primary) return {};
        if (regular(home + image, 4096)) {
            // HotSpot verifies the archive and falls back if a jar changed.
            return std::wstring(L"-Xshare:auto -XX:+VerifySharedSpaces -XX:SharedArchiveFile=") + image + L" ";
        }
        if (!spaceAvailable()) return {};
        // Never use an existing staging directory or overwrite a user file.
        auto scratch = L"runtime\\cds-" + std::to_wstring(GetCurrentProcessId()) + L"-" + std::to_wstring(GetTickCount64());
        if (!CreateDirectoryW((home + scratch).c_str(), nullptr)) return {};
        folder = scratch;
        profile = folder + L"\\loaded.lst";
        output = folder + L"\\desktop.jsa";
        return L"-XX:DumpLoadedClassList=" + profile + L" ";
    }

    void finish(const std::wstring& java, const std::wstring& options) const {
        if (folder.empty() || !regular(home + profile, 128 * 1024) || !spaceAvailable()) return;
        SetEnvironmentVariableW(L"CODA_INVOKE", nullptr);
        SetEnvironmentVariableW(L"CODA_CWD", nullptr);
        if (!build(java, options) || !regular(home + output, 4096)) return;
        // Some JDKs mark the output read-only. Keep upgrades and removal simple.
        if (SetFileAttributesW((home + output).c_str(), FILE_ATTRIBUTE_NORMAL))
            MoveFileW((home + output).c_str(), (home + image).c_str());
    }

    ~ClassArchive() {
        if (folder.empty()) return;
        DeleteFileW((home + profile).c_str());
        if (regular(home + output, 0)) {
            SetFileAttributesW((home + output).c_str(), FILE_ATTRIBUTE_NORMAL);
            DeleteFileW((home + output).c_str());
        }
        RemoveDirectoryW((home + folder).c_str());
    }
};
