// Network link from a Mac to an Android device over USB tethering (RNDIS), which macOS has no driver for.
//   usb-link test <tablet-ip> <mac-ip>   check the cable from user space, no root needed
//   usb-link run  <tablet-ip> <mac-ip>   root: join the cable to a virtual interface (feth) until ctrl-c
// Only the tablet's own subnet is routed here: the default route and DNS are never touched.
#include <CoreFoundation/CoreFoundation.h>
#include <IOKit/IOCFPlugIn.h>
#include <IOKit/IOKitLib.h>
#include <IOKit/usb/IOUSBLib.h>
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <net/bpf.h>
#include <net/if.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define IF_MAC "feth71"  // the one macOS uses
#define IF_USB "feth72"  // its other end, read and written here
#define HDR 44
#define XFER 16384
#define FRAME_MAX 1514

typedef IOUSBInterfaceInterface300 **Iface;
static Iface ctl, dat;
static UInt8 pipeIn, pipeOut;
static UInt16 outMax = 512;
static uint8_t hostMac[6];
static volatile sig_atomic_t quit;
static int bpf = -1;
static volatile uint64_t toTablet, toMac, lost;

static double nowMs(void) { return clock_gettime_nsec_np(CLOCK_UPTIME_RAW) / 1e6; }
static void put32(uint8_t *p, uint32_t v) { memcpy(p, &v, 4); }
static uint32_t get32(const uint8_t *p) { uint32_t v; memcpy(&v, p, 4); return v; }

// usb

static long prop(io_service_t s, CFStringRef k) {
    long v = -1;
    CFTypeRef r = IORegistryEntryCreateCFProperty(s, k, NULL, 0);
    if (r) {
        if (CFGetTypeID(r) == CFNumberGetTypeID()) CFNumberGetValue(r, kCFNumberLongType, &v);
        CFRelease(r);
    }
    return v;
}

static Iface openIface(io_service_t s) {
    IOCFPlugInInterface **plug = NULL;
    SInt32 score;
    Iface i = NULL;
    if (IOCreatePlugInInterfaceForService(s, kIOUSBInterfaceUserClientTypeID, kIOCFPlugInInterfaceID, &plug, &score) || !plug) return NULL;
    (*plug)->QueryInterface(plug, CFUUIDGetUUIDBytes(kIOUSBInterfaceInterfaceID300), (LPVOID *)&i);
    IODestroyPlugInInterface(plug);
    if (!i) return NULL;
    IOReturn e = (*i)->USBInterfaceOpen(i);
    if (e) {
        fprintf(stderr, "Cannot open the USB interface: 0x%x%s\n", e, e == kIOReturnExclusiveAccess ? " (already in use, is usb-link running?)" : "");
        (*i)->Release(i);
        return NULL;
    }
    return i;
}

static int findUsb(void) {
    io_iterator_t it;
    io_service_t s;
    long loc = -1;
    // control first, then the data interface of the same device
    for (int pass = 0; pass < 2; pass++) {
        if (IOServiceGetMatchingServices(kIOMainPortDefault, IOServiceMatching("IOUSBHostInterface"), &it)) return 0;
        while ((s = IOIteratorNext(it))) {
            long c = prop(s, CFSTR("bInterfaceClass")), sc = prop(s, CFSTR("bInterfaceSubClass"));
            long p = prop(s, CFSTR("bInterfaceProtocol")), l = prop(s, CFSTR("locationID"));
            if (pass == 0 && !ctl && ((c == 224 && sc == 1 && p == 3) || (c == 2 && sc == 2 && p == 255))) {
                ctl = openIface(s);
                loc = l;
            } else if (pass == 1 && !dat && c == 10 && l == loc) dat = openIface(s);
            IOObjectRelease(s);
        }
        IOObjectRelease(it);
        if (!ctl) return 0;
    }
    if (!dat) return 0;
    UInt8 n = 0;
    (*dat)->GetNumEndpoints(dat, &n);
    for (UInt8 i = 1; i <= n; i++) {
        UInt8 dir, num, type, interval;
        UInt16 max;
        if ((*dat)->GetPipeProperties(dat, i, &dir, &num, &type, &max, &interval) || type != kUSBBulk) continue;
        if (dir == kUSBIn) pipeIn = i;
        else { pipeOut = i; outMax = max; }
    }
    return pipeIn && pipeOut;
}

// rndis

