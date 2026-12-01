// SubLab: penangkap crash native. Hanya memakai operasi yang aman di dalam signal handler
// (open/write/close, format angka manual). dladdr dan _Unwind_Backtrace dipakai "best effort"
// seperti kebanyakan crash reporter NDK.
#include "sublab_crash.h"

#include <dlfcn.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>
#include <unwind.h>

#include <atomic>

namespace sublab {
namespace {

constexpr size_t kBuf = 20480;
constexpr size_t kRing = 6144;
constexpr int kMaxFrames = 32;

char g_path[512] = {0};
char g_crumb[200] = {0};
char g_ring[kRing];
std::atomic<size_t> g_rpos{0};
std::atomic<bool> g_inHandler{false};
struct sigaction g_old[32];
const int kSigs[] = {SIGSEGV, SIGILL, SIGABRT, SIGBUS, SIGFPE};

char g_out[kBuf];
size_t g_on = 0;

void putS(const char* s) {
    while (s && *s && g_on < kBuf - 1) g_out[g_on++] = *s++;
}

void putD(long long v) {
    char t[24];
    int n = 0;
    unsigned long long u = v < 0 ? 0ull - (unsigned long long)v : (unsigned long long)v;
    do { t[n++] = (char)('0' + u % 10); u /= 10; } while (u);
    if (v < 0) putS("-");
    while (n) { if (g_on < kBuf - 1) g_out[g_on++] = t[--n]; else --n; }
}

void putX(unsigned long long v) {
    char t[20];
    int n = 0;
    do { t[n++] = "0123456789abcdef"[v & 15]; v >>= 4; } while (v);
    putS("0x");
    while (n) { if (g_on < kBuf - 1) g_out[g_on++] = t[--n]; else --n; }
}

// alamat -> "libnama.so+0xOFFSET" bila dikenali
void putAddr(uintptr_t a) {
    putX(a);
    Dl_info di;
    if (a && dladdr(reinterpret_cast<void*>(a), &di) && di.dli_fname) {
        const char* b = strrchr(di.dli_fname, '/');
        b = b ? b + 1 : di.dli_fname;
        putS("  ");
        putS(b);
        putS("+");
        putX(a - reinterpret_cast<uintptr_t>(di.dli_fbase));
        if (di.dli_sname) { putS("  ("); putS(di.dli_sname); putS(")"); }
    }
}

const char* sigName(int s) {
    switch (s) {
        case SIGSEGV: return "SIGSEGV";
        case SIGILL: return "SIGILL";
        case SIGABRT: return "SIGABRT";
        case SIGBUS: return "SIGBUS";
        case SIGFPE: return "SIGFPE";
        default: return "?";
    }
}

struct Frames {
    uintptr_t pc[kMaxFrames];
    int n;
};

_Unwind_Reason_Code unwindCb(struct _Unwind_Context* c, void* arg) {
    Frames* f = static_cast<Frames*>(arg);
    uintptr_t ip = _Unwind_GetIP(c);
    if (ip && f->n < kMaxFrames) f->pc[f->n++] = ip;
    return f->n >= kMaxFrames ? _URC_END_OF_STACK : _URC_NO_REASON;
}

void handler(int sig, siginfo_t* si, void* uc) {
    if (!g_inHandler.exchange(true)) {
        g_on = 0;
        uintptr_t pc = 0, lr = 0, sp = 0;
#if defined(__aarch64__)
        if (uc) {
            ucontext_t* c = static_cast<ucontext_t*>(uc);
            pc = (uintptr_t)c->uc_mcontext.pc;
            lr = (uintptr_t)c->uc_mcontext.regs[30];
            sp = (uintptr_t)c->uc_mcontext.sp;
        }
#elif defined(__x86_64__)
        if (uc) {
            ucontext_t* c = static_cast<ucontext_t*>(uc);
            pc = (uintptr_t)c->uc_mcontext.gregs[REG_RIP];
            sp = (uintptr_t)c->uc_mcontext.gregs[REG_RSP];
        }
#endif
        putS("SIGNAL="); putD(sig); putS(" "); putS(sigName(sig)); putS("\n");
        putS("CODE="); putD(si ? si->si_code : 0); putS("\n");
        putS("FAULT_ADDR="); putX(si ? (uintptr_t)si->si_addr : 0); putS("\n");
        putS("TIME_EPOCH="); putD((long long)time(nullptr)); putS("\n");
        putS("TID="); putD((long long)syscall(SYS_gettid)); putS("\n");
        putS("PHASE="); putS(g_crumb); putS("\n");
        putS("PC="); putAddr(pc); putS("\n");
        putS("LR="); putAddr(lr); putS("\n");
        putS("SP="); putX(sp); putS("\n");
        if (sig == SIGSEGV && sp && si) {
            uintptr_t fa = (uintptr_t)si->si_addr;
            uintptr_t d = fa > sp ? fa - sp : sp - fa;
            if (d < 65536) putS("NEAR_SP=1 (kemungkinan stack overflow)\n");
        }
#if defined(__aarch64__)
        if (sig == SIGILL && pc) {
            uint32_t w = *reinterpret_cast<volatile uint32_t*>(pc);
            putS("INSN="); putX(w); putS("  (instruksi yang ditolak CPU)\n");
        }
#endif
        Frames f;
        f.n = 0;
        _Unwind_Backtrace(unwindCb, &f);
        putS("BACKTRACE:\n");
        for (int i = 0; i < f.n; i++) {
            putS("  #"); putD(i); putS(" "); putAddr(f.pc[i]); putS("\n");
        }
        putS("LOG_TERAKHIR:\n");
        size_t p = g_rpos.load();
        size_t start = p > kRing ? p - kRing : 0;
        for (size_t i = start; i < p && g_on < kBuf - 1; i++) g_out[g_on++] = g_ring[i % kRing];
        putS("\n");

        int fd = open(g_path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
        if (fd >= 0) {
            size_t off = 0;
            while (off < g_on) {
                ssize_t w = write(fd, g_out + off, g_on - off);
                if (w <= 0) break;
                off += (size_t)w;
            }
            close(fd);
        }
    }

    // Kembalikan handler lama lalu biarkan sinyal diproses sistem (tombstone dsb).
    if (sig > 0 && sig < 32) sigaction(sig, &g_old[sig], nullptr);
    else signal(sig, SIG_DFL);
    // Sinyal kiriman proses (mis. abort()) perlu dikirim ulang; fault sinkron terulang sendiri.
    if (si && si->si_code <= 0) {
        syscall(SYS_tgkill, getpid(), (pid_t)syscall(SYS_gettid), sig);
    }
}

}  // namespace

void crashInstall(const char* path) {
    static bool done = false;
    if (path) {
        strncpy(g_path, path, sizeof(g_path) - 1);
        g_path[sizeof(g_path) - 1] = 0;
    }
    if (done) return;
    done = true;
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sigemptyset(&sa.sa_mask);
    sa.sa_sigaction = handler;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
    for (int s : kSigs) sigaction(s, &sa, &g_old[s]);
}

void crashCrumb(const char* text) {
    if (!text) return;
    strncpy(g_crumb, text, sizeof(g_crumb) - 1);
    g_crumb[sizeof(g_crumb) - 1] = 0;
}

void crashRingAppend(const char* text, size_t n) {
    if (!text || n == 0) return;
    size_t p = g_rpos.fetch_add(n);
    for (size_t i = 0; i < n; i++) g_ring[(p + i) % kRing] = text[i];
}

void crashEnsureAltStack() {
    static thread_local bool done = false;
    if (done) return;
    done = true;
    stack_t cur;
    if (sigaltstack(nullptr, &cur) == 0 && !(cur.ss_flags & SS_DISABLE) && cur.ss_sp) return;  // sudah ada (ART)
    stack_t ss;
    ss.ss_size = 64 * 1024;
    ss.ss_sp = malloc(ss.ss_size);
    ss.ss_flags = 0;
    if (ss.ss_sp) sigaltstack(&ss, nullptr);
}

}  // namespace sublab
