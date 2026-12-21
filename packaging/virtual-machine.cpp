// SPDX-License-Identifier: AGPL-3.0-or-later
// Thin UTF-8 entry point for the pinned Temurin 21 Windows x64 launcher library.
// ABI from OpenJDK 21 src/java.base/share/native/libjli/{java,jli_util}.h.
// The unmodified jli.dll still discovers and initializes the VM and runs
// main. The standard exe uses the system ANSI code page,
// which cannot represent e.g. a Chinese installation path on an English PC.
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <jni.h>
#include <cstring>
#include <vector>
#include "desktop-classpath.h"

struct Argument { char *value; jboolean wildcard; };
extern "C" {
__declspec(dllimport) void JNICALL JLI_InitArgProcessing(jboolean, jboolean);
__declspec(dllimport) void JNICALL JLI_CmdToArgs(char *);
__declspec(dllimport) int JNICALL JLI_GetStdArgc();
__declspec(dllimport) Argument *JNICALL JLI_GetStdArgs();
__declspec(dllimport) int JNICALL JLI_Launch(
    int, char **, int, const char **, int, const char **,
    const char *, const char *, const char *, const char *,
    jboolean, jboolean, jboolean, jint);
}

int main() {
    // Only JVM options and class names use this channel. Document names and
    // the caller's working directory stay in the UTF-16 environment block.
    JLI_InitArgProcessing(JNI_FALSE, JNI_TRUE);
    auto wide = GetCommandLineW();
    int n = WideCharToMultiByte(CP_ACP, 0, wide, -1, nullptr, 0, nullptr, nullptr);
    if (!n) return ERROR_NO_UNICODE_TRANSLATION;
    std::vector<char> cmd(n);
    if (!WideCharToMultiByte(CP_ACP, 0, wide, -1, cmd.data(), n, nullptr, nullptr))
        return ERROR_NO_UNICODE_TRANSLATION;
    JLI_CmdToArgs(cmd.data());
    int count = JLI_GetStdArgc();
    auto parsed = JLI_GetStdArgs();
    if (!parsed || count < 1) return ERROR_INVALID_PARAMETER;
    std::vector<char *> args(count + 1);
    for (int i = 0; i < count; ++i) args[i] = parsed[i].value;
    // Match just the desktop wildcard, including the separate dump and
    // verification commands. Leave the worker's filtered classpath intact.
    for (int i = 2; i < count; ++i) {
        if (std::strcmp(args[i - 1], "-cp") == 0 && std::strcmp(args[i], "app\\*") == 0) {
            args[i] = desktopClasspath;
            break;
        }
    }
    // ProcessBuilder gives our worker dedicated IPC pipes. It never reads
    // a console. Detach the implicit, otherwise idle console host on Windows.
    if (std::strcmp(args[count - 1], "coda.plugins.WorkerMain") == 0 &&
        GetFileType(GetStdHandle(STD_INPUT_HANDLE)) == FILE_TYPE_PIPE &&
        GetFileType(GetStdHandle(STD_OUTPUT_HANDLE)) == FILE_TYPE_PIPE) {
        FreeConsole();
    }
    return JLI_Launch(count, args.data(), 0, nullptr, 0, nullptr, "21.0.13.1+2", "21",
                      "java", "openjdk", JNI_FALSE, JNI_TRUE, JNI_FALSE, 0);
}
