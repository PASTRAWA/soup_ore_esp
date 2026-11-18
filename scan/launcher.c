/* #ACTIVETURKS launcher: starts the scanner server + Java overlay windowlessly and cleans up on exit. */
#include <windows.h>
#include <stdio.h>
#include <string.h>

static void dir_of_exe(char *out, size_t n) {
    GetModuleFileNameA(NULL, out, (DWORD)n);
    char *s = strrchr(out, '\\');
    if (s) *s = 0;
}

int WINAPI WinMain(HINSTANCE h, HINSTANCE p, LPSTR cmd, int show) {
    (void)h; (void)p; (void)cmd; (void)show;
    HANDLE mtx = CreateMutexA(NULL, TRUE, "Local\\ACTIVETURKS_single");
    if (GetLastError() == ERROR_ALREADY_EXISTS) {
        MessageBoxA(NULL, "#ACTIVETURKS is already running.", "#ACTIVETURKS", MB_OK | MB_ICONINFORMATION);
        return 0;
    }

    char dir[MAX_PATH]; dir_of_exe(dir, sizeof(dir));
    char srv[MAX_PATH * 2], java[MAX_PATH * 2], line[MAX_PATH * 4];
    snprintf(srv, sizeof(srv), "%s\\app\\mcoscan-server.exe", dir);
    snprintf(java, sizeof(java), "%s\\jre\\bin\\javaw.exe", dir);
    if (GetFileAttributesA(java) == INVALID_FILE_ATTRIBUTES) strcpy(java, "javaw.exe");

    /* Clear JAVA_TOOL_OPTIONS so external JVM flags do not conflict */
    SetEnvironmentVariableA("JAVA_TOOL_OPTIONS", NULL);
    SetEnvironmentVariableA("_JAVA_OPTIONS", NULL);

    char appDir[MAX_PATH * 2]; snprintf(appDir, sizeof(appDir), "%s\\app", dir);

    STARTUPINFOA si; PROCESS_INFORMATION psrv, pcli;
    memset(&si, 0, sizeof(si)); si.cb = sizeof(si);
    memset(&psrv, 0, sizeof(psrv)); memset(&pcli, 0, sizeof(pcli));

    /* Job object: ensure child processes terminate if the launcher is killed */
    HANDLE job = CreateJobObjectA(NULL, NULL);
    JOBOBJECT_EXTENDED_LIMIT_INFORMATION jl; memset(&jl, 0, sizeof(jl));
    jl.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
    SetInformationJobObject(job, JobObjectExtendedLimitInformation, &jl, sizeof(jl));

    snprintf(line, sizeof(line), "\"%s\"", srv);
    if (!CreateProcessA(NULL, line, NULL, NULL, FALSE, CREATE_NO_WINDOW | CREATE_SUSPENDED, NULL, appDir, &si, &psrv)) {
        MessageBoxA(NULL, "Failed to start app\\mcoscan-server.exe.", "#ACTIVETURKS", MB_OK | MB_ICONERROR);
        return 1;
    }
    AssignProcessToJobObject(job, psrv.hProcess);
    ResumeThread(psrv.hThread);

    snprintf(line, sizeof(line), "\"%s\" -jar \"%s\\client.jar\"", java, appDir);
    if (!CreateProcessA(NULL, line, NULL, NULL, FALSE, CREATE_NO_WINDOW | CREATE_SUSPENDED, NULL, appDir, &si, &pcli)) {
        MessageBoxA(NULL, "Java (jre\\bin\\javaw.exe) not found.", "#ACTIVETURKS", MB_OK | MB_ICONERROR);
        TerminateProcess(psrv.hProcess, 0);
        return 1;
    }
    AssignProcessToJobObject(job, pcli.hProcess);
    ResumeThread(pcli.hThread);

    WaitForSingleObject(pcli.hProcess, INFINITE);
    TerminateProcess(psrv.hProcess, 0);
    CloseHandle(job);
    CloseHandle(mtx);
    return 0;
}
