/* The stand-in's own d3d9.dll, as servers' patches bring one: it passes everything on to the system's. */
#include <windows.h>
typedef void*(WINAPI* create)(UINT);
__declspec(dllexport) void* WINAPI Direct3DCreate9(UINT version) {
    char path[MAX_PATH]; HMODULE real; create make;
    GetSystemDirectoryA(path, MAX_PATH - 10); lstrcatA(path, "\\d3d9.dll");
    real = LoadLibraryA(path); make = real ? (create)(void*)GetProcAddress(real, "Direct3DCreate9") : NULL;
    return make ? make(version) : NULL;
}
