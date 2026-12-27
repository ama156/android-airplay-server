/* what happens to the server and the mirror stream when the network or the sender misbehaves:
 * real sockets on localhost, with clock, decryption and plists stubbed out */
#include "raop_rtp_mirror.c"
#include "httpd.h"
#include <signal.h>
#include <sys/resource.h>

#define CHECK(c) do { if (!(c)) { printf("FAIL line %d: %s\n", __LINE__, #c); exit(1); } } while (0)

/* --- stubs --- */
struct mirror_buffer_s { int unused; };
mirror_buffer_t *mirror_buffer_init(logger_t *l, const unsigned char *k) { return calloc(1, sizeof(mirror_buffer_t)); }
void mirror_buffer_init_aes(mirror_buffer_t *b, const uint64_t *id) {}
void mirror_buffer_decrypt(mirror_buffer_t *b, unsigned char *in, unsigned char *out, int len) { memcpy(out, in, len); }
void mirror_buffer_destroy(mirror_buffer_t *b) { free(b); }
uint64_t raop_ntp_timestamp_to_nano_seconds(uint64_t t, bool e) { return t; }
uint64_t raop_ntp_get_local_time(void) { return 1; }
uint64_t raop_ntp_convert_remote_time(raop_ntp_t *n, uint64_t t) { return t; }
void raop_ntp_set_video_arrival_offset(raop_ntp_t *n, const uint64_t *o) {}
static int plists;
plist_err_t plist_from_bin(const char *d, uint32_t len, plist_t *p) { plists++; *p = &plists; return 0; }
void plist_free(plist_t p) { if (p) plists--; }
plist_err_t plist_to_xml(plist_t p, char **x, uint32_t *l) { return 0; }

static volatile int frames, resets, sessions;
static void on_frame(void *c, raop_ntp_t *n, video_decode_struct *d) { frames++; }
static void on_reset(void *c, int why) { resets++; }
static void on_running(void *c, bool on) { sessions += on; }
static void on_size(void *c, float *a, float *b, float *w, float *h) {}
static int on_codec(void *c, video_codec_t v) { return 0; }
static void on_pause(void *c) {}

static int dial(int port) {
    struct sockaddr_in a = { .sin_family = AF_INET, .sin_port = htons(port) };
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    CHECK(connect(fd, (struct sockaddr *) &a, sizeof(a)) == 0);
    return fd;
}
static void rst(int fd) {
    struct linger l = { 1, 0 };
    setsockopt(fd, SOL_SOCKET, SO_LINGER, &l, sizeof(l));
    close(fd);
}
static void nap(int ms) { usleep(ms * 1000); }
#define WAIT(c) do { for (int w = 0; w < 300 && !(c); w++) nap(10); CHECK(c); } while (0)

static void packet(int fd, int type, int claimed, const void *body, int len) {
    unsigned char h[128] = {0};
    memcpy(h, &claimed, 4);
    h[4] = type;
    CHECK(write(fd, h, 128) == 128);
    if (len) CHECK(write(fd, body, len) == len);
}
static const unsigned char frame[] = { 0, 0, 0, 2, 0x65, 0x11 };

static raop_rtp_mirror_t *mirror_new(logger_t *log) {
    raop_callbacks_t cb = { .video_process = on_frame, .conn_reset = on_reset, .mirror_video_running = on_running,
        .video_report_size = on_size, .video_set_codec = on_codec, .video_pause = on_pause, .video_resume = on_pause };
    raop_rtp_mirror_t *m = raop_rtp_mirror_init(log, &cb, NULL, "127.0.0.1", 4, NULL);
    CHECK(m);
    return m;
}
static int mirror_go(raop_rtp_mirror_t *m) {
    unsigned short port = 0;
    int before = sessions;
    raop_rtp_mirror_start(m, &port, 0);
    CHECK(sessions == before + 1);
    int fd = dial(port);
    int seen = frames;
    packet(fd, 0, sizeof(frame), frame, sizeof(frame));
    WAIT(frames == seen + 1);
    return fd;
}

