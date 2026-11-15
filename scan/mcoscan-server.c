/*
 * mcoscan-server.c — dis kaynak tarayici + JSON snapshot sunucusu (port 24680). v5
 *
 * Yenilikler (v5):
 *   - RenderManager (singleton) uzerinden DOGRUDAN canli kamera (px, py, pz, yaw, pitch)
 *     okuma! Hicbir manuel kamera hizalama (F4 vs.) veya rawmouse hook gerekmez;
 *     ESC / envanter acikken kamera asla kaymaz, yururken kutular aninda 60 FPS buyur/kuculur.
 *   - Spigot Anti-Xray (EngineMode 2) sahte maden filtresi + HotSpot GC forwarding cozumu.
 *   - Hafif "pos" komutu (60 FPS kamera/pozisyon) + "get" komutu (maden listesi).
 *
 * Derleme:
 *   tools\w64devkit\bin\x86_64-w64-mingw32-gcc.exe -O2 -Wall -Wextra -o dist\mcoscan-server.exe scan\mcoscan-server.c -s -lws2_32 -lm
 */
#include <winsock2.h>
#include <windows.h>
#include <tlhelp32.h>
#include <ws2tcpip.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>

#define ARR_LEN      4096
#define ARR_DATA_OFF 16
#define ARR_TOTAL    (ARR_DATA_OFF + ARR_LEN * 2)
#define WIN          (1 << 20)
#define MAX_ORES     5000
#define NBUF         (1 << 23)   /* 8 MB JSON tampon */
#define CHUNK_KLASS_DEFAULT 0xF801C0EAU

static unsigned g_chunkKlass = CHUNK_KLASS_DEFAULT;

static const int ORE_IDS[] = { 14, 15, 16, 21, 56, 73, 74, 129, 153 };
#define N_ORE_IDS 9
static int ore_idx(int id) {
    for (int i = 0; i < N_ORE_IDS; i++) if (ORE_IDS[i] == id) return i;
    return -1;
}
static int is_ore(int id) {
    return ore_idx(id) >= 0;
}

/*
 * Spigot Anti-Xray (EngineMode 2) filtrelemesi:
 * Sunucu, oyuncunun gormedigi (6 yuzunden hicbiri hava/seffaf bloga komsu olmayan)
 * tas bloklarini sahte maden ID'leriyle (14,15,16,21,48,49,56,73,74,82,129) degistirir.
 * Gercek madenler magara, tunel, su, lav, mesale gibi seffaf/acik bloklara komsudur.
 */
static int is_transparent_block(int id) {
    switch (id) {
    case 0:          /* Air */
    case 6:          /* Sapling */
    case 8: case 9:  /* Water */
    case 10: case 11:/* Lava */
    case 18: case 161: /* Leaves */
    case 20: case 95: case 102: case 160: /* Glass / Panes */
    case 26:         /* Bed */
    case 27: case 28: case 66: case 157: /* Rails */
    case 30:         /* Cobweb */
    case 31: case 32: case 37: case 38: case 39: case 40: case 175: /* Plants / Mushrooms */
    case 34: case 36: /* Piston head / extension */
    case 44: case 126: case 182: /* Single slabs */
    case 50:         /* Torch */
    case 51:         /* Fire */
    case 52:         /* Spawner */
    case 53: case 67: case 108: case 109: case 114: case 128:
    case 134: case 135: case 136: case 156: case 163: case 164: case 180: /* Stairs */
    case 54: case 130: case 146: /* Chests */
    case 55: case 69: case 70: case 72: case 75: case 76: case 77:
    case 93: case 94: case 131: case 132: case 143: case 147: case 148:
    case 149: case 150: case 151: case 154: /* Redstone components */
    case 59: case 81: case 83: case 104: case 105: case 115: case 127: case 141: case 142: /* Crops */
    case 63: case 64: case 65: case 68: case 71: case 96: case 167:
    case 193: case 194: case 195: case 196: case 197: /* Doors / Ladders / Signs / Trapdoors */
    case 78:         /* Snow layer */
    case 79:         /* Ice */
    case 85: case 101: case 107: case 113: case 139:
    case 183: case 184: case 185: case 186: case 187:
    case 188: case 189: case 190: case 191: case 192: /* Fences / Bars / Walls */
    case 90: case 119: /* Portals */
    case 92: case 116: case 117: case 118: case 120: case 122:
    case 138: case 140: case 144: case 145: case 165: case 166: case 171: case 176: case 177: case 178: /* Misc */
    case 106:        /* Vines */
    case 111:        /* Lily pad */
        return 1;
    default:
        return 0;
    }
}

/* ---------- config ---------- */
static volatile int    g_radius = 8;
static volatile double g_range  = 256.0;

/* ---------- Canli Anti-Xray / Chunk Teshis Verisi ---------- */
typedef struct {
    int bx, by, bz, id;
    int n6[6]; /* -x, +x, -y, +y, -z, +z komsu ID'leri */
    double dist2;
} DiagSample;

typedef struct {
    int bx, by, bz, oldId, newId;
    double breakDist;
    double playerDist;
} WatchEvent;

typedef struct {
    int valid;
    int chunks, sections;
    double px, py, pz;
    int rawCnt[N_ORE_IDS], expCnt[N_ORE_IDS], burCnt[N_ORE_IDS];
    int lowRawCnt[N_ORE_IDS], lowExpCnt[N_ORE_IDS]; /* Y <= 16 */
    DiagSample samples[12];
    int sampleN;
    int sec0Id[12], sec0Cnt[12], sec0TopN;
    WatchEvent events[24];
    int eventN;
    int verifiedN;
    int stoneRevealCnt;
    double stoneMaxDist;
    int stoneMaxD[3];
} DiagReport;

static CRITICAL_SECTION g_cs;
static DiagReport g_diag;
static volatile LONG g_diagWanted = 0;

/* Yakin cevre (±8 blok) canli degisim izleyicisi ve duvar arkasindan acilan gercek madenler */
static int g_watchGrid[17][17][17];
static int g_watchValid = 0, g_watchBaseX = 0, g_watchBaseY = 0, g_watchBaseZ = 0;
static struct { int x, y, z; } g_breaks[16];
static int g_breakHead = 0, g_breakCount = 0;
static WatchEvent g_watchEvents[24];
static int g_watchEventN = 0;
typedef struct { int bx, by, bz, id; } OreHit;
#define MAX_VERIFIED 1024
static OreHit g_verified[MAX_VERIFIED];
static int g_verifiedN = 0;
static int g_stoneRevealCnt = 0;
static double g_stoneMaxDist = 0.0;
static int g_stoneMaxD[3] = {0, 0, 0};

static int is_readable_protect(DWORD p) {
    if (p & PAGE_GUARD) return 0;
    switch (p & 0xFF) {
    case PAGE_READWRITE: case PAGE_READONLY:
    case PAGE_EXECUTE_READ: case PAGE_EXECUTE_READWRITE:
    case PAGE_WRITECOPY: case PAGE_EXECUTE_WRITECOPY:
        return 1;
    default: return 0;
    }
}

static DWORD find_pid(const char *proc) {
    HANDLE s = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
    PROCESSENTRY32 pe; pe.dwSize = sizeof(pe);
    DWORD found = 0;
    if (Process32First(s, &pe)) {
        do { if (_stricmp(pe.szExeFile, proc) == 0) { found = pe.th32ProcessID; break; } }
        while (Process32Next(s, &pe));
    }
    CloseHandle(s);
    return found;
}

/* ---------- pipeline cikislari ---------- */
static int cmp_ore(const void *a, const void *b) {
    const OreHit *x = (const OreHit *)a, *y = (const OreHit *)b;
    if (x->bx != y->bx) return x->bx < y->bx ? -1 : 1;
    if (x->by != y->by) return x->by < y->by ? -1 : 1;
    if (x->bz != y->bz) return x->bz < y->bz ? -1 : 1;
    return x->id - y->id;
}
static double g_sortX = 0.0, g_sortZ = 0.0;
static int cmp_ore_distance(const void *a, const void *b) {
    const OreHit *x = (const OreHit *)a, *y = (const OreHit *)b;
    double xd = x->bx - g_sortX, zd = x->bz - g_sortZ;
    double yd = y->bx - g_sortX, wd = y->bz - g_sortZ;
    double dx = xd * xd + zd * zd, dy = yd * yd + wd * wd;
    if (dx < dy) return -1;
    if (dx > dy) return 1;
    return cmp_ore(a, b);
}
typedef struct {
    int cx, cz;
    int oreStart, oreN;
    int nEbs, nNz;
} Chk;
typedef struct {
    Chk    *chks;  int chkN;
    OreHit *ores;  int oreN;
} MapOut;

