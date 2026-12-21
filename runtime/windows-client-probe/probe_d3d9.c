/*
 * Direct3D 9 probe for the Windows-client runner: creates a real window and device through the
 * d3d9.dll beside it, clears, draws one triangle, reads the picture back and checks it, then times
 * many small draws. Prints one JSON object; exit code 0 only when the picture is right.
 */
#define COBJMACROS
#include <windows.h>
#include <d3d9.h>
#include <stdio.h>

typedef struct { float x, y, z, rhw; D3DCOLOR color; } vertex;
#define FORMAT (D3DFVF_XYZRHW | D3DFVF_DIFFUSE)
#define WIDTH 640
#define HEIGHT 360

static double now(void) {
    LARGE_INTEGER f, c;
    QueryPerformanceFrequency(&f);
    QueryPerformanceCounter(&c);
    return (double)c.QuadPart / (double)f.QuadPart;
}

static int fail(const char* label, const char* step, HRESULT code) {
    printf("{\"probe\":\"d3d9\",\"build\":\"%s\",\"passed\":false,\"step\":\"%s\",\"code\":\"0x%08lx\"}\n", label, step, (unsigned long)code);
    fflush(stdout);
    return 1;
}

int main(int argc, char** argv) {
    const char* label = argc > 1 ? argv[1] : "unnamed";
    HMODULE library = LoadLibraryA("d3d9.dll");
    if (!library) return fail(label, "load-d3d9", (HRESULT)GetLastError());
    typedef IDirect3D9*(WINAPI * create)(UINT);
    create make = (create)(void*)GetProcAddress(library, "Direct3DCreate9");
    if (!make) return fail(label, "entry-point", (HRESULT)GetLastError());
    IDirect3D9* d3d = make(D3D_SDK_VERSION);
    if (!d3d) return fail(label, "create-d3d9", 0);
    D3DADAPTER_IDENTIFIER9 adapter;
    ZeroMemory(&adapter, sizeof(adapter));
    HRESULT hr = IDirect3D9_GetAdapterIdentifier(d3d, D3DADAPTER_DEFAULT, 0, &adapter);
    if (FAILED(hr)) return fail(label, "adapter", hr);
    D3DCAPS9 caps;
    hr = IDirect3D9_GetDeviceCaps(d3d, D3DADAPTER_DEFAULT, D3DDEVTYPE_HAL, &caps);
    if (FAILED(hr)) return fail(label, "caps", hr);

    WNDCLASSA wc;
    ZeroMemory(&wc, sizeof(wc));
    wc.lpfnWndProc = DefWindowProcA; wc.hInstance = GetModuleHandleA(NULL); wc.lpszClassName = "azmprobe";
    RegisterClassA(&wc);
    HWND window = CreateWindowA("azmprobe", "probe", WS_POPUP | WS_VISIBLE, 0, 0, WIDTH, HEIGHT, NULL, NULL, wc.hInstance, NULL);
    if (!window) return fail(label, "window", (HRESULT)GetLastError());

    D3DPRESENT_PARAMETERS pp;
    ZeroMemory(&pp, sizeof(pp));
    pp.Windowed = TRUE; pp.SwapEffect = D3DSWAPEFFECT_DISCARD; pp.BackBufferFormat = D3DFMT_X8R8G8B8;
    pp.BackBufferWidth = WIDTH; pp.BackBufferHeight = HEIGHT; pp.hDeviceWindow = window;
    pp.EnableAutoDepthStencil = TRUE; pp.AutoDepthStencilFormat = D3DFMT_D24S8;
    pp.PresentationInterval = D3DPRESENT_INTERVAL_IMMEDIATE;
    IDirect3DDevice9* device = NULL;
    hr = IDirect3D9_CreateDevice(d3d, D3DADAPTER_DEFAULT, D3DDEVTYPE_HAL, window, D3DCREATE_HARDWARE_VERTEXPROCESSING, &pp, &device);
    if (FAILED(hr)) return fail(label, "device", hr);

    IDirect3DSurface9 *back = NULL, *copy = NULL;
    hr = IDirect3DDevice9_GetBackBuffer(device, 0, 0, D3DBACKBUFFER_TYPE_MONO, &back);
    if (FAILED(hr)) return fail(label, "back-buffer", hr);
    hr = IDirect3DDevice9_CreateOffscreenPlainSurface(device, WIDTH, HEIGHT, D3DFMT_X8R8G8B8, D3DPOOL_SYSTEMMEM, &copy, NULL);
    if (FAILED(hr)) return fail(label, "system-surface", hr);

    const vertex triangle[3] = {
        { WIDTH * 0.5f, HEIGHT * 0.1f, 0.5f, 1.0f, D3DCOLOR_XRGB(200, 40, 30) },
        { WIDTH * 0.9f, HEIGHT * 0.9f, 0.5f, 1.0f, D3DCOLOR_XRGB(200, 40, 30) },
        { WIDTH * 0.1f, HEIGHT * 0.9f, 0.5f, 1.0f, D3DCOLOR_XRGB(200, 40, 30) },
    };
    IDirect3DDevice9_SetRenderState(device, D3DRS_LIGHTING, FALSE);
    IDirect3DDevice9_SetRenderState(device, D3DRS_CULLMODE, D3DCULL_NONE);
    IDirect3DDevice9_Clear(device, 0, NULL, D3DCLEAR_TARGET | D3DCLEAR_ZBUFFER, D3DCOLOR_XRGB(10, 60, 120), 1.0f, 0);
    hr = IDirect3DDevice9_BeginScene(device);
    if (FAILED(hr)) return fail(label, "begin-scene", hr);
    IDirect3DDevice9_SetFVF(device, FORMAT);
    hr = IDirect3DDevice9_DrawPrimitiveUP(device, D3DPT_TRIANGLELIST, 1, triangle, sizeof(vertex));
    IDirect3DDevice9_EndScene(device);
    if (FAILED(hr)) return fail(label, "draw", hr);
    hr = IDirect3DDevice9_GetRenderTargetData(device, back, copy);
    if (FAILED(hr)) return fail(label, "read-back", hr);
    D3DLOCKED_RECT lock;
    hr = IDirect3DSurface9_LockRect(copy, &lock, NULL, D3DLOCK_READONLY);
    if (FAILED(hr)) return fail(label, "lock", hr);
    const unsigned corner = *(unsigned*)((char*)lock.pBits + 5 * lock.Pitch + 5 * 4) & 0xffffffu;
    const unsigned centre = *(unsigned*)((char*)lock.pBits + (HEIGHT / 2) * lock.Pitch + (WIDTH / 2) * 4) & 0xffffffu;
    IDirect3DSurface9_UnlockRect(copy);
    hr = IDirect3DDevice9_Present(device, NULL, NULL, NULL, NULL);
    if (FAILED(hr)) return fail(label, "present", hr);

    /* Many tiny draws with a state change each: processor cost of the translation layer, little filling. */
    const int frames = 60, draws = 1000;
    double start = now();
    for (int f = 0; f < frames; f++) {
        IDirect3DDevice9_Clear(device, 0, NULL, D3DCLEAR_TARGET | D3DCLEAR_ZBUFFER, 0, 1.0f, 0);
        IDirect3DDevice9_BeginScene(device);
        for (int i = 0; i < draws; i++) {
            const float x = (float)((i * 7) % (WIDTH - 4)), y = (float)((i * 3) % (HEIGHT - 4));
            const vertex tiny[3] = { { x, y, 0.5f, 1.0f, 0xff00ff00u }, { x + 2, y, 0.5f, 1.0f, 0xff00ff00u }, { x, y + 2, 0.5f, 1.0f, 0xff00ff00u } };
            IDirect3DDevice9_SetRenderState(device, D3DRS_ALPHABLENDENABLE, (i & 1) ? TRUE : FALSE);
            IDirect3DDevice9_DrawPrimitiveUP(device, D3DPT_TRIANGLELIST, 1, tiny, sizeof(vertex));
        }
        IDirect3DDevice9_EndScene(device);
        IDirect3DDevice9_Present(device, NULL, NULL, NULL, NULL);
    }
    const double seconds = now() - start;
    const int passed = corner == 0x0a3c78u && centre == 0xc8281eu;
    printf("{\"probe\":\"d3d9\",\"build\":\"%s\",\"pointerBits\":%d,\"passed\":%s,\"adapter\":\"%s\",\"vertexShader\":\"%lu.%lu\","
           "\"pixelShader\":\"%lu.%lu\",\"corner\":\"%06x\",\"centre\":\"%06x\",\"drawsPerSecond\":%.0f}\n",
           label, (int)(sizeof(void*) * 8), passed ? "true" : "false", adapter.Description,
           (unsigned long)D3DSHADER_VERSION_MAJOR(caps.VertexShaderVersion), (unsigned long)D3DSHADER_VERSION_MINOR(caps.VertexShaderVersion),
           (unsigned long)D3DSHADER_VERSION_MAJOR(caps.PixelShaderVersion), (unsigned long)D3DSHADER_VERSION_MINOR(caps.PixelShaderVersion),
           corner, centre, (double)frames * draws / seconds);
    fflush(stdout);
    return passed ? 0 : 1;
}
