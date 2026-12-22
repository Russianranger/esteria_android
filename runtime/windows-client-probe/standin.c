/*
 * A stand-in for a server's own 32-bit client, for testing the app's runner (runtime/windows_client.py)
 * without any game file. It does what such a client does around itself: starts in the client's folder, loads
 * a library beside it and Direct3D through the folder's own d3d9.dll, reads its archives, realm list and
 * settings, draws all the time, takes typed text, connects to the realm, moves on a key, writes its settings,
 * logs and stray files, and leaves on Alt+F4. What it saw goes to Logs\standin.json; it prints nothing.
 * The password "crash", or Esc three times, makes it die the way such a client does: a report in Errors, then a
 * window that waits.
 */
#define COBJMACROS
#include <winsock2.h>
#include <windows.h>
#include <d3d9.h>
#include <math.h>
#include <stdio.h>
#include <string.h>

typedef struct { float x, y, z, rhw; D3DCOLOR color; } vertex;
typedef IDirect3D9*(WINAPI* create_d3d9)(UINT);
typedef int (*library_answer)(void);

static char typed[64], realm[64], account[64], realm_answer[32];
static int typed_count, width = 640, height = 480, steps, entered, closed, crash, escapes, archive_ok, locale_ok, library_ok, frames;

static void read_file(const char* name, char* text, int size) {
    DWORD count = 0;
    HANDLE file = CreateFileA(name, GENERIC_READ, FILE_SHARE_READ, NULL, OPEN_EXISTING, 0, NULL);
    text[0] = 0;
    if (file == INVALID_HANDLE_VALUE) return;
    ReadFile(file, text, (DWORD)size - 1, &count, NULL); text[count] = 0; CloseHandle(file);
}
static int write_file(const char* name, const char* text) {
    DWORD count = 0;
    HANDLE file = CreateFileA(name, GENERIC_WRITE, 0, NULL, CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, NULL);
    if (file == INVALID_HANDLE_VALUE) return 0;
    WriteFile(file, text, (DWORD)strlen(text), &count, NULL); CloseHandle(file);
    return count == strlen(text);
}
/* SET name "value" */
static void setting(const char* settings, const char* name, char* value, int size) {
    char key[64];
    const char* found; int i = 0;
    snprintf(key, sizeof key, "SET %s \"", name); value[0] = 0;
    if (!(found = strstr(settings, key))) return;
    for (found += strlen(key); found[i] && found[i] != '"' && i < size - 1; i++) value[i] = found[i];
    value[i] = 0;
}
static void login(void) {
    WSADATA data; struct sockaddr_in address; SOCKET link; char line[96]; int count; DWORD patience = 3000; /* a real realm never answers this */
    if (WSAStartup(MAKEWORD(2, 2), &data)) return;
    link = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    setsockopt(link, SOL_SOCKET, SO_RCVTIMEO, (const char*)&patience, sizeof patience);
    memset(&address, 0, sizeof address); address.sin_family = AF_INET; address.sin_port = htons(3724); address.sin_addr.s_addr = inet_addr(realm);
    if (connect(link, (struct sockaddr*)&address, sizeof address) == 0) {
        snprintf(line, sizeof line, "LOGIN %s\n", account); send(link, line, (int)strlen(line), 0);
        count = recv(link, realm_answer, sizeof realm_answer - 1, 0);
        realm_answer[count > 0 ? count : 0] = 0;
        if (strncmp(realm_answer, "WELCOME", 7) == 0) entered = 1;
    }
    closesocket(link);
}
static LRESULT CALLBACK events(HWND window, UINT message, WPARAM key, LPARAM extra) {
    switch (message) {
    case WM_CHAR:
        if (key == 27) { if (++escapes == 3) crash = 1; }
        else if (entered) { if (key == 'w' || key == 'W') steps++; }
        else if (key == 8) { if (typed_count) typed[--typed_count] = 0; }
        else if (key == 13) { if (strcmp(typed, "crash") == 0) crash = 1; else login(); }
        else if (key >= 32 && typed_count < (int)sizeof typed - 1) { typed[typed_count++] = (char)key; typed[typed_count] = 0; }
        return 0;
    case WM_CLOSE: closed = 1; return 0;
    }
    return DefWindowProcA(window, message, key, extra);
}
static void quad(IDirect3DDevice9* device, float x, float y, float w, float h, D3DCOLOR top, D3DCOLOR bottom) {
    const vertex corner[4] = { { x, y, 0, 1, top }, { x + w, y, 0, 1, top }, { x, y + h, 0, 1, bottom }, { x + w, y + h, 0, 1, bottom } };
    IDirect3DDevice9_DrawPrimitiveUP(device, D3DPT_TRIANGLESTRIP, 2, corner, sizeof(vertex));
}