/* ---------- HotSpot GC forwarding kontrolu ---------- */
static int is_forwarded_mark(unsigned long long mk) {
    return (mk & 3ULL) == 3ULL;
}

static int resolve_obj(HANDLE h, unsigned long long target, unsigned long long *real) {
    unsigned long long cur = target;
    for (int hop = 0; hop < 4; hop++) {
        unsigned long long mk = 0; SIZE_T got = 0;
        if (!ReadProcessMemory(h, (LPCVOID)cur, &mk, 8, &got) || got < 8) return 0;
        if ((mk & 3ULL) == 3ULL) {
            unsigned long long next = mk & ~3ULL;
            if (next >= 0x600000000ULL && next < 0x800000000ULL && (next & 7ULL) == 0 && next != cur) {
                cur = next;
                continue;
            }
            return 0;
        }
        break;
    }
    *real = cur;
    return 1;
}

/* ---------- RenderManager uzerinden DOGRUDAN canli kamera (px,py,pz,yaw,pitch) ----------
 * RenderManager nesnesi (heap'te tekil/singleton):
 *   +012: float  playerViewX (pitch, [-90..90])
 *   +016: double renderPosX
 *   +024: double renderPosZ
 *   +032: double renderPosY
 *   +040: double viewerPosX  (== renderPosX)
 *   +048: double viewerPosY  (== renderPosY)
 *   +056: double viewerPosZ  (== renderPosZ)
 *   +064: float  -9999.0f (0xc61c3c00) veya sabit
 *   +068: float  playerViewY (yaw)
 * Bu yapisal esitlik (X1==X2, Z1==Z2, Y1==Y2) 4 GB heap'te yalnizca RenderManager'da vardir!
 */
static CRITICAL_SECTION g_posCs;
static volatile unsigned long long g_renderMgrAddr = 0;
static volatile double g_refX = 0, g_refY = 64, g_refZ = 0;
static volatile double g_yaw = 0.0, g_pitch = 0.0;

static int check_render_mgr_bytes(const unsigned char *b, double *px, double *py, double *pz, double *yaw, double *pitch) {
    unsigned long long mk = *(const unsigned long long *)b;
    if (is_forwarded_mark(mk)) return 0;
    if ((mk & 7ULL) != 1ULL && (mk & 7ULL) != 5ULL) return 0;
    unsigned kl = *(const unsigned *)(b + 8);
    if ((kl & 0xF8000000U) != 0xF8000000U || kl == 0xF8000000U) return 0;

    /* +88 (worldObj) ve +92 (livingPlayer) gecerli compressed oop olmali */
    unsigned oopWorld  = *(const unsigned *)(b + 88);
    unsigned oopPlayer = *(const unsigned *)(b + 92);
    if (oopWorld < 0xC0000000U || oopPlayer < 0xC0000000U) return 0;

    double rx = *(const double *)(b + 16);
    double rz = *(const double *)(b + 24);
    double ry = *(const double *)(b + 32);
    double vx = *(const double *)(b + 40);
    double vy = *(const double *)(b + 48);
    double vz = *(const double *)(b + 56);
    float pitchF = *(const float *)(b + 12);
    float yawF   = *(const float *)(b + 68);

    if (!isfinite(rx) || !isfinite(ry) || !isfinite(rz)) return 0;
    if (!isfinite(vx) || !isfinite(vy) || !isfinite(vz)) return 0;
    if (!isfinite(pitchF) || !isfinite(yawF)) return 0;
    if (vy < -64.0 || vy > 512.0) return 0;
    if (vx < -30000000.0 || vx > 30000000.0 || vz < -30000000.0 || vz > 30000000.0) return 0;
    if (fabs(vx) < 0.01 && fabs(vz) < 0.01) return 0;
    /* (X, Z, Y) ve (X, Y, Z) dizilimi gercekten farkli Z ve Y degerleriyle eslesmeli:
       bu kosul (x,y,z,x,y,z) veya (1,1,1,1,1,1) nesnelerinin tamaminin eslesmesini matematiksel olarak imkansiz kilar! */
    if (fabs(rz - ry) < 0.01) return 0;
    if (fabs(rx - vx) > 1e-3 || fabs(ry - vy) > 1e-3 || fabs(rz - vz) > 1e-3) return 0;
    if (pitchF < -90.5f || pitchF > 90.5f) return 0;
    if (yawF < -100000.0f || yawF > 100000.0f) return 0;

    *px = vx;
    *py = vy;
    *pz = vz;
    *yaw = (double)yawF;
    *pitch = (double)pitchF;
    return 1;
}

static int read_live_camera(HANDLE h, double *px, double *py, double *pz, double *yaw, double *pitch) {
    unsigned long long addr = g_renderMgrAddr;
    if (addr != 0) {
        unsigned long long realAddr = addr;
        if (resolve_obj(h, addr, &realAddr)) {
            unsigned char b[96]; SIZE_T got = 0;
            if (ReadProcessMemory(h, (LPCVOID)realAddr, b, 96, &got) && got >= 96) {
                if (check_render_mgr_bytes(b, px, py, pz, yaw, pitch)) {
                    if (realAddr != addr) g_renderMgrAddr = realAddr;
                    g_refX = *px; g_refY = *py; g_refZ = *pz;
                    g_yaw = *yaw; g_pitch = *pitch;
                    return 1;
                }
            }
        }
    }
    return 0;
}

static int discover_render_manager(HANDLE h) {
    unsigned char *gBuf = (unsigned char *)VirtualAlloc(NULL, WIN, MEM_COMMIT, PAGE_READWRITE);
    MEMORY_BASIC_INFORMATION mbi;
    unsigned char *p = NULL;
    unsigned long long bestAddr = 0;
    double bestX = 0, bestY = 0, bestZ = 0, bestYaw = 0, bestPitch = 0;

    while (VirtualQueryEx(h, p, &mbi, sizeof(mbi)) == sizeof(mbi)) {
        if (mbi.State == MEM_COMMIT && mbi.Type == MEM_PRIVATE && is_readable_protect(mbi.Protect)) {
            unsigned char *base = (unsigned char *)mbi.BaseAddress;
            for (SIZE_T off = 0; off < mbi.RegionSize; off += WIN) {
                SIZE_T len = mbi.RegionSize - off > WIN ? WIN : mbi.RegionSize - off;
                SIZE_T got = 0;
                if (!ReadProcessMemory(h, base + off, gBuf, len, &got) || got < 96) continue;
                for (SIZE_T i = 0; i + 96 <= got; i += 8) {
                    double px, py, pz, yaw, pitch;
                    if (check_render_mgr_bytes(gBuf + i, &px, &py, &pz, &yaw, &pitch)) {
                        bestAddr = (unsigned long long)(base + off + i);
                        bestX = px; bestY = py; bestZ = pz;
                        bestYaw = yaw; bestPitch = pitch;
                    }
                }
            }
        }
        p = (unsigned char *)mbi.BaseAddress + mbi.RegionSize;
        if (p < (unsigned char *)mbi.BaseAddress) break;
    }
    VirtualFree(gBuf, 0, MEM_RELEASE);

    if (bestAddr != 0) {
        g_renderMgrAddr = bestAddr;
        g_refX = bestX; g_refY = bestY; g_refZ = bestZ;
        g_yaw = bestYaw; g_pitch = bestPitch;
        printf("[camera] RenderManager @ 0x%llx -> pos=(%.2f, %.2f, %.2f) yaw=%.2f pitch=%.2f\n",
               bestAddr, bestX, bestY, bestZ, bestYaw, bestPitch);
        return 1;
    }
    printf("[camera] RenderManager bulunamadi!\n");
    return 0;
}

static int fallback_pos(double *px, double *py, double *pz) {
    FILE *f = fopen("scan\\hedef.txt", "r");
    if (!f) return 0;
    int ok = fscanf(f, "%lf %lf %lf", px, py, pz) == 3;
    fclose(f);
    return ok;
}

