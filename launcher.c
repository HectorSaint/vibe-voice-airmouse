// launcher.c - Thin macOS App Bundle supervisor for VibeVoiceBridge.app
// Keeps a stable app bundle identity for macOS Accessibility TCC across Homebrew node upgrades.
// Build: cc -O2 -framework ApplicationServices -framework CoreGraphics -o VibeVoiceBridge launcher.c

#include <ApplicationServices/ApplicationServices.h>
#include <CoreGraphics/CoreGraphics.h>
#include <libgen.h>
#include <mach-o/dyld.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

static volatile pid_t g_child = -1;

static void forward_sig(int sig) {
    if (g_child > 0) {
        kill(g_child, sig);
    }
}

static const char *find_node(void) {
    const char *env = getenv("VIBE_NODE_BIN");
    if (env && access(env, X_OK) == 0) return env;
    const char *candidates[] = {
        "/opt/homebrew/bin/node",
        "/usr/local/bin/node",
        "/usr/bin/node",
        NULL
    };
    for (int i = 0; candidates[i]; i++) {
        if (access(candidates[i], X_OK) == 0) return candidates[i];
    }
    return NULL;
}

int main(int argc, char **argv) {
    if (argc > 1 && strcmp(argv[1], "--prompt-tcc") == 0) {
        const void *keys[] = {kAXTrustedCheckOptionPrompt};
        const void *vals[] = {kCFBooleanTrue};
        CFDictionaryRef opts = CFDictionaryCreate(
            kCFAllocatorDefault, keys, vals, 1,
            &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
        bool ax = AXIsProcessTrustedWithOptions(opts);
        CFRelease(opts);
        bool post = CGPreflightPostEventAccess();
        fprintf(stdout, "ax=%d post=%d\n", ax ? 1 : 0, post ? 1 : 0);
        return (ax && post) ? 0 : 2;
    }

    if (argc > 1 && strcmp(argv[1], "--check-tcc") == 0) {
        bool ax = AXIsProcessTrusted();
        bool post = CGPreflightPostEventAccess();
        fprintf(stdout, "ax=%d post=%d\n", ax ? 1 : 0, post ? 1 : 0);
        return (ax && post) ? 0 : 2;
    }

    // Resolve project directory (3 levels up from VibeVoiceBridge.app/Contents/MacOS/VibeVoiceBridge)
    char exe_buf[4096];
    uint32_t sz = sizeof(exe_buf);
    if (_NSGetExecutablePath(exe_buf, &sz) != 0) {
        fprintf(stderr, "[VibeVoiceBridge] Failed to resolve executable path\n");
        return 1;
    }
    char real_buf[4096];
    if (!realpath(exe_buf, real_buf)) {
        perror("realpath");
        return 1;
    }
    char *dir = dirname(real_buf); // MacOS
    dir = dirname(dir);            // Contents
    dir = dirname(dir);            // VibeVoiceBridge.app
    dir = dirname(dir);            // project dir

    char server_js[4096];
    snprintf(server_js, sizeof(server_js), "%s/server.js", dir);
    if (access(server_js, R_OK) != 0) {
        fprintf(stderr, "[VibeVoiceBridge] server.js not found at %s\n", server_js);
        return 1;
    }

    const char *node_bin = find_node();
    if (!node_bin) {
        fprintf(stderr, "[VibeVoiceBridge] node binary not found\n");
        return 1;
    }

    setenv("PATH", "/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin", 1);
    setenv("VIBE_PROJECT_DIR", dir, 1);

    signal(SIGINT, forward_sig);
    signal(SIGTERM, forward_sig);

    pid_t pid = fork();
    if (pid < 0) {
        perror("fork");
        return 1;
    }
    if (pid == 0) {
        chdir(dir);
        execl(node_bin, node_bin, server_js, (char *)NULL);
        perror("execl");
        _exit(127);
    }

    g_child = pid;
    int status = 0;
    while (waitpid(pid, &status, 0) < 0) {
        // retry on EINTR
    }
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return 0;
}
