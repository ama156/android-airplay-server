#include "crash_handler.h"

#include <dlfcn.h>
#include <signal.h>
#include <stdint.h>
#include <string.h>
#include <sys/prctl.h>
#include <unistd.h>
#include <unwind.h>

/* only async-signal-safe calls below, apart from dladdr and the unwinder, which every crash
 * reporter relies on here: the process is lost anyway, and a second fault is not caught again */

static const int kSignals[] = {SIGSEGV, SIGABRT, SIGBUS, SIGILL, SIGFPE};
static struct sigaction sOld[NSIG];
static int sFd = -1;
static volatile sig_atomic_t sEntered = 0;

static void _put(const char *s) {
    if (s) (void)!write(sFd, s, strlen(s));
}

static void _putNum(uintptr_t v, unsigned base) {
    char buf[24];
    char *p = buf + sizeof(buf);
    *--p = 0;
    do {
        *--p = "0123456789abcdef"[v % base];
        v /= base;
    } while (v);
    _put(p);
}

struct Walk { int depth; };

static _Unwind_Reason_Code _frame(struct _Unwind_Context *uc, void *arg) {
    Walk *w = static_cast<Walk *>(arg);
    uintptr_t pc = _Unwind_GetIP(uc);
    if (!pc) return _URC_NO_REASON;
    _put("  #"); _putNum(w->depth, 10); _put(" ");
    Dl_info info;
    if (dladdr(reinterpret_cast<void *>(pc), &info) && info.dli_fname) {
        const char *slash = strrchr(info.dli_fname, '/');
        _put(slash ? slash + 1 : info.dli_fname);
        _put("+0x"); _putNum(pc - reinterpret_cast<uintptr_t>(info.dli_fbase), 16);
        if (info.dli_sname) { _put(" "); _put(info.dli_sname); }
    } else {
        _put("0x"); _putNum(pc, 16);
    }
    _put("\n");
    return ++w->depth < 40 ? _URC_NO_REASON : _URC_END_OF_STACK;
}

static void _handler(int sig, siginfo_t *si, void *) {
    /* the faulting instruction runs again after returning, and then reaches the old handler */
    sigaction(sig, &sOld[sig], nullptr);
    if (!sEntered) {
        sEntered = 1;
        char name[17] = {0};
        prctl(PR_GET_NAME, name);
        _put("signal "); _putNum(sig, 10);
        _put(sig == SIGSEGV ? " (SIGSEGV)" : sig == SIGABRT ? " (SIGABRT)" : sig == SIGBUS ? " (SIGBUS)" : "");
        _put(" in thread \""); _put(name); _put("\"");
        if (si && sig != SIGABRT) { _put(", address 0x"); _putNum(reinterpret_cast<uintptr_t>(si->si_addr), 16); }
        _put("\n");
        Walk w = {0};
        _Unwind_Backtrace(_frame, &w);
        fsync(sFd);
    }
    /* sent by a call (abort, kill), so nothing would run again */
    if (sig == SIGABRT || (si && si->si_code <= 0)) raise(sig);
}

void crash_handler_install(int fd) {
    if (fd < 0 || sFd >= 0) return;
    sFd = fd;
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = _handler;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
    sigemptyset(&sa.sa_mask);
    for (int sig : kSignals) sigaction(sig, &sa, &sOld[sig]);
}