/* ---------- Dogrudan Chunk Tarayici (Single-Pass, GC-aware, Anti-Xray filtreli) ---------- */
typedef struct {
    unsigned long long cb;
    unsigned long long storageArr;
    int cx, cz;
    int isLoaded;
} ChunkCand;

static int cmp_chunk_cand(const void *a, const void *b) {
    const ChunkCand *x = (const ChunkCand *)a, *y = (const ChunkCand *)b;
    if (x->cx != y->cx) return x->cx < y->cx ? -1 : 1;
    if (x->cz != y->cz) return x->cz < y->cz ? -1 : 1;
    if (x->isLoaded != y->isLoaded) return y->isLoaded - x->isLoaded;
    if (x->cb != y->cb) return x->cb > y->cb ? -1 : 1;
    return 0;
}

static int cmp_int(const void *a, const void *b) {
    int x = *(const int *)a, y = *(const int *)b;
    return x < y ? -1 : x > y ? 1 : 0;
}

/* ---------- Komsu-chunk farkindaligi ile aciga cikmis maden tespiti ---------- */
typedef struct {
    int cx, cz;
    unsigned short *sec[16];   /* NULL = bos (hava) katman */
} ChunkData;

static ChunkData *find_chunk(ChunkData *cds, int n, int cx, int cz) {
    for (int i = 0; i < n; i++) if (cds[i].cx == cx && cds[i].cz == cz) return &cds[i];
    return NULL;
}

/* Komsu blok id'si; bilinmeyen (yuklenmemis chunk / dunya dibi) = -1 (opak say) */
static int neighbor_id(ChunkData *cds, int n, ChunkData *c, int sj, int lx, int ly, int lz) {
    if (ly < 0)  { if (sj == 0) return -1; sj--; ly = 15; }
    else if (ly > 15) { if (sj == 15) return 0; sj++; ly = 0; }
    if (lx < 0)  { c = find_chunk(cds, n, c->cx - 1, c->cz); lx = 15; }
    else if (lx > 15) { c = find_chunk(cds, n, c->cx + 1, c->cz); lx = 0; }
    if (lz < 0)  { c = find_chunk(cds, n, c->cx, c->cz - 1); lz = 15; }
    else if (lz > 15) { c = find_chunk(cds, n, c->cx, c->cz + 1); lz = 0; }
    if (!c) return -1;
    if (!c->sec[sj]) return 0;
    return c->sec[sj][(ly << 8) | (lz << 4) | lx] >> 4;
}

static int ore_exposed_xchunk(ChunkData *cds, int n, ChunkData *c, int sj, int idx) {
    int lx = idx & 15, lz = (idx >> 4) & 15, ly = (idx >> 8) & 15;
    static const int D[6][3] = {{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}};
    for (int k = 0; k < 6; k++) {
        int id = neighbor_id(cds, n, c, sj, lx + D[k][0], ly + D[k][1], lz + D[k][2]);
        if (id >= 0 && is_transparent_block(id)) return 1;
    }
    return 0;
}

#define MAX_CACHED_CHUNKS 1024
typedef struct {
    unsigned long long cb;
    int cx, cz;
} CachedChunkAddr;
static CachedChunkAddr g_knownChunks[MAX_CACHED_CHUNKS];
static int g_knownChunkN = 0;

static int read_chunk_sections(HANDLE h, unsigned long long storageArr, int cx, int cz, ChunkData *cdp) {
    static unsigned char secRaw[16][ARR_TOTAL];
    int hasSec[16];
    unsigned long long liveStorage = storageArr;
    if (!resolve_obj(h, storageArr, &liveStorage)) return 0;

    unsigned char arrBuf[80]; SIZE_T ag = 0;
    if (!ReadProcessMemory(h, (LPCVOID)liveStorage, arrBuf, 80, &ag) || ag != 80) return 0;
    if (is_forwarded_mark(*(unsigned long long *)arrBuf)) return 0;
    if (*(int *)(arrBuf + 12) != 16) return 0;

    int nSec = 0;
    memset(hasSec, 0, sizeof(hasSec));
    for (int sj = 0; sj < 16; sj++) {
        unsigned eraw = *(unsigned *)(arrBuf + 16 + sj * 4);
        if (!eraw) continue;
        unsigned long long ea = (unsigned long long)eraw << 3, er = ea;
        if (ea < 0x600000000ULL || ea >= 0x800000000ULL) continue;
        if (!resolve_obj(h, ea, &er)) continue;

        unsigned char ebsBuf[40]; SIZE_T eg = 0;
        if (!ReadProcessMemory(h, (LPCVOID)er, ebsBuf, 40, &eg) || eg != 40) continue;
        int sy = *(int *)(ebsBuf + 16);
        if (sy != sj * 16) continue;

        unsigned soop = *(unsigned *)(ebsBuf + 28);
        if (!soop) continue;
        unsigned long long ss = (unsigned long long)soop << 3, sreal = ss;
        if (ss < 0x600000000ULL || ss >= 0x800000000ULL) continue;
        if (!resolve_obj(h, ss, &sreal)) continue;

        SIZE_T sg = 0;
        if (!ReadProcessMemory(h, (LPCVOID)sreal, secRaw[sj], ARR_TOTAL, &sg) || sg != ARR_TOTAL) continue;
        if (*(int *)(secRaw[sj] + 12) != ARR_LEN) continue;
        hasSec[sj] = 1;
        nSec++;
    }
    if (nSec <= 0) return 0;

    cdp->cx = cx; cdp->cz = cz;
    for (int sj = 0; sj < 16; sj++) {
        cdp->sec[sj] = NULL;
        if (!hasSec[sj]) continue;
        cdp->sec[sj] = (unsigned short *)malloc(ARR_LEN * 2);
        memcpy(cdp->sec[sj], secRaw[sj] + ARR_DATA_OFF, ARR_LEN * 2);
    }
    return nSec;
}

static int get_world_block(ChunkData *cds, int cdN, int wx, int wy, int wz) {
    if (wy < 0 || wy > 255) return -1;
    int cx = (wx >= 0) ? (wx / 16) : ((wx - 15) / 16);
    int cz = (wz >= 0) ? (wz / 16) : ((wz - 15) / 16);
    ChunkData *c = find_chunk(cds, cdN, cx, cz);
    if (!c) return -1;
    int sj = wy >> 4;
    if (!c->sec[sj]) return 0;
    int lx = wx - cx * 16;
    int lz = wz - cz * 16;
    int ly = wy & 15;
    return c->sec[sj][(ly << 8) | (lz << 4) | lx] >> 4;
}

static void add_verified_ore(int bx, int by, int bz, int id) {
    for (int i = 0; i < g_verifiedN; i++) {
        if (g_verified[i].bx == bx && g_verified[i].by == by && g_verified[i].bz == bz) {
            g_verified[i].id = id;
            return;
        }
    }
    if (g_verifiedN < MAX_VERIFIED) {
        g_verified[g_verifiedN].bx = bx;
        g_verified[g_verifiedN].by = by;
        g_verified[g_verifiedN].bz = bz;
        g_verified[g_verifiedN].id = id;
        g_verifiedN++;
        return;
    }
    /* Doluysa once degerli olmayan (komur/demir/kiziltas) en uzak kaydi degistir */
    int isVal = (id == 56 || id == 14 || id == 129);
    int farIdx = -1;
    double farD2 = -1.0;
    for (int i = 0; i < g_verifiedN; i++) {
        int vid = g_verified[i].id;
        int vVal = (vid == 56 || vid == 14 || vid == 129);
        if (vVal && !isVal) continue;
        double dx = g_verified[i].bx - g_refX;
        double dz = g_verified[i].bz - g_refZ;
        double d2 = dx * dx + dz * dz + (vVal ? 0.0 : 1e8);
        if (d2 > farD2) { farD2 = d2; farIdx = i; }
    }
    if (farIdx < 0) return;
    g_verified[farIdx].bx = bx;
    g_verified[farIdx].by = by;
    g_verified[farIdx].bz = bz;
    g_verified[farIdx].id = id;
}

static void record_break(int wx, int wy, int wz) {
    g_breaks[g_breakHead].x = wx;
    g_breaks[g_breakHead].y = wy;
    g_breaks[g_breakHead].z = wz;
    g_breakHead = (g_breakHead + 1) & 15;
    if (g_breakCount < 16) g_breakCount++;
}