static void test_mirror(logger_t *log) {
    raop_rtp_mirror_t *m = mirror_new(log);
    /* half a frame, then the network goes */
    int fd = mirror_go(m);
    packet(fd, 0, 1000, frame, sizeof(frame));
    nap(30);
    rst(fd);
    WAIT(resets == 1);
    raop_rtp_mirror_stop(m);
    close(mirror_go(m));
    raop_rtp_mirror_stop(m);
    puts("PASS mirroring starts again after the stream broke");

    fd = mirror_go(m);
    packet(fd, 0, -5, NULL, 0);
    WAIT(resets == 2);
    raop_rtp_mirror_stop(m);
    close(fd);
    puts("PASS impossible payload size ends the stream, not the process");

    /* sizes inside point past the end, also after valid headers that were not used yet */
    fd = mirror_go(m);
    unsigned char good[] = { 1, 0x64, 0, 0x28, 0xff, 0xe1, 0, 2, 0x67, 1, 1, 0, 1, 0x68 };
    unsigned char bad[] = { 1, 0x64, 0, 0x28, 0xff, 0xe1, 0x7f, 0xff, 0x67, 1, 1, 0, 1, 0x68 };
    unsigned char hevc[0x7a] = {0};
    memcpy(hevc + 4, "hvc1", 4);
    memcpy(hevc + 0x75, "\xa0\0\1\x7f\xff", 5);
    int seen = frames;
    packet(fd, 1, sizeof(good), good, sizeof(good));
    packet(fd, 1, sizeof(bad), bad, sizeof(bad));
    packet(fd, 1, 3, bad, 3);
    packet(fd, 0, sizeof(frame), frame, sizeof(frame));
    WAIT(frames == seen + 1);
    raop_rtp_mirror_stop(m);
    close(fd);
    fd = mirror_go(m);
    packet(fd, 1, sizeof(hevc), hevc, sizeof(hevc));
    packet(fd, 0, sizeof(frame), frame, sizeof(frame));
    seen = frames;
    WAIT(frames > seen);
    puts("PASS malformed codec headers are skipped");

    for (int i = 0; i < 20; i++) packet(fd, 5, 4, "abcd", 4);
    packet(fd, 0, sizeof(frame), frame, sizeof(frame));
    seen = frames;
    WAIT(frames > seen);
    CHECK(plists == 0);
    puts("PASS once-per-second reports do not leak");
    raop_rtp_mirror_stop(m);
    close(fd);

    /* a thread that ended by itself must be gone before its object is freed */
    for (int i = 0; i < 50; i++) {
        raop_rtp_mirror_t *t = mirror_new(log);
        rst(mirror_go(t));
        if (i % 2) nap(i % 7);
        raop_rtp_mirror_destroy(t);
    }
    raop_rtp_mirror_destroy(m);
    puts("PASS 50 broken streams torn down");
}

static void *conn_new(void *o, unsigned char *l, int ll, unsigned char *r, int rl, unsigned int z) { return malloc(1); }
static void conn_free(void *p) { free(p); }
static httpd_t *server;
static void conn_req(void *p, http_request_t *rq, http_response_t **rs) {
    httpd_set_connection_type(server, p, CONNECTION_TYPE_RAOP);
    *rs = http_response_create();
    http_response_init(*rs, "RTSP/1.0", 200, "OK");
    http_response_finish(*rs, NULL, 0);
}
static int ask(int fd) {
    const char *q = "GET /info RTSP/1.0\r\nCSeq: 1\r\n\r\n";
    char buf[256];
    struct timeval tv = { 3, 0 };
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    if (write(fd, q, strlen(q)) < 0) return 0;
    return recv(fd, buf, sizeof(buf), 0) > 0 && strstr(buf, "200 OK") != NULL;
}

static void test_server(logger_t *log) {
    httpd_callbacks_t cb = { NULL, conn_new, conn_req, conn_free };
    server = httpd_init(log, &cb, 0);
    unsigned short port = 0;
    CHECK(httpd_start(server, &port) == 1);

    for (int i = 0; i < 30; i++) rst(dial(port));
    int fd = dial(port);
    CHECK(ask(fd));
    puts("PASS server answers after 30 aborted connections");

    /* no file descriptors left when a sender connects */
    struct rlimit old, low;
    getrlimit(RLIMIT_NOFILE, &old);
    int waiting = socket(AF_INET, SOCK_STREAM, 0);
    low = old;
    low.rlim_cur = waiting + 1;
    int fill[64], n = 0;
    setrlimit(RLIMIT_NOFILE, &low);
    while (n < 64 && (fill[n] = dup(0)) >= 0) n++;
    struct sockaddr_in a = { .sin_family = AF_INET, .sin_port = htons(port) };
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    CHECK(connect(waiting, (struct sockaddr *) &a, sizeof(a)) == 0);
    nap(600);
    while (n > 0) close(fill[--n]);
    setrlimit(RLIMIT_NOFILE, &old);
    /* linux keeps the waiting connection, macos drops it: what counts is the next one */
    int after = dial(port);
    CHECK(ask(after));
    puts("PASS server survives running out of file descriptors");

    httpd_remove_known_connections(server);
    char c;
    CHECK(recv(fd, &c, 1, 0) == 0);
    int again = dial(port);
    CHECK(ask(again));
    puts("PASS a dropped sender can connect again");
#ifndef BASELINE
    CHECK(httpd_is_serving(server));
    httpd_stop(server);
    CHECK(!httpd_is_serving(server));
#else
    httpd_stop(server);
#endif
    httpd_destroy(server);
    close(fd); close(waiting); close(after); close(again);
}

static void quiet(void *c, int level, const char *m) { if (getenv("VERBOSE")) printf("    [%d] %s\n", level, m); }

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);
    alarm(40);  /* a hang is a failure too */
    setvbuf(stdout, NULL, _IONBF, 0);
    logger_t *log = logger_init();
    logger_set_level(log, LOGGER_WARNING);
    logger_set_callback(log, quiet, NULL);
    if (argc < 2 || !strcmp(argv[1], "server")) test_server(log);
    if (argc < 2 || !strcmp(argv[1], "mirror")) test_mirror(log);
    logger_destroy(log);
    return 0;
}