int WINAPI WinMain(HINSTANCE self, HINSTANCE previous, LPSTR line, int show) {
    static char settings[65536], text[4096]; char resolution[32], frame_cap[16]; int i, stray;
    HMODULE library, direct3d; create_d3d9 make; IDirect3D9* d3d; IDirect3DDevice9* device = NULL; HRESULT made;
    WNDCLASSA kind; HWND window; D3DPRESENT_PARAMETERS mode; D3DADAPTER_IDENTIFIER9 adapter; MSG message;
    (void)previous; (void)line; (void)show;
    library = LoadLibraryA("StandinExtras.dll");
    library_ok = library && GetProcAddress(library, "standin_extras") && ((library_answer)(void*)GetProcAddress(library, "standin_extras"))() == 335;
    read_file("Data\\common.MPQ", text, sizeof text); archive_ok = memcmp(text, "MPQ\x1a", 4) == 0;
    read_file("Data\\enUS\\realmlist.wtf", text, sizeof text);
    if (sscanf(text, "set realmlist %63s", realm) != 1) realm[0] = 0;
    read_file("Data\\enUS\\locale-enUS.MPQ", text, sizeof text); locale_ok = memcmp(text, "MPQ\x1a", 4) == 0;
    read_file("WTF\\Config.wtf", settings, sizeof settings);
    setting(settings, "accountName", account, sizeof account); setting(settings, "gxResolution", resolution, sizeof resolution); setting(settings, "maxFPS", frame_cap, sizeof frame_cap);
    sscanf(resolution, "%dx%d", &width, &height);

    memset(&kind, 0, sizeof kind); kind.lpfnWndProc = events; kind.hInstance = self; kind.lpszClassName = "standin"; RegisterClassA(&kind);
    window = CreateWindowA("standin", "World of Warcraft", WS_POPUP | WS_VISIBLE, 0, 0, width, height, NULL, NULL, self, NULL);
    SetForegroundWindow(window); SetFocus(window);
    direct3d = LoadLibraryA("d3d9.dll"); make = direct3d ? (create_d3d9)(void*)GetProcAddress(direct3d, "Direct3DCreate9") : NULL;
    if (!make || !(d3d = make(D3D_SDK_VERSION))) return 3;
    memset(&adapter, 0, sizeof adapter); IDirect3D9_GetAdapterIdentifier(d3d, 0, 0, &adapter);
    memset(&mode, 0, sizeof mode); mode.Windowed = TRUE; mode.SwapEffect = D3DSWAPEFFECT_DISCARD; mode.BackBufferFormat = D3DFMT_X8R8G8B8;
    mode.BackBufferWidth = (UINT)width; mode.BackBufferHeight = (UINT)height; mode.hDeviceWindow = window; mode.PresentationInterval = D3DPRESENT_INTERVAL_IMMEDIATE;
    made = IDirect3D9_CreateDevice(d3d, 0, D3DDEVTYPE_HAL, window, D3DCREATE_HARDWARE_VERTEXPROCESSING, &mode, &device);
    if (FAILED(made)) return 4;
    IDirect3DDevice9_SetRenderState(device, D3DRS_LIGHTING, FALSE); IDirect3DDevice9_SetRenderState(device, D3DRS_CULLMODE, D3DCULL_NONE);

    while (!closed) {
        while (PeekMessageA(&message, NULL, 0, 0, PM_REMOVE)) { TranslateMessage(&message); DispatchMessageA(&message); }
        IDirect3DDevice9_Clear(device, 0, NULL, D3DCLEAR_TARGET, entered ? 0xff204a20u : 0xff101828u, 1, 0);
        IDirect3DDevice9_BeginScene(device); IDirect3DDevice9_SetFVF(device, D3DFVF_XYZRHW | D3DFVF_DIFFUSE);
        for (i = 0; i < 48; i++) /* a moving, many-coloured picture, as a login screen is */
            quad(device, (float)(i * width / 48), (float)(height * (0.62 + 0.1 * sin(i * 0.4 + frames * 0.05))), (float)width / 48 + 1, height * 0.4f,
                 D3DCOLOR_XRGB(40 + i * 4, entered ? 160 : 60, 200 - i * 3), D3DCOLOR_XRGB(10, 10 + i * 4, 30));
        quad(device, width * 0.35f, height * 0.4f, width * 0.3f, height * 0.05f, 0xff303848u, 0xff202838u);
        for (i = 0; i < typed_count && !entered; i++) quad(device, width * 0.36f + i * width * 0.012f, height * 0.415f, width * 0.008f, height * 0.02f, 0xffffe080u, 0xffffe080u);
        if (entered) quad(device, width * 0.1f + (steps % 60) * width * 0.013f, height * 0.5f, width * 0.03f, height * 0.08f, 0xffe04040u, 0xff802020u);
        IDirect3DDevice9_EndScene(device); IDirect3DDevice9_Present(device, NULL, NULL, NULL, NULL);
        frames++; Sleep(15);
        if (crash) {
            write_file("Errors\\2026-01-02 03.04.05 Crash.txt", "World of WarCraft (build 12340)\r\n\r\nExe:      Z:\\view\\Wow.exe\r\nUser:     Somebody\r\nComputer: SOMEWHERE\r\n\r\n"
                "This application has encountered a critical error:\r\n\r\nERROR #132 (0x85100084) Fatal Exception\r\nProgram:\tZ:\\view\\Wow.exe\r\n"
                "Exception:\t0xC000001D (ILLEGAL_INSTRUCTION) at 0023:02EE4360\r\n\r\nLocal Player: Hiddenname, 0000000000000001, (1,2,3)\r\nEAX=00000001 hiddenname\r\n");
            MessageBoxA(window, "Press OK to terminate the application.", "World of Warcraft", MB_OK);
            return 1;
        }
    }
    /* What a client leaves behind: settings, a cache, a screenshot, an error text, and a stray file beside itself. */
    CreateDirectoryA("Cache\\WDB", NULL);
    stray = write_file("Cache\\WDB\\creaturecache.wdb", "c") + write_file("Screenshots\\shot.jpg", "s") + write_file("Errors\\none.txt", "e") + write_file("StandinExtras.log", "l") +
        write_file("StandinExtras.ini", "[window]\r\nx=5\r\n");
    strcat(settings, "SET Sound_MasterVolume \"0.4\"\r\n");
    stray += write_file("WTF\\Config.wtf", settings);
    snprintf(text, sizeof text, "{\"pointerBits\": %d, \"archive\": %s, \"language\": %s, \"library\": %s, \"realm\": \"%s\", \"account\": \"%s\", \"typed\": \"%s\", "
             "\"entered\": %s, \"steps\": %d, \"frames\": %d, \"written\": %d, \"adapter\": \"%s\", \"resolution\": \"%s\", \"frameCap\": \"%s\"}\n",
             (int)sizeof(void*) * 8, archive_ok ? "true" : "false", locale_ok ? "true" : "false", library_ok ? "true" : "false", realm, account, typed, entered ? "true" : "false",
             steps, frames, stray, adapter.Description, resolution, frame_cap);
    write_file("Logs\\standin.json", text);
    IDirect3DDevice9_Release(device); IDirect3D9_Release(d3d);
    return 0;
}