static double nearest_break_dist(int wx, int wy, int wz, int *dxOut, int *dyOut, int *dzOut) {
    if (g_breakCount == 0) return -1.0;
    double best = 1e9;
    int bdx = 0, bdy = 0, bdz = 0;
    for (int i = 0; i < g_breakCount; i++) {
        int dx = wx - g_breaks[i].x;
        int dy = wy - g_breaks[i].y;
        int dz = wz - g_breaks[i].z;
        double d = sqrt((double)(dx * dx + dy * dy + dz * dz));
        if (d < best) { best = d; bdx = dx; bdy = dy; bdz = dz; }
    }
    if (dxOut) *dxOut = bdx;
    if (dyOut) *dyOut = bdy;
    if (dzOut) *dzOut = bdz;
    return best;
}

static void update_local_watch(ChunkData *cds, int cdN) {
    int ix = (int)floor(g_refX);
    int iy = (int)floor(g_refY);
    int iz = (int)floor(g_refZ);
    if (iy < 0 || iy > 255) return;
    int centerCx = (ix >= 0) ? (ix / 16) : ((ix - 15) / 16);
    int centerCz = (iz >= 0) ? (iz / 16) : ((iz - 15) / 16);
    if (!find_chunk(cds, cdN, centerCx, centerCz)) return;

    if (!g_watchValid || abs(ix - g_watchBaseX) > 4 || abs(iy - g_watchBaseY) > 4 || abs(iz - g_watchBaseZ) > 4) {
        g_watchBaseX = ix; g_watchBaseY = iy; g_watchBaseZ = iz;
        for (int dx = -8; dx <= 8; dx++)
            for (int dy = -8; dy <= 8; dy++)
                for (int dz = -8; dz <= 8; dz++)
                    g_watchGrid[dx + 8][dy + 8][dz + 8] = get_world_block(cds, cdN, ix + dx, iy + dy, iz + dz);
        g_watchValid = 1;
        return;
    }

    int newGrid[17][17][17];
    int brokeAny = 0;
    for (int dx = -8; dx <= 8; dx++) {
        for (int dy = -8; dy <= 8; dy++) {
            for (int dz = -8; dz <= 8; dz++) {
                int wx = g_watchBaseX + dx, wy = g_watchBaseY + dy, wz = g_watchBaseZ + dz;
                int oldId = g_watchGrid[dx + 8][dy + 8][dz + 8];
                int newId = get_world_block(cds, cdN, wx, wy, wz);
                newGrid[dx + 8][dy + 8][dz + 8] = newId;
                if (oldId > 0 && newId == 0) {
                    record_break(wx, wy, wz);
                    brokeAny = 1;
                }
            }
        }
    }

    int passStoneCnt = 0;
    double passStoneMax = 0.0;
    int passDx = 0, passDy = 0, passDz = 0;

    for (int dx = -8; dx <= 8; dx++) {
        for (int dy = -8; dy <= 8; dy++) {
            for (int dz = -8; dz <= 8; dz++) {
                int wx = g_watchBaseX + dx, wy = g_watchBaseY + dy, wz = g_watchBaseZ + dz;
                int oldId = g_watchGrid[dx + 8][dy + 8][dz + 8];
                int newId = newGrid[dx + 8][dy + 8][dz + 8];
                if (newId < 0) continue;
                if (oldId < 0) { g_watchGrid[dx + 8][dy + 8][dz + 8] = newId; continue; }
                if (oldId == newId) continue;
                g_watchGrid[dx + 8][dy + 8][dz + 8] = newId;

                if (oldId > 1 && newId == 1 && brokeAny) {
                    int bdx = 0, bdy = 0, bdz = 0;
                    double bd = nearest_break_dist(wx, wy, wz, &bdx, &bdy, &bdz);
                    if (bd >= 0.0 && bd <= 6.5) {
                        passStoneCnt++;
                        if (bd > passStoneMax) {
                            passStoneMax = bd;
                            passDx = bdx; passDy = bdy; passDz = bdz;
                        }
                    }
                }

                if (oldId > 0 && is_ore(newId)) {
                    if ((oldId == 73 && newId == 74) || (oldId == 74 && newId == 73)) {
                        add_verified_ore(wx, wy, wz, newId);
                        continue;
                    }
                    add_verified_ore(wx, wy, wz, newId);
                    double pDist = sqrt((wx + 0.5 - g_refX) * (wx + 0.5 - g_refX) +
                                        (wy + 0.5 - g_refY) * (wy + 0.5 - g_refY) +
                                        (wz + 0.5 - g_refZ) * (wz + 0.5 - g_refZ));
                    double bDist = nearest_break_dist(wx, wy, wz, NULL, NULL, NULL);
                    WatchEvent ev;
                    ev.bx = wx; ev.by = wy; ev.bz = wz;
                    ev.oldId = oldId; ev.newId = newId;
                    ev.breakDist = bDist;
                    ev.playerDist = pDist;
                    if (g_watchEventN == 24) {
                        memmove(&g_watchEvents[0], &g_watchEvents[1], 23 * sizeof(WatchEvent));
                        g_watchEventN = 23;
                    }
                    g_watchEvents[g_watchEventN++] = ev;
                    printf("[watch] (%d,%d,%d) id=%d -> %d | kirmaMesafe=%.2f oyuncuMesafe=%.2f\n",
                           wx, wy, wz, oldId, newId, bDist, pDist);
                }
            }
        }
    }

    if (passStoneCnt > 0) {
        g_stoneRevealCnt = passStoneCnt;
        g_stoneMaxDist = passStoneMax;
        g_stoneMaxD[0] = passDx; g_stoneMaxD[1] = passDy; g_stoneMaxD[2] = passDz;
        printf("[radius] tas acilma (fake->1): adet=%d maxMesafe=%.2f (%d,%d,%d)\n",
               passStoneCnt, passStoneMax, passDx, passDy, passDz);
    }
}

