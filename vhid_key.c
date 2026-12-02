// vhid_key - Minimal VirtualHID key sender
// Reads commands from stdin: tap, enter, escape, backspace [n], delete_word [n], delete_line, clear_all, undo, redo, ctrl_w, ctrl_u
// Build: cc -O2 -o vhid_key vhid_key.c

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/select.h>
#include <dirent.h>
#include <time.h>
#include <stdint.h>

#define FRAMING_USER_DATA 0x01
#define REQ_KB_INIT 1
#define REQ_POST_KB 7
#define RESP_KB_READY 4
#define KB_REPORT_SIZE 67

// USB HID modifier bitmasks
#define HID_MOD_LCTRL  0x01
#define HID_MOD_LSHIFT 0x02
#define HID_MOD_LALT   0x04
#define HID_MOD_LGUI   0x08

// USB HID key usages
#define HID_KEY_A          0x04
#define HID_KEY_U          0x18
#define HID_KEY_W          0x1A
#define HID_KEY_Z          0x1D
#define HID_KEY_ENTER      0x28
#define HID_KEY_ESCAPE     0x29
#define HID_KEY_BACKSPACE  0x2A
#define HID_KEY_DELETE_FWD 0x4C

static int vhid_fd = -1;
static struct sockaddr_un vhid_server;
static char client_path[256];

static void vhid_send(uint8_t req, const void *data, size_t len) {
    uint8_t buf[256]; size_t off = 0;
    buf[off++] = FRAMING_USER_DATA;
    buf[off++] = 0x63; buf[off++] = 0x70;
    uint16_t v = 5; memcpy(buf + off, &v, 2); off += 2;
    buf[off++] = req;
    if (data && len) { memcpy(buf + off, data, len); off += len; }
    sendto(vhid_fd, buf, off, 0, (struct sockaddr *)&vhid_server, sizeof(vhid_server));
}

static void send_report(uint8_t mods, uint16_t key) {
    uint8_t rpt[KB_REPORT_SIZE];
    memset(rpt, 0, sizeof(rpt));
    rpt[0] = 1; // report_id
    rpt[1] = mods;
    if (key) {
        rpt[3] = key & 0xFF;
        rpt[4] = (key >> 8) & 0xFF;
    }
    vhid_send(REQ_POST_KB, rpt, sizeof(rpt));
}

static void tap_hid(uint8_t mods, uint16_t key, useconds_t hold_us) {
    if (mods) {
        send_report(mods, 0);
        usleep(8000);
    }
    send_report(mods, key);
    usleep(hold_us);
    send_report(mods, 0);
    if (mods) {
        usleep(8000);
        send_report(0, 0);
    }
}

static int parse_clamped_count(const char *arg, int max_count) {
    if (!arg || !*arg) return 1;
    int n = atoi(arg);
    if (n < 1) return 1;
    if (n > max_count) return max_count;
    return n;
}

static int init(void) {
    const char *dir = "/Library/Application Support/org.pqrs/tmp/rootonly/vhidd_server";
    DIR *d = opendir(dir);
    if (!d) { fprintf(stderr, "Cannot open vhidd_server dir\n"); return -1; }
    struct dirent *ent; char best[256] = {0};
    while ((ent = readdir(d)))
        if (strstr(ent->d_name, ".sock") && strcmp(ent->d_name, best) > 0)
            strncpy(best, ent->d_name, sizeof(best) - 1);
    closedir(d);
    if (!best[0]) { fprintf(stderr, "No socket found\n"); return -1; }

    char sp[512]; snprintf(sp, sizeof(sp), "%s/%s", dir, best);
    vhid_fd = socket(AF_UNIX, SOCK_DGRAM, 0);
    if (vhid_fd < 0) { perror("socket"); return -1; }

    struct sockaddr_un ca = {0}; ca.sun_family = AF_UNIX;
    snprintf(client_path, sizeof(client_path),
        "/Library/Application Support/org.pqrs/tmp/rootonly/vhidd_client/%lx%x.sock",
        (unsigned long)time(NULL), getpid());
    strncpy(ca.sun_path, client_path, sizeof(ca.sun_path) - 1);
    if (bind(vhid_fd, (struct sockaddr *)&ca, sizeof(ca)) < 0) { perror("bind"); close(vhid_fd); return -1; }

    memset(&vhid_server, 0, sizeof(vhid_server));
    vhid_server.sun_family = AF_UNIX;
    strncpy(vhid_server.sun_path, sp, sizeof(vhid_server.sun_path) - 1);

    uint8_t params[24] = {0};
    uint64_t vendor = 0x16c0, product = 0x27db;
    memcpy(params, &vendor, 8); memcpy(params + 8, &product, 8);
    vhid_send(REQ_KB_INIT, params, sizeof(params));

    for (int i = 0; i < 100; i++) {
        fd_set fds; FD_ZERO(&fds); FD_SET(vhid_fd, &fds);
        struct timeval tv = {0, 50000};
        if (select(vhid_fd + 1, &fds, NULL, NULL, &tv) > 0) {
            uint8_t rb[256]; ssize_t n = recv(vhid_fd, rb, sizeof(rb), 0);
            if (n >= 3 && rb[0] == FRAMING_USER_DATA && rb[1] == RESP_KB_READY && rb[2]) {
                fprintf(stderr, "[vhid_key] Keyboard ready\n");
                return 0;
            }
        }
    }
    fprintf(stderr, "[vhid_key] Warning: ready timeout\n");
    return 0;
}

