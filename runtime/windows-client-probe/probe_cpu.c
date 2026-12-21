/*
 * CPU probe for the Windows-client runner: the same C loops, compiled for 32-bit x86 (SSE and x87),
 * 64-bit x86 and native ARM64, so the translated times compare with native ones on one machine.
 * Prints one JSON object. No game code or data.
 */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>

#ifdef _WIN32
#include <windows.h>
static double now(void) {
    LARGE_INTEGER f, c;
    QueryPerformanceFrequency(&f);
    QueryPerformanceCounter(&c);
    return (double)c.QuadPart / (double)f.QuadPart;
}
#else
#include <time.h>
static double now(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (double)t.tv_sec + (double)t.tv_nsec * 1e-9;
}
#endif

#define VECTORS 2048
#define NODES 4096

typedef struct { float x, y, z, w; } vec4;
typedef struct node { struct node* next; uint32_t kind, value; } node;
typedef uint32_t (*handler)(uint32_t, uint32_t);

static vec4 in[VECTORS], out[VECTORS];
static float matrix[16];
static node nodes[NODES];
static uint32_t table[256];

static uint32_t h_add(uint32_t a, uint32_t b) { return a + b * 3u; }
static uint32_t h_xor(uint32_t a, uint32_t b) { return a ^ (b << 5) ^ (b >> 3); }
static uint32_t h_mul(uint32_t a, uint32_t b) { return a * 0x01000193u + b; }
static uint32_t h_sel(uint32_t a, uint32_t b) { return (a & 1u) ? a - b : a + (b >> 1); }
static handler volatile handlers[4] = { h_add, h_xor, h_mul, h_sel };

/* Integer work with table look-ups and shifts (packet parsing, hashing, string work). */
static uint32_t integer_work(int rounds) {
    uint32_t h = 2166136261u;
    for (int r = 0; r < rounds; r++)
        for (uint32_t i = 0; i < 65536; i++) {
            h = (h ^ table[(h ^ i) & 255u]) * 16777619u;
            h ^= h >> 13;
        }
    return h;
}

/* Vectors through a matrix with a divide (animation, culling, camera). */
static float float_work(int rounds) {
    float sum = 0.0f;
    for (int r = 0; r < rounds; r++) {
        for (int i = 0; i < VECTORS; i++) {
            const vec4 v = in[i];
            const float w = matrix[3] * v.x + matrix[7] * v.y + matrix[11] * v.z + matrix[15] * v.w;
            const float s = 1.0f / (w * w + 1.0f);
            out[i].x = (matrix[0] * v.x + matrix[4] * v.y + matrix[8] * v.z + matrix[12] * v.w) * s;
            out[i].y = (matrix[1] * v.x + matrix[5] * v.y + matrix[9] * v.z + matrix[13] * v.w) * s;
            out[i].z = (matrix[2] * v.x + matrix[6] * v.y + matrix[10] * v.z + matrix[14] * v.w) * s;
            out[i].w = w;
        }
        matrix[12] += 0.001f;
        sum += out[r % VECTORS].x;
    }
    return sum;
}

/* Linked nodes and indirect calls (objects, scripts, Lua): the costly case for a translator. */
static uint32_t call_work(int rounds) {
    uint32_t h = 1;
    for (int r = 0; r < rounds; r++)
        for (node* n = &nodes[0]; n; n = n->next) h = handlers[n->kind & 3u](h, n->value);
    return h;
}

int main(int argc, char** argv) {
    const char* label = argc > 1 ? argv[1] : "unnamed";
    for (int i = 0; i < 256; i++) table[i] = (uint32_t)i * 2654435761u;
    for (int i = 0; i < 16; i++) matrix[i] = 0.1f * (float)(i + 1);
    for (int i = 0; i < VECTORS; i++) {
        in[i].x = (float)(i % 97) * 0.5f; in[i].y = (float)(i % 89) * 0.25f;
        in[i].z = (float)(i % 83) * 0.125f; in[i].w = 1.0f;
    }
    for (int i = 0; i < NODES; i++) {
        nodes[i].kind = table[i & 255] >> 7; nodes[i].value = table[(i * 7) & 255];
        nodes[i].next = i + 1 < NODES ? &nodes[i + 1] : NULL;
    }
    integer_work(20); float_work(200); call_work(200); /* warm up: let a translator compile the loops */
    double t0 = now(); uint32_t a = integer_work(4000);
    double t1 = now(); float b = float_work(40000);
    double t2 = now(); uint32_t c = call_work(40000);
    double t3 = now();
    unsigned process = 0, native = 0;
#ifdef _WIN32
    USHORT p = 0, n = 0;
    typedef BOOL(WINAPI * query)(HANDLE, USHORT*, USHORT*);
    query is_wow64 = (query)(void*)GetProcAddress(GetModuleHandleA("kernel32.dll"), "IsWow64Process2");
    if (is_wow64 && is_wow64(GetCurrentProcess(), &p, &n)) { process = p; native = n; }
#endif
    printf("{\"probe\":\"cpu\",\"build\":\"%s\",\"pointerBits\":%d,\"processMachine\":\"0x%x\",\"nativeMachine\":\"0x%x\","
           "\"integerSeconds\":%.3f,\"floatSeconds\":%.3f,\"callSeconds\":%.3f,\"check\":[%u,%.4f,%u]}\n",
           label, (int)(sizeof(void*) * 8), process, native, t1 - t0, t2 - t1, t3 - t2, a, (double)b, c);
    fflush(stdout);
    return 0;
}