static void scan_chunks_to_map(ChunkData *cds, int cdN, MapOut *mo, int *rawOreOut, int collectDiag) {
    mo->chks = (Chk *)malloc(65536 * sizeof(Chk));
    mo->chkN = 0;
    int oreCap = 16384;
    mo->ores = (OreHit *)malloc((size_t)oreCap * sizeof(OreHit));
    mo->oreN = 0;
    int rawOreTotal = 0;

    update_local_watch(cds, cdN);

    DiagReport *dr = NULL;
    int *sec0Hist = NULL;
    int refCx = (int)floor(g_refX / 16.0);
    int refCz = (int)floor(g_refZ / 16.0);
    if (collectDiag) {
        dr = (DiagReport *)calloc(1, sizeof(DiagReport));
        dr->valid = 1;
        dr->chunks = cdN;
        dr->px = g_refX; dr->py = g_refY; dr->pz = g_refZ;
        sec0Hist = (int *)calloc(4096, sizeof(int));
    }

    for (int ci = 0; ci < cdN; ci++) {
        ChunkData *c = &cds[ci];
        if (mo->chkN >= 65536) break;
        Chk *ck = &mo->chks[mo->chkN++];
        ck->cx = c->cx; ck->cz = c->cz;
        ck->oreStart = mo->oreN; ck->oreN = 0; ck->nEbs = 0; ck->nNz = 0;
        int isCurChunk = (c->cx == refCx && c->cz == refCz);
        for (int sj = 0; sj < 16; sj++) {
            if (!c->sec[sj]) continue;
            ck->nEbs++;
            if (dr) dr->sections++;
            const unsigned short *sd = c->sec[sj];
            int lavaCnt = 0, lavaSumX = 0, lavaSumZ = 0, lavaMaxY = 8;
            for (int di = 0; di < ARR_LEN; di++) {
                int dv = sd[di];
                int bid = dv >> 4;
                if (dr && sj == 0 && isCurChunk && bid >= 0 && bid < 4096) {
                    sec0Hist[bid]++;
                }
                if (!dv) continue;
                if (sj == 0 && (bid == 10 || bid == 11)) {
                    int ly = (di >> 8) & 15;
                    /* Y=8..14 arasinda ustu HAVA (0) olan gercek acik yeralti lav gollerini say */
                    if (ly >= 8 && ly <= 14 && (sd[di + 256] >> 4) == 0) {
                        lavaCnt++;
                        lavaSumX += (di & 15);
                        lavaSumZ += ((di >> 4) & 15);
                        if (ly > lavaMaxY) lavaMaxY = ly;
                    }
                }
                int oidx = ore_idx(bid);
                if (oidx < 0) continue;
                rawOreTotal++;
                int wy = sj * 16 + ((di >> 8) & 15);
                if (dr) {
                    dr->rawCnt[oidx]++;
                    if (wy <= 16) dr->lowRawCnt[oidx]++;
                }
                if (!ore_exposed_xchunk(cds, cdN, c, sj, di)) {
                    if (dr) {
                        dr->burCnt[oidx]++;
                        if (bid == 56 || bid == 14 || bid == 129) {
                            int wx = c->cx * 16 + (di & 15);
                            int wz = c->cz * 16 + ((di >> 4) & 15);
                            double ddx = wx + 0.5 - g_refX;
                            double ddy = wy + 0.5 - g_refY;
                            double ddz = wz + 0.5 - g_refZ;
                            double d2 = ddx * ddx + ddy * ddy + ddz * ddz;
                            if (d2 <= 64.0 * 64.0) {
                                int lx = di & 15, lz = (di >> 4) & 15, ly = (di >> 8) & 15;
                                static const int D[6][3] = {{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}};
                                DiagSample sp;
                                sp.bx = wx; sp.by = wy; sp.bz = wz; sp.id = bid; sp.dist2 = d2;
                                for (int k = 0; k < 6; k++)
                                    sp.n6[k] = neighbor_id(cds, cdN, c, sj, lx + D[k][0], ly + D[k][1], lz + D[k][2]);
                                if (dr->sampleN < 12) {
                                    dr->samples[dr->sampleN++] = sp;
                                } else {
                                    int worst = 0;
                                    for (int si = 1; si < 12; si++)
                                        if (dr->samples[si].dist2 > dr->samples[worst].dist2) worst = si;
                                    if (sp.dist2 < dr->samples[worst].dist2)
                                        dr->samples[worst] = sp;
                                }
                            }
                        }
                    }
                    continue;
                }
                if (dr) {
                    dr->expCnt[oidx]++;
                    if (wy <= 16) dr->lowExpCnt[oidx]++;
                }
                if (mo->oreN >= oreCap) {
                    oreCap *= 2;
                    mo->ores = (OreHit *)realloc(mo->ores, (size_t)oreCap * sizeof(OreHit));
                }
                mo->ores[mo->oreN].bx = c->cx * 16 + (di & 15);
                mo->ores[mo->oreN].by = wy;
                mo->ores[mo->oreN].bz = c->cz * 16 + ((di >> 4) & 15);
                mo->ores[mo->oreN].id = bid;
                mo->oreN++;
                ck->oreN++;
                ck->nNz++;
            }
            if (sj == 0 && lavaCnt >= 10) {
                int avgLx = lavaSumX / lavaCnt;
                int avgLz = lavaSumZ / lavaCnt;
                int bestLx = avgLx, bestLz = avgLz, bestLy = lavaMaxY, bestD2 = 9999;
                for (int di = 0; di < ARR_LEN; di++) {
                    int bid = sd[di] >> 4;
                    if (bid != 10 && bid != 11) continue;
                    int ly = (di >> 8) & 15;
                    if (ly < 8 || ly > 14 || (sd[di + 256] >> 4) != 0) continue;
                    int lx = di & 15, lz = (di >> 4) & 15;
                    int d2 = (lx - avgLx) * (lx - avgLx) + (lz - avgLz) * (lz - avgLz) + (lavaMaxY - ly) * 4;
                    if (d2 < bestD2) {
                        bestD2 = d2;
                        bestLx = lx; bestLy = ly; bestLz = lz;
                    }
                }
                if (mo->oreN >= oreCap) {
                    oreCap *= 2;
                    mo->ores = (OreHit *)realloc(mo->ores, (size_t)oreCap * sizeof(OreHit));
                }
                mo->ores[mo->oreN].bx = c->cx * 16 + bestLx;
                mo->ores[mo->oreN].by = bestLy;
                mo->ores[mo->oreN].bz = c->cz * 16 + bestLz;
                mo->ores[mo->oreN].id = 11;
                mo->oreN++;
                ck->oreN++;
                ck->nNz++;
            }
        }
    }
    /* Duvar arkasindan canli acilan doğrulanmis madenleri koru ve ekle */
    int kept = 0;
    for (int vi = 0; vi < g_verifiedN; vi++) {
        OreHit vh = g_verified[vi];
        double dx = vh.bx - g_refX, dz = vh.bz - g_refZ;
        if (dx * dx + dz * dz > 96.0 * 96.0) continue;
        int cur = get_world_block(cds, cdN, vh.bx, vh.by, vh.bz);
        int match = (cur == vh.id) || ((cur == 73 || cur == 74) && (vh.id == 73 || vh.id == 74));
        if (!match) continue;
        if (cur == 73 || cur == 74) vh.id = cur;
        g_verified[kept++] = vh;
        if (mo->oreN >= oreCap) {
            oreCap *= 2;
            mo->ores = (OreHit *)realloc(mo->ores, (size_t)oreCap * sizeof(OreHit));
        }
        mo->ores[mo->oreN++] = vh;
    }
    g_verifiedN = kept;

    if (dr) {
        for (int b = 0; b < 4096; b++) {
            int cnt = sec0Hist[b];
            if (cnt <= 0) continue;
            if (dr->sec0TopN < 12) {
                dr->sec0Id[dr->sec0TopN] = b;
                dr->sec0Cnt[dr->sec0TopN] = cnt;
                dr->sec0TopN++;
            } else {
                int minI = 0;
                for (int k = 1; k < 12; k++)
                    if (dr->sec0Cnt[k] < dr->sec0Cnt[minI]) minI = k;
                if (cnt > dr->sec0Cnt[minI]) {
                    dr->sec0Id[minI] = b;
                    dr->sec0Cnt[minI] = cnt;
                }
            }
        }
        /* Azalan sirala */
        for (int a = 0; a < dr->sec0TopN; a++) {
            for (int b = a + 1; b < dr->sec0TopN; b++) {
                if (dr->sec0Cnt[b] > dr->sec0Cnt[a]) {
                    int ti = dr->sec0Id[a], tc = dr->sec0Cnt[a];
                    dr->sec0Id[a] = dr->sec0Id[b]; dr->sec0Cnt[a] = dr->sec0Cnt[b];
                    dr->sec0Id[b] = ti; dr->sec0Cnt[b] = tc;
                }
            }
        }
        dr->eventN = g_watchEventN;
        for (int ei = 0; ei < g_watchEventN; ei++) dr->events[ei] = g_watchEvents[ei];
        dr->verifiedN = g_verifiedN;
        dr->stoneRevealCnt = g_stoneRevealCnt;
        dr->stoneMaxDist = g_stoneMaxDist;
        dr->stoneMaxD[0] = g_stoneMaxD[0];
        dr->stoneMaxD[1] = g_stoneMaxD[1];
        dr->stoneMaxD[2] = g_stoneMaxD[2];

        EnterCriticalSection(&g_cs);
        g_diag = *dr;
        LeaveCriticalSection(&g_cs);
        free(sec0Hist);
        free(dr);
    }
    *rawOreOut = rawOreTotal;
}

