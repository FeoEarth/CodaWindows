// Unicode Windows front end for the bundled OpenJDK launcher library.
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <shellapi.h>
#include <string>
#include "class-archive.h"

static int fail(const wchar_t* message, DWORD code = GetLastError()) {
    auto text = std::wstring(message) + L" (" + std::to_wstring(code) + L")";
    MessageBoxW(nullptr, text.c_str(), L"Coda", MB_ICONERROR);
    return 1;
}

int WINAPI wWinMain(HINSTANCE, HINSTANCE, PWSTR, int) {
    // Both gates last to process exit. Multiple launchers are allowed (IPC).
    SetLastError(ERROR_SUCCESS);
    if (!CreateMutexW(nullptr, FALSE, L"Local\\FeoEarth.Coda.Running"))
        return fail(L"无法创建运行标记");
    const bool firstLauncher = GetLastError() != ERROR_ALREADY_EXISTS;
    if (OpenMutexW(SYNCHRONIZE, FALSE, L"Local\\FeoEarth.Coda.Setup"))
        return fail(L"安装程序正在运行，请稍后重试", ERROR_BUSY);

    wchar_t path[32768];
    DWORD size = GetModuleFileNameW(nullptr, path, ARRAYSIZE(path));
    if (!size || size >= ARRAYSIZE(path)) return fail(L"无法定位 Coda.exe");
    std::wstring home(path, size);
    const auto separator = home.find_last_of(L'\\');
    if (separator == std::wstring::npos) return fail(L"无法定位 Coda.exe 所在目录", ERROR_BAD_PATHNAME);
    home.resize(separator + 1);
    size = GetCurrentDirectoryW(ARRAYSIZE(path), path);
    if (!size || size >= ARRAYSIZE(path) || !SetEnvironmentVariableW(L"CODA_CWD", path))
        return fail(L"无法获取工作目录");

    // Never put file associations, URLs or paths through a shell or the
    // launcher's ANSI argv / @file / wildcard processing.
    int argc = 0;
    auto argv = CommandLineToArgvW(GetCommandLineW(), &argc);
    if (!argv) return fail(L"无法读取参数");
    std::wstring args = L"1";
    for (int i = 1; i < argc; ++i) {
        args += std::to_wstring(wcslen(argv[i])) + L":" + argv[i];
    }
    LocalFree(argv);
    if (args.size() >= 32767) return fail(L"参数过长", ERROR_BAD_LENGTH);
    if (!SetEnvironmentVariableW(L"CODA_INVOKE", args.c_str())) return fail(L"无法传递参数");
    for (auto key : {L"JAVA_TOOL_OPTIONS", L"_JAVA_OPTIONS", L"JDK_JAVA_OPTIONS", L"CLASSPATH"})
        SetEnvironmentVariableW(key, nullptr);

    auto java = home + L"runtime\\bin\\CodaVM.exe";
    // Allow G1 to return startup headroom. A single C1 compiler limits
    // background work and code cache growth while browsing large playlists.
    const std::wstring options = L"CodaVM.exe -Dfile.encoding=UTF-8 -Djava.library.path=bin "
                    L"-Xms16m -XX:InitialHeapSize=24m -XX:+UseG1GC -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=22 "
                    L"-XX:G1HeapRegionSize=1m -XX:ParallelGCThreads=2 -XX:TieredStopAtLevel=1 "
                    L"-XX:+ExplicitGCInvokesConcurrent -XX:CICompilerCount=1 ";
    ClassArchive archive(home);
    auto cmd = options + archive.options(firstLauncher) + L"-cp app\\* coda.launcher.Bootstrap";
    STARTUPINFOW si{};
    si.cb = sizeof(si);
    PROCESS_INFORMATION pi{};
    // The desktop VM never uses a console. A hidden console would still keep
    // a separate conhost resident for the entire listening session.
    if (!CreateProcessW(java.c_str(), cmd.data(), nullptr, nullptr, FALSE,
                        CREATE_UNICODE_ENVIRONMENT | DETACHED_PROCESS, nullptr, home.c_str(), &si, &pi))
        return fail(L"无法启动 runtime\\bin\\CodaVM.exe，请完整解压或重新安装 Coda");
    CloseHandle(pi.hThread);
    DWORD code = 1;
    WaitForSingleObject(pi.hProcess, INFINITE);
    GetExitCodeProcess(pi.hProcess, &code);
    CloseHandle(pi.hProcess);
    if (code) return fail(L"Coda 异常退出，请检查应用日志和运行时文件", code);
    archive.finish(java, options);
    return 0;
}