static int command(uint8_t *m, uint32_t len, uint8_t *reply, uint32_t cap) {
    static uint32_t id;
    uint32_t want = get32(m) | 0x80000000;
    put32(m + 4, len);
    put32(m + 8, ++id);
    IOUSBDevRequestTO r = { .bmRequestType = 0x21, .bRequest = 0, .wLength = len, .pData = m, .noDataTimeout = 1000, .completionTimeout = 1000 };
    IOReturn e = (*ctl)->ControlRequestTO(ctl, 0, &r);
    if (e) { fprintf(stderr, "RNDIS send failed: 0x%x\n", e); return 0; }
    for (int i = 0; i < 100; i++) {
        memset(reply, 0, cap);
        IOUSBDevRequestTO g = { .bmRequestType = 0xA1, .bRequest = 1, .wLength = cap, .pData = reply, .noDataTimeout = 1000, .completionTimeout = 1000 };
        if (!(*ctl)->ControlRequestTO(ctl, 0, &g) && g.wLenDone >= 16 && get32(reply) == want && get32(reply + 8) == id) {
            if (get32(reply + 12) == 0) return 1;
            fprintf(stderr, "RNDIS refused: 0x%x\n", get32(reply + 12));
            return 0;
        }
        usleep(10000);
    }
    fprintf(stderr, "No RNDIS answer\n");
    return 0;
}

static int startRndis(void) {
    uint8_t m[64] = {0}, r[1025];
    put32(m, 2); put32(m + 12, 1); put32(m + 20, XFER);
    if (!command(m, 24, r, sizeof r)) return 0;
    memset(m, 0, sizeof m);
    put32(m, 4); put32(m + 12, 0x01010101); put32(m + 20, 20);  // our own mac address
    if (!command(m, 28, r, sizeof r)) return 0;
    uint32_t len = get32(r + 16), off = get32(r + 20);
    if (len < 6 || off > sizeof r - 14) return 0;
    memcpy(hostMac, r + 8 + off, 6);
    memset(m, 0, sizeof m);
    put32(m, 5); put32(m + 12, 0x0001010E); put32(m + 16, 4); put32(m + 20, 20);  // directed, multicast, broadcast
    put32(m + 28, 0x0F);
    return command(m, 32, r, sizeof r);
}

static IOReturn sendFrame(const uint8_t *f, uint32_t n) {
    uint8_t b[HDR + FRAME_MAX + 8] = {0};
    if (n > FRAME_MAX) return kIOReturnBadArgument;
    uint32_t len = HDR + n;
    if (len % outMax == 0) len++;  // a full last packet would need an empty one after it
    put32(b, 1); put32(b + 4, len); put32(b + 8, 36); put32(b + 12, n);
    memcpy(b + HDR, f, n);
    return (*dat)->WritePipeTO(dat, pipeOut, b, len, 1000, 1000);
}

// blocks for one transfer, which may hold several frames
static IOReturn receive(void (*each)(const uint8_t *, uint32_t)) {
    static uint8_t b[XFER];
    UInt32 n = sizeof b;
    IOReturn e = (*dat)->ReadPipe(dat, pipeIn, b, &n);
    if (e) return e;
    for (uint32_t p = 0; p + HDR <= n;) {
        uint32_t len = get32(b + p + 4), off = get32(b + p + 8), size = get32(b + p + 12);
        if (get32(b + p) != 1 || len < HDR || len > n - p || off > len - 8 || size > len - 8 - off) break;
        if (size >= 14) each(b + p + 8 + off, size);
        p += len;
    }
    return 0;
}

// test

static uint8_t peerMac[6];
static uint32_t ipTablet, ipMac;
static volatile int havePeer;
#define PINGS 3000
static double sent[PINGS], back[PINGS];

static uint16_t sum(const uint8_t *p, int n) {
    uint32_t s = 0;
    for (int i = 0; i + 1 < n; i += 2) s += p[i] << 8 | p[i + 1];
    if (n & 1) s += p[n - 1] << 8;
    while (s >> 16) s = (s & 0xFFFF) + (s >> 16);
    return htons((uint16_t)~s);
}

static void sendArp(int op, const uint8_t *to) {
    uint8_t f[60] = {0};
    memset(f, 0xFF, 6);
    if (op == 2) memcpy(f, to, 6);
    memcpy(f + 6, hostMac, 6);
    memcpy(f + 12, "\x08\x06\x00\x01\x08\x00\x06\x04\x00", 9);
    f[21] = op;
    memcpy(f + 22, hostMac, 6); memcpy(f + 28, &ipMac, 4);
    if (op == 2) memcpy(f + 32, to, 6);
    memcpy(f + 38, &ipTablet, 4);
    sendFrame(f, sizeof f);
}