static int fast_rescan(HANDLE h, MapOut *mo) {
    if (g_knownChunkN < 9) return 0;
    int refCx = (int)floor(g_refX / 16.0);
    int refCz = (int)floor(g_refZ / 16.0);

    int cdCap = g_knownChunkN, cdN = 0;
    ChunkData *cds = (ChunkData *)malloc((size_t)cdCap * sizeof(ChunkData));
    int hasCenter = 0;

    for (int i = 0; i < g_knownChunkN; i++) {
        int ecx = g_knownChunks[i].cx, ecz = g_knownChunks[i].cz;
        if (abs(ecx - refCx) > 12 || abs(ecz - refCz) > 12) continue;

        unsigned long long liveCb = g_knownChunks[i].cb;
        if (!resolve_obj(h, g_knownChunks[i].cb, &liveCb)) continue;
        unsigned char cbuf[96]; SIZE_T got = 0;
        if (!ReadProcessMemory(h, (LPCVOID)liveCb, cbuf, 96, &got) || got < 84) continue;
        if (is_forwarded_mark(*(unsigned long long *)cbuf)) continue;
        if (*(unsigned *)(cbuf + 8) != g_chunkKlass) continue;
        if (*(unsigned char *)(cbuf + 44) == 0) continue;
        if (*(int *)(cbuf + 32) != ecx || *(int *)(cbuf + 36) != ecz) continue;

        unsigned storageRv = *(unsigned *)(cbuf + 76);
        if (!storageRv) continue;
        unsigned long long storageArr = (unsigned long long)storageRv << 3;
        if (storageArr < 0x600000000ULL || storageArr >= 0x800000000ULL) continue;

        if (read_chunk_sections(h, storageArr, ecx, ecz, &cds[cdN]) > 0) {
            g_knownChunks[i].cb = liveCb;
            if (ecx == refCx && ecz == refCz) hasCenter = 1;
            cdN++;
        }
    }

    if (!hasCenter || cdN < g_knownChunkN / 2) {
        for (int ci = 0; ci < cdN; ci++)
            for (int sj = 0; sj < 16; sj++) free(cds[ci].sec[sj]);
        free(cds);
        return 0;
    }

    int rawOreTotal = 0;
    int doDiag = (InterlockedExchange(&g_diagWanted, 0) != 0);
    scan_chunks_to_map(cds, cdN, mo, &rawOreTotal, doDiag);
    for (int ci = 0; ci < cdN; ci++)
        for (int sj = 0; sj < 16; sj++) free(cds[ci].sec[sj]);
    free(cds);
    return 1;
}

static void pipeline(HANDLE h, MapOut *mo) {
    unsigned char *gBuf = (unsigned char *)VirtualAlloc(NULL, WIN, MEM_COMMIT, PAGE_READWRITE);
    MEMORY_BASIC_INFORMATION mbi;
    unsigned long long t0 = GetTickCount64();

    int candCap = 4096, candN = 0;
    ChunkCand *cands = (ChunkCand *)malloc((size_t)candCap * sizeof(ChunkCand));

    int refCx = (int)floor(g_refX / 16.0);
    int refCz = (int)floor(g_refZ / 16.0);

    for (int attempt = 0; attempt < 2; attempt++) {
        candN = 0;
        unsigned char *p = NULL;
        while (VirtualQueryEx(h, p, &mbi, sizeof(mbi)) == sizeof(mbi)) {
            if (mbi.State == MEM_COMMIT && mbi.Type == MEM_PRIVATE && is_readable_protect(mbi.Protect)) {
                unsigned char *base = (unsigned char *)mbi.BaseAddress;
                for (SIZE_T off = 0; off < mbi.RegionSize; off += WIN) {
                    SIZE_T n = mbi.RegionSize - off > WIN ? WIN : mbi.RegionSize - off;
                    SIZE_T got = 0;
                    if (!ReadProcessMemory(h, base + off, gBuf, n, &got) || got < 96) continue;
                    for (SIZE_T i = 0; i + 96 <= got; i += 8) {
                        unsigned long long mk = *(unsigned long long *)(gBuf + i);
                        if (is_forwarded_mark(mk)) continue;

                        /* RenderManager henuz bulunmadiysa ayni geciste yakala */
                        if (g_renderMgrAddr == 0) {
                            double px, py, pz, yw, pt;
                            if (check_render_mgr_bytes(gBuf + i, &px, &py, &pz, &yw, &pt)) {
                                g_renderMgrAddr = (unsigned long long)(base + off + i);
                                g_refX = px; g_refY = py; g_refZ = pz;
                                g_yaw = yw; g_pitch = pt;
                                refCx = (int)floor(g_refX / 16.0);
                                refCz = (int)floor(g_refZ / 16.0);
                                printf("[camera] RenderManager @ 0x%llx -> pos=(%.2f, %.2f, %.2f) yaw=%.2f pitch=%.2f\n",
                                       g_renderMgrAddr, px, py, pz, yw, pt);
                            }
                        }

                        unsigned klass = *(unsigned *)(gBuf + i + 8);
                        if (attempt == 0) {
                            if (klass != g_chunkKlass) continue;
                        } else {
                            if ((klass & 0xF8000000U) != 0xF8000000U) continue;
                            if (*(unsigned long long *)(gBuf + i + 16) != 0ULL) continue;
                            if (*(unsigned long long *)(gBuf + i + 24) != 0ULL) continue;
                            if (*(unsigned char *)(gBuf + i + 44) != 1) continue;
                        }

                        int cx = *(int *)(gBuf + i + 32);
                        int cz = *(int *)(gBuf + i + 36);
                        if (cx < -1000000 || cx > 1000000 || cz < -1000000 || cz > 1000000) continue;
                        if (cx == 0 && cz == 0 && (abs(refCx) > 32 || abs(refCz) > 32)) continue;
                        if (attempt == 1 && (abs(cx - refCx) > 16 || abs(cz - refCz) > 16)) continue;

                        unsigned storageRv = *(unsigned *)(gBuf + i + 76);
                        if (!storageRv) continue;
                        unsigned long long storageArr = (unsigned long long)storageRv << 3;
                        if (storageArr < 0x600000000ULL || storageArr >= 0x800000000ULL) continue;

                        if (attempt == 1) {
                            unsigned long long liveStorage = storageArr;
                            int alen = 0; SIZE_T ag = 0;
                            if (!resolve_obj(h, storageArr, &liveStorage)) continue;
                            if (!ReadProcessMemory(h, (LPCVOID)(liveStorage + 12), &alen, 4, &ag) || ag != 4 || alen != 16) continue;
                            g_chunkKlass = klass;
                            printf("[scan] yeni Chunk klass kesfedildi: 0x%08x\n", g_chunkKlass);
                        }

                        if (candN == candCap) {
                            candCap *= 2;
                            cands = (ChunkCand *)realloc(cands, (size_t)candCap * sizeof(ChunkCand));
                        }
                        cands[candN].cb = (unsigned long long)(base + off + i);
                        cands[candN].storageArr = storageArr;
                        cands[candN].cx = cx;
                        cands[candN].cz = cz;
                        cands[candN].isLoaded = (*(unsigned char *)(gBuf + i + 44) != 0) ? 1 : 0;
                        candN++;
                    }
                }
            }
            p = (unsigned char *)mbi.BaseAddress + mbi.RegionSize;
            if (p < (unsigned char *)mbi.BaseAddress) break;
        }
        if (candN > 0) break;
    }

    int nearRef = 0;
    for (int i = 0; i < candN; i++) {
        if (cands[i].isLoaded && abs(cands[i].cx - refCx) <= 16 && abs(cands[i].cz - refCz) <= 16)
            nearRef++;
    }
    if (nearRef < 4 && candN >= 8) {
        int *xs = (int *)malloc((size_t)candN * sizeof(int));
        int *zs = (int *)malloc((size_t)candN * sizeof(int));
        int mN = 0;
        for (int i = 0; i < candN; i++) {
            if (cands[i].isLoaded) { xs[mN] = cands[i].cx; zs[mN] = cands[i].cz; mN++; }
        }
        if (mN == 0) {
            for (int i = 0; i < candN; i++) { xs[mN] = cands[i].cx; zs[mN] = cands[i].cz; mN++; }
        }
        qsort(xs, mN, sizeof(int), cmp_int);
        qsort(zs, mN, sizeof(int), cmp_int);
        int medCx = xs[mN / 2], medCz = zs[mN / 2];
        free(xs); free(zs);
        g_refX = medCx * 16.0 + 8.0;
        g_refZ = medCz * 16.0 + 8.0;
        refCx = medCx;
        refCz = medCz;
    }

    qsort(cands, candN, sizeof(ChunkCand), cmp_chunk_cand);

    int uniqueChunks = 0, totalSections = 0, rawOreTotal = 0;
    int cdN = 0, cdCap = 1024; ChunkData *cds = (ChunkData *)malloc((size_t)cdCap * sizeof(ChunkData));
    g_knownChunkN = 0;

    int i = 0;
    while (i < candN) {
        int j = i;
        while (j < candN && cands[j].cx == cands[i].cx && cands[j].cz == cands[i].cz) j++;

        int cx = cands[i].cx, cz = cands[i].cz;
        if (abs(cx - refCx) <= 12 && abs(cz - refCz) <= 12) {
            for (int k = i; k < j; k++) {
                if (cdN == cdCap) {
                    cdCap *= 2;
                    cds = (ChunkData *)realloc(cds, (size_t)cdCap * sizeof(ChunkData));
                }
                int nSec = read_chunk_sections(h, cands[k].storageArr, cx, cz, &cds[cdN]);
                if (nSec > 0) {
                    if (g_knownChunkN < MAX_CACHED_CHUNKS) {
                        g_knownChunks[g_knownChunkN].cb = cands[k].cb;
                        g_knownChunks[g_knownChunkN].cx = cx;
                        g_knownChunks[g_knownChunkN].cz = cz;
                        g_knownChunkN++;
                    }
                    cdN++;
                    uniqueChunks++;
                    totalSections += nSec;
                    break;
                }
            }
        }
        i = j;
    }

    InterlockedExchange(&g_diagWanted, 0);
    scan_chunks_to_map(cds, cdN, mo, &rawOreTotal, 1);
    for (int ci = 0; ci < cdN; ci++)
        for (int sj = 0; sj < 16; sj++) free(cds[ci].sec[sj]);
    free(cds);

    printf("[scan] %llu ms | adayChunk=%d aktifChunk=%d katman=%d hamOre=%d -> gercekAcikOre=%d\n",
           (unsigned long long)(GetTickCount64() - t0),
           candN, uniqueChunks, totalSections, rawOreTotal, mo->oreN);
    EnterCriticalSection(&g_cs);
    if (g_diag.valid) {
        /* 56=Elmas, 14=Altin, 129=Zumrut, 15=Demir, 16=Komur */
        printf("[diag] Elmas(56): ham=%d acik=%d gomulu=%d | Altin(14): ham=%d acik=%d gomulu=%d | Zumrut(129): ham=%d acik=%d gomulu=%d | Demir(15): ham=%d acik=%d gomulu=%d\n",
               g_diag.rawCnt[4], g_diag.expCnt[4], g_diag.burCnt[4],
               g_diag.rawCnt[0], g_diag.expCnt[0], g_diag.burCnt[0],
               g_diag.rawCnt[7], g_diag.expCnt[7], g_diag.burCnt[7],
               g_diag.rawCnt[1], g_diag.expCnt[1], g_diag.burCnt[1]);
    }
    LeaveCriticalSection(&g_cs);

    free(cands);
    VirtualFree(gBuf, 0, MEM_RELEASE);
}