int main(void) {
    if (getuid() != 0) { fprintf(stderr, "Need root\n"); return 1; }
    if (init() < 0) return 1;

    const uint8_t MOD = HID_MOD_LALT;

    char line[96];
    while (fgets(line, sizeof(line), stdin)) {
        size_t len = strlen(line);
        while (len > 0 && (line[len - 1] == '\n' || line[len - 1] == '\r')) {
            line[--len] = '\0';
        }
        if (len == 0) continue;

        if (strcmp(line, "tap") == 0) {
            send_report(MOD, 0);
            usleep(150000);
            send_report(0, 0);
            fprintf(stderr, "[vhid_key] Key TAP (down+up)\n");
            fflush(stderr);
        } else if (strcmp(line, "enter") == 0) {
            tap_hid(0, HID_KEY_ENTER, 60000);
            fprintf(stderr, "[vhid_key] ENTER\n");
            fflush(stderr);
        } else if (strcmp(line, "escape") == 0) {
            tap_hid(0, HID_KEY_ESCAPE, 60000);
            fprintf(stderr, "[vhid_key] ESCAPE\n");
            fflush(stderr);
        } else if (strncmp(line, "backspace", 9) == 0 && (line[9] == '\0' || line[9] == ' ')) {
            int count = parse_clamped_count(line[9] == ' ' ? line + 10 : NULL, 25);
            for (int i = 0; i < count; i++) {
                tap_hid(0, HID_KEY_BACKSPACE, 14000);
                if (i + 1 < count) usleep(8000);
            }
            fprintf(stderr, "[vhid_key] BACKSPACE x%d\n", count);
            fflush(stderr);
        } else if (strcmp(line, "forward_delete") == 0) {
            tap_hid(0, HID_KEY_DELETE_FWD, 16000);
            fprintf(stderr, "[vhid_key] FORWARD_DELETE\n");
            fflush(stderr);
        } else if (strncmp(line, "delete_word", 11) == 0 && (line[11] == '\0' || line[11] == ' ')) {
            int count = parse_clamped_count(line[11] == ' ' ? line + 12 : NULL, 10);
            for (int i = 0; i < count; i++) {
                tap_hid(HID_MOD_LALT, HID_KEY_BACKSPACE, 18000);
                if (i + 1 < count) usleep(12000);
            }
            fprintf(stderr, "[vhid_key] DELETE_WORD x%d\n", count);
            fflush(stderr);
        } else if (strcmp(line, "delete_line") == 0) {
            tap_hid(HID_MOD_LGUI, HID_KEY_BACKSPACE, 18000);
            fprintf(stderr, "[vhid_key] DELETE_LINE\n");
            fflush(stderr);
        } else if (strcmp(line, "clear_all") == 0) {
            tap_hid(HID_MOD_LGUI, HID_KEY_A, 18000);
            usleep(26000);
            tap_hid(0, HID_KEY_BACKSPACE, 18000);
            fprintf(stderr, "[vhid_key] CLEAR_ALL\n");
            fflush(stderr);
        } else if (strcmp(line, "undo") == 0) {
            tap_hid(HID_MOD_LGUI, HID_KEY_Z, 18000);
            fprintf(stderr, "[vhid_key] UNDO\n");
            fflush(stderr);
        } else if (strcmp(line, "redo") == 0) {
            tap_hid(HID_MOD_LGUI | HID_MOD_LSHIFT, HID_KEY_Z, 18000);
            fprintf(stderr, "[vhid_key] REDO\n");
            fflush(stderr);
        } else if (strcmp(line, "ctrl_w") == 0) {
            tap_hid(HID_MOD_LCTRL, HID_KEY_W, 18000);
            fprintf(stderr, "[vhid_key] CTRL_W\n");
            fflush(stderr);
        } else if (strcmp(line, "ctrl_u") == 0) {
            tap_hid(HID_MOD_LCTRL, HID_KEY_U, 18000);
            fprintf(stderr, "[vhid_key] CTRL_U\n");
            fflush(stderr);
        }
    }

    send_report(0, 0);
    close(vhid_fd);
    unlink(client_path);
    return 0;
}