static void onTest(const uint8_t *f, uint32_t n) {
    if (f[12] == 8 && f[13] == 6 && n >= 42) {
        if (!memcmp(f + 28, &ipTablet, 4)) { memcpy(peerMac, f + 22, 6); havePeer = 1; }
        if (f[21] == 1 && !memcmp(f + 38, &ipMac, 4)) sendArp(2, f + 22);
    } else if (f[12] == 8 && f[13] == 0 && n >= 42 && f[23] == 1 && f[34] == 0 && f[38] == 0x75 && f[39] == 0x6c) {
        int q = f[40] << 8 | f[41];
        if (q < PINGS && !back[q]) back[q] = nowMs();
    }
}

static void *testReader(void *_) {
    while (!receive(onTest)) {}
    return NULL;
}

static void ping(int q, int size) {
    uint8_t f[FRAME_MAX] = {0};
    memcpy(f, peerMac, 6); memcpy(f + 6, hostMac, 6); f[12] = 8;
    uint8_t *ip = f + 14, *ic = f + 34;
    ip[0] = 0x45; ip[2] = (size + 28) >> 8; ip[3] = (size + 28) & 0xFF; ip[4] = q >> 8; ip[5] = q; ip[8] = 64; ip[9] = 1;
    memcpy(ip + 12, &ipMac, 4); memcpy(ip + 16, &ipTablet, 4);
    uint16_t c = sum(ip, 20); memcpy(ip + 10, &c, 2);
    ic[0] = 8; ic[4] = 0x75; ic[5] = 0x6c; ic[6] = q >> 8; ic[7] = q;
    c = sum(ic, 8 + size); memcpy(ic + 2, &c, 2);
    sent[q] = nowMs();
    sendFrame(f, 42 + size);
}

static int cmp(const void *a, const void *b) { double x = *(double *)a, y = *(double *)b; return (x > y) - (x < y); }

static void report(const char *name, int from, int to) {
    static double d[PINGS];
    int n = 0, slow = 0;
    for (int i = from; i < to; i++) if (back[i]) { d[n] = back[i] - sent[i]; slow += d[n++] > 25; }
    qsort(d, n, sizeof *d, cmp);
    if (n) printf("%-22s %d of %d answered, typical %.1f ms, p95 %.1f, slowest %.1f, over 25 ms: %d\n", name, n, to - from, d[n / 2], d[n * 95 / 100], d[n - 1], slow);
    else printf("%-22s no answers\n", name);
}

static int test(void) {
    pthread_t t;
    pthread_create(&t, NULL, testReader, NULL);
    for (int i = 0; i < 20 && !havePeer; i++) { sendArp(1, NULL); usleep(200000); }
    if (!havePeer) { fprintf(stderr, "The tablet does not answer on the cable\n"); return 1; }
    for (int i = 0; i < 250; i++) { ping(i, 56); usleep(80000); }
    // about 12 Mbit/s each way, more than a mirroring stream
    for (int i = 250; i < PINGS; i++) { ping(i, 1400); usleep(700); }
    usleep(500000);
    report("light, 20 s", 0, 250);
    report("loaded", 250, PINGS);
    double last = 0;
    for (int i = 250; i < PINGS; i++) if (back[i] > last) last = back[i];
    if (last) printf("load was %.0f Mbit/s each way\n", (PINGS - 250) * 1442 * 8 / 1e3 / (last - sent[250]));
    return 0;
}

// run

static int sh(const char *const a[]) {
    pid_t p = fork();
    if (!p) { execv(a[0], (char *const *)a); _exit(127); }
    int st = 1;
    waitpid(p, &st, 0);
    return st == 0;
}
#define IFCONFIG(...) sh((const char *const[]){ "/sbin/ifconfig", __VA_ARGS__, NULL })

static void onRun(const uint8_t *f, uint32_t n) {
    if (n <= FRAME_MAX && write(bpf, f, n) == n) toMac++;
    else lost++;
}

static void *usbReader(void *_) {
    IOReturn e;
    while (!quit && !(e = receive(onRun))) {}
    if (!quit) fprintf(stderr, "The USB link ended (0x%x)\n", e);
    quit = 1;
    return NULL;
}

static void onSignal(int s) { quit = 1; }