/* ---------- ore cache ---------- */
static OreHit *g_cache = NULL;
static int     g_cacheN = 0;
static int     g_cacheChunks = 0;
static int     g_cacheEbs = 0;
static volatile LONG g_cacheReady = 0;

static void publish(MapOut *mo, int quiet) {
    OreHit *nc = (OreHit *)malloc((size_t)(mo->oreN ? mo->oreN : 1) * sizeof(OreHit));
    int n = 0;
    int totalEbs = 0;
    for (int c = 0; c < mo->chkN; c++) {
        totalEbs += mo->chks[c].nEbs;
        for (int k = 0; k < mo->chks[c].oreN; k++)
            nc[n++] = mo->ores[mo->chks[c].oreStart + k];
    }
    qsort(nc, n, sizeof(OreHit), cmp_ore);
    int uniqueN = 0;
    for (int i = 0; i < n; i++) {
        if (uniqueN == 0 || cmp_ore(&nc[i], &nc[uniqueN - 1]) != 0)
            nc[uniqueN++] = nc[i];
    }
    n = uniqueN;

    g_sortX = g_refX;
    g_sortZ = g_refZ;
    qsort(nc, n, sizeof(OreHit), cmp_ore_distance);

    EnterCriticalSection(&g_cs);
    free(g_cache);
    g_cache = nc;
    g_cacheN = n;
    g_cacheChunks = mo->chkN;
    g_cacheEbs = totalEbs;
    LeaveCriticalSection(&g_cs);
    InterlockedExchange(&g_cacheReady, 1);
    if (!quiet) {
        printf("[cache] publish: %d gercek maden (%d chunk) pos=(%.1f, %.1f, %.1f) yaw=%.1f pitch=%.1f\n",
               n, mo->chkN, g_refX, g_refY, g_refZ, g_yaw, g_pitch);
    }
}

static DWORD WINAPI scanner_thread(LPVOID param) {
    (void)param;
    int tick = 0;
    for (;;) {
        DWORD pid = find_pid("sonoyuncuclient.exe");
        if (!pid) {
            printf("[scan] oyun yok, 2 sn bekleniyor\n");
            g_knownChunkN = 0;
            g_renderMgrAddr = 0;
            g_watchValid = 0;
            g_verifiedN = 0;
            g_breakCount = 0;
            g_watchEventN = 0;
            g_stoneRevealCnt = 0;
            Sleep(2000);
            continue;
        }
        HANDLE h = OpenProcess(PROCESS_VM_READ | PROCESS_QUERY_INFORMATION, FALSE, pid);
        if (!h) { Sleep(2000); continue; }

        double px, py, pz, yw, pt;
        if (!read_live_camera(h, &px, &py, &pz, &yw, &pt)) {
            discover_render_manager(h);
        }

        MapOut mo;
        int quiet = 0;
        if (tick % 24 != 0 && fast_rescan(h, &mo)) {
            quiet = 1;
        } else {
            pipeline(h, &mo);
        }
        publish(&mo, quiet);
        free(mo.chks); free(mo.ores);
        CloseHandle(h);
        tick++;
        Sleep(100);
    }
    return 0;
}

/* ---------- Hizli kamera/pozisyon yaniti (~0.005 ms) ---------- */
static void compute_pos_only(HANDLE h, char *out) {
    double px = g_refX, py = g_refY, pz = g_refZ, yw = g_yaw, pt = g_pitch;
    if (!read_live_camera(h, &px, &py, &pz, &yw, &pt)) {
        if (fabs(px) < 0.01 && fabs(pz) < 0.01) {
            snprintf(out, NBUF, "{\"ok\":false,\"st\":\"kamera araniyor\"}");
            return;
        }
    }
    snprintf(out, NBUF, "{\"ok\":true,\"p\":[%.6g,%.6g,%.6g,%.6g,%.6g]}", px, py, pz, yw, pt);
}

/* ---------- Tam snapshot uretimi (poz + maden listesi) ---------- */
static void compute_snapshot(HANDLE h, char *out) {
    double px = g_refX, py = g_refY, pz = g_refZ, yw = g_yaw, pt = g_pitch;
    if (!read_live_camera(h, &px, &py, &pz, &yw, &pt)) {
        if (fabs(px) < 0.01 && fabs(pz) < 0.01 && !fallback_pos(&px, &py, &pz)) {
            snprintf(out, NBUF, "{\"ok\":false,\"st\":\"poz yok\"}");
            return;
        }
    }

    if (!InterlockedCompareExchange(&g_cacheReady, 0, 0)) {
        snprintf(out, NBUF, "{\"ok\":false,\"st\":\"ilk tarama suruyor (~1.5 sn)\"}");
        return;
    }

    double cutoff = (double)g_radius * 16.0 + 16.0;
    if (g_range < cutoff) cutoff = g_range;
    double cut2 = cutoff * cutoff;

    char *o = out;
    o += snprintf(o, (size_t)(NBUF - (o - out)),
                  "{\"ok\":true,\"p\":[%.6g,%.6g,%.6g,%.6g,%.6g],\"o\":[",
                  px, py, pz, yw, pt);
    int count = 0, chN = 0, ebsN = 0, totN = 0;
    EnterCriticalSection(&g_cs);
    chN = g_cacheChunks;
    ebsN = g_cacheEbs;
    totN = g_cacheN;
    for (int i = 0; i < g_cacheN && count < MAX_ORES; i++) {
        double ddx = g_cache[i].bx - px, ddz = g_cache[i].bz - pz;
        if (ddx * ddx + ddz * ddz > cut2) continue;
        if (count > 0) *o++ = ',';
        o += snprintf(o, (size_t)(NBUF - (o - out)),
                      "[%d,%d,%d,%d]", g_cache[i].bx, g_cache[i].by, g_cache[i].bz, g_cache[i].id);
        count++;
    }
    LeaveCriticalSection(&g_cs);
    o += snprintf(o, (size_t)(NBUF - (o - out)),
                  "],\"c\":%d,\"d\":[%d,%d,%d]}",
                  count, chN, ebsN, totN);
}

static void compute_diag(char *out) {
    InterlockedExchange(&g_diagWanted, 1);
    for (int w = 0; w < 8; w++) {
        if (InterlockedCompareExchange(&g_diagWanted, 0, 0) == 0) break;
        Sleep(50);
    }

    DiagReport snap;
    EnterCriticalSection(&g_cs);
    snap = g_diag;
    LeaveCriticalSection(&g_cs);

    if (!snap.valid) {
        snprintf(out, NBUF, "{\"ok\":false,\"st\":\"teshis verisi henuz hazir degil (2 sn bekleyin)\"}");
        return;
    }

    char *o = out;
    o += snprintf(o, (size_t)(NBUF - (o - out)),
                  "{\"ok\":true,\"pos\":[%.2f,%.2f,%.2f],\"chunks\":%d,\"sections\":%d,\"ores\":[",
                  snap.px, snap.py, snap.pz, snap.chunks, snap.sections);
    for (int i = 0; i < N_ORE_IDS; i++) {
        if (i > 0) *o++ = ',';
        o += snprintf(o, (size_t)(NBUF - (o - out)),
                      "{\"id\":%d,\"raw\":%d,\"exp\":%d,\"bur\":%d,\"y16raw\":%d,\"y16exp\":%d}",
                      ORE_IDS[i], snap.rawCnt[i], snap.expCnt[i], snap.burCnt[i],
                      snap.lowRawCnt[i], snap.lowExpCnt[i]);
    }
    o += snprintf(o, (size_t)(NBUF - (o - out)), "],\"sec0\":[");
    for (int i = 0; i < snap.sec0TopN; i++) {
        if (i > 0) *o++ = ',';
        o += snprintf(o, (size_t)(NBUF - (o - out)), "[%d,%d]", snap.sec0Id[i], snap.sec0Cnt[i]);
    }
    o += snprintf(o, (size_t)(NBUF - (o - out)), "],\"samples\":[");
    for (int i = 0; i < snap.sampleN; i++) {
        DiagSample *sp = &snap.samples[i];
        if (i > 0) *o++ = ',';
        o += snprintf(o, (size_t)(NBUF - (o - out)),
                      "{\"b\":[%d,%d,%d,%d],\"n\":[%d,%d,%d,%d,%d,%d]}",
                      sp->bx, sp->by, sp->bz, sp->id,
                      sp->n6[0], sp->n6[1], sp->n6[2], sp->n6[3], sp->n6[4], sp->n6[5]);
    }
    o += snprintf(o, (size_t)(NBUF - (o - out)), "],\"watch\":[");
    for (int i = 0; i < snap.eventN; i++) {
        WatchEvent *ev = &snap.events[i];
        if (i > 0) *o++ = ',';
        o += snprintf(o, (size_t)(NBUF - (o - out)),
                      "{\"b\":[%d,%d,%d],\"old\":%d,\"new\":%d,\"bdist\":%.2f,\"pdist\":%.2f}",
                      ev->bx, ev->by, ev->bz, ev->oldId, ev->newId, ev->breakDist, ev->playerDist);
    }
    o += snprintf(o, (size_t)(NBUF - (o - out)),
                  "],\"verified\":%d,\"stone\":{\"cnt\":%d,\"maxDist\":%.2f,\"d\":[%d,%d,%d]}}",
                  snap.verifiedN, snap.stoneRevealCnt, snap.stoneMaxDist,
                  snap.stoneMaxD[0], snap.stoneMaxD[1], snap.stoneMaxD[2]);
}

/* ---------- TCP sunucu (coklu client destekli) ---------- */
static DWORD WINAPI client_thread(LPVOID param) {
    SOCKET s = (SOCKET)(ULONG_PTR)param;
    char *buf = (char *)malloc(NBUF);
    if (!buf) { closesocket(s); return 0; }
    char line[256];
    printf("[baglanti] client baglandi (sock=%llu)\n", (unsigned long long)s);

    DWORD currentPid = 0;
    HANDLE hProc = NULL;

    for (;;) {
        size_t n = 0;
        char ch;
        while (n < sizeof(line) - 1) {
            int r = recv(s, &ch, 1, 0);
            if (r <= 0) goto conn_end;
            if (ch == '\n') break;
            if (ch != '\r') line[n++] = ch;
        }
        line[n] = 0;
        if (strncmp(line, "radius ", 7) == 0) {
            int v = atoi(line + 7);
            if (v >= 1 && v <= 12) g_radius = v;
        } else if (strncmp(line, "range ", 6) == 0) {
            double v = atof(line + 6);
            if (v >= 32 && v <= 1024) g_range = v;
        }
        int fx = 0, fy = 0, fz = 0;
        if (sscanf(line, "find %d %d %d", &fx, &fy, &fz) == 3) {
            int fid = -1;
            EnterCriticalSection(&g_cs);
            for (int fi = 0; fi < g_cacheN; fi++)
                if (g_cache[fi].bx == fx && g_cache[fi].by == fy && g_cache[fi].bz == fz) {
                    fid = g_cache[fi].id;
                    break;
                }
            LeaveCriticalSection(&g_cs);
            snprintf(buf, NBUF, "{\"ok\":true,\"find\":[%d,%d,%d,%d]}", fx, fy, fz, fid);
            send(s, buf, (int)strlen(buf), 0);
            send(s, "\n", 1, 0);
            continue;
        }

        if (!hProc) {
            currentPid = find_pid("sonoyuncuclient.exe");
            if (currentPid) {
                hProc = OpenProcess(PROCESS_VM_READ | PROCESS_QUERY_INFORMATION, FALSE, currentPid);
            }
        }
        if (!hProc) {
            const char *err = "{\"ok\":false,\"st\":\"oyun bulunamadi\"}";
            send(s, err, (int)strlen(err), 0);
            send(s, "\n", 1, 0);
            continue;
        }

        if (strcmp(line, "pos") == 0) {
            compute_pos_only(hProc, buf);
        } else if (strcmp(line, "diag") == 0) {
            compute_diag(buf);
        } else {
            compute_snapshot(hProc, buf);
        }

        int len = (int)strlen(buf);
        int sent = 0;
        while (sent < len) {
            int w = send(s, buf + sent, len - sent > 65536 ? 65536 : len - sent, 0);
            if (w <= 0) break;
            sent += w;
        }
        send(s, "\n", 1, 0);
    }
conn_end:;
    if (hProc) CloseHandle(hProc);
    printf("[baglanti] client ayrildi (sock=%llu)\n", (unsigned long long)s);
    free(buf);
    closesocket(s);
    return 0;
}

int main(void) {
    setvbuf(stdout, NULL, _IONBF, 0);
    printf("== mcoscan-server v5 (port 24680) ==\n");
    InitializeCriticalSection(&g_posCs);
    {
        double tx, ty, tz;
        if (fallback_pos(&tx, &ty, &tz)) {
            g_refX = tx; g_refY = ty; g_refZ = tz;
        }
    }
    InitializeCriticalSection(&g_cs);

    WSADATA wsa;
    if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0) { printf("WSA hata\n"); return 1; }

    CreateThread(NULL, 0, scanner_thread, NULL, 0, NULL);

    SOCKET ls = socket(AF_INET, SOCK_STREAM, 0);
    if (ls == INVALID_SOCKET) return 1;
    BOOL ru = TRUE;
    setsockopt(ls, SOL_SOCKET, SO_REUSEADDR, (char *)&ru, sizeof(ru));
    struct sockaddr_in sa;
    memset(&sa, 0, sizeof(sa));
    sa.sin_family = AF_INET;
    sa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    sa.sin_port = htons(24680);
    if (bind(ls, (struct sockaddr *)&sa, sizeof(sa)) != 0) {
        printf("bind hatasi (24680 dolu? eski server yasiyor mu?)\n");
        return 1;
    }
    listen(ls, 8);
    printf("dinliyor: 127.0.0.1:24680\n");

    for (;;) {
        SOCKET s = accept(ls, NULL, NULL);
        if (s == INVALID_SOCKET) continue;
        HANDLE th = CreateThread(NULL, 0, client_thread, (LPVOID)(ULONG_PTR)s, 0, NULL);
        if (th) CloseHandle(th);
    }
}