static int openBpf(void) {
    char path[16];
    for (int i = 0; i < 256 && bpf < 0; i++) {
        snprintf(path, sizeof path, "/dev/bpf%d", i);
        bpf = open(path, O_RDWR);
        if (bpf < 0 && errno != EBUSY) break;
    }
    if (bpf < 0) { perror("bpf"); return 0; }
    u_int size = 1 << 18, on = 1, off = 0;
    struct timeval tv = { 0, 250000 };
    struct ifreq ifr = {0};
    strlcpy(ifr.ifr_name, IF_USB, sizeof ifr.ifr_name);
    if (ioctl(bpf, BIOCSBLEN, &size) || ioctl(bpf, BIOCSETIF, &ifr) || ioctl(bpf, BIOCIMMEDIATE, &on) || ioctl(bpf, BIOCSHDRCMPLT, &on)
        || ioctl(bpf, BIOCSSEESENT, &off) || ioctl(bpf, BIOCSRTIMEOUT, &tv)) { perror("bpf setup"); return 0; }
    return size;
}

static int run(const char *mac) {
    if (geteuid()) { fprintf(stderr, "run needs sudo\n"); return 1; }
    if (if_nametoindex(IF_MAC) || if_nametoindex(IF_USB)) {
        fprintf(stderr, "%s or %s already exists. If usb-link is not running, remove them with: sudo ifconfig %s destroy; sudo ifconfig %s destroy\n", IF_MAC, IF_USB, IF_MAC, IF_USB);
        return 1;
    }
    struct sigaction sa = { .sa_handler = onSignal };
    sigaction(SIGINT, &sa, NULL); sigaction(SIGTERM, &sa, NULL); sigaction(SIGHUP, &sa, NULL);
    char ether[18];
    snprintf(ether, sizeof ether, "%02x:%02x:%02x:%02x:%02x:%02x", hostMac[0], hostMac[1], hostMac[2], hostMac[3], hostMac[4], hostMac[5]);
    int ok = IFCONFIG(IF_MAC, "create") && IFCONFIG(IF_USB, "create") && IFCONFIG(IF_MAC, "lladdr", ether)
        && IFCONFIG(IF_MAC, "peer", IF_USB) && IFCONFIG(IF_USB, "up") && IFCONFIG(IF_MAC, "inet", mac, "netmask", "255.255.255.0", "up");
    int size = ok ? openBpf() : 0;
    if (size) {
        pthread_t t;
        pthread_create(&t, NULL, usbReader, NULL);
        printf("USB link is up: this Mac is %s. Keep this window open, ctrl-c to stop.\n", mac);
        fflush(stdout);
        uint8_t *b = malloc(size);
        double next = nowMs() + 30000;
        while (!quit) {
            ssize_t n = read(bpf, b, size);
            if (n < 0 && errno != EINTR && errno != EAGAIN) { perror("read"); break; }
            for (uint8_t *p = b; n > 0 && p < b + n;) {
                struct bpf_hdr *h = (struct bpf_hdr *)p;
                IOReturn e = h->bh_caplen == h->bh_datalen ? sendFrame(p + h->bh_hdrlen, h->bh_caplen) : kIOReturnBadArgument;
                if (!e) toTablet++;
                else {
                    lost++;
                    if (e == kIOReturnNoDevice || e == kIOReturnNotResponding || e == kIOReturnAborted) quit = 1;
                    else if (e != kIOReturnBadArgument) (*dat)->ClearPipeStallBothEnds(dat, pipeOut);
                }
                p += BPF_WORDALIGN(h->bh_hdrlen + h->bh_caplen);
            }
            if (nowMs() > next) {
                next += 30000;
                printf("packets: %llu to tablet, %llu to Mac, %llu lost\n", toTablet, toMac, lost);
                fflush(stdout);
            }
        }
    } else fprintf(stderr, "Could not set up the network interface\n");
    if (if_nametoindex(IF_MAC)) IFCONFIG(IF_MAC, "destroy");
    if (if_nametoindex(IF_USB)) IFCONFIG(IF_USB, "destroy");
    printf("USB link closed\n");
    return !size;
}

int main(int c, char **v) {
    int isRun = c == 4 && !strcmp(v[1], "run");
    if (c != 4 || (!isRun && strcmp(v[1], "test")) || inet_pton(AF_INET, v[2], &ipTablet) != 1 || inet_pton(AF_INET, v[3], &ipMac) != 1) {
        fprintf(stderr, "usage: usb-link test|run <tablet-ip> <mac-ip>\n");
        return 2;
    }
    if (!findUsb()) { fprintf(stderr, "No tablet with USB tethering found\n"); return 1; }
    if (!startRndis()) return 1;
    return isRun ? run(v[3]) : test();
}
