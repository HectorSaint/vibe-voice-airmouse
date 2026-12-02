// cgevent_key - Low-latency CoreGraphics + Cocoa key & visible pointer injector for macOS
// Features:
//  - Non-blocking stdin batch coalescer: merges bursts of `move` / `scroll` commands into a
//    single WindowServer update per frame -> zero cursor trailing / rubber-banding!
//  - Cached cursor & display geometry -> eliminates per-frame WindowServer IPC round-trips.
//  - Click-through non-activating pointer + halo overlay (visible over ToDesk Touch Mode & multi-monitor)
//    driven by a single lightweight watchdog timer instead of per-frame timer allocation.
//
// Build: cc -O2 -x objective-c -fobjc-arc -framework Cocoa -framework CoreGraphics -framework ApplicationServices -o cgevent_key cgevent_key.c

#import <ApplicationServices/ApplicationServices.h>
#import <Cocoa/Cocoa.h>
#import <CoreGraphics/CoreGraphics.h>
#include <fcntl.h>
#include <math.h>
#include <poll.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

// macOS Virtual Keycodes (<Carbon/HIToolbox/Events.h>)
#define KVK_ANSI_A         0
#define KVK_ANSI_Z         6
#define KVK_ANSI_W         13
#define KVK_ANSI_U         32
#define KVK_RETURN         36
#define KVK_DELETE         51
#define KVK_ESCAPE         53
#define KVK_COMMAND        55
#define KVK_SHIFT          56
#define KVK_OPTION         58
#define KVK_CONTROL        59
#define KVK_FORWARD_DELETE 117

typedef struct {
    const char *name;
    CGKeyCode keycode;
    CGEventFlags flag;
    bool is_modifier;
} KeySpec;

static const KeySpec KEY_SPECS[] = {
    {"fn",            63, kCGEventFlagMaskSecondaryFn, true},
    {"left_option",   58, kCGEventFlagMaskAlternate,   true},
    {"right_option",  61, kCGEventFlagMaskAlternate,   true},
    {"left_command",  55, kCGEventFlagMaskCommand,     true},
    {"right_command", 54, kCGEventFlagMaskCommand,     true},
    {"left_control",  59, kCGEventFlagMaskControl,     true},
    {"right_control", 62, kCGEventFlagMaskControl,     true},
    {"f5",            96, 0,                           false},
    {NULL,            0,  0,                           false}
};

static KeySpec g_trigger = {"fn", 63, kCGEventFlagMaskSecondaryFn, true};
static CGEventSourceRef g_key_src = NULL;
static CGEventSourceRef g_mouse_src = NULL;
static volatile sig_atomic_t g_stop = 0;
static bool g_trigger_held = false;
static bool g_mouse_left_down = false;
static uint64_t g_last_click_ms = 0;
static CGPoint g_last_click_pt = {0.0, 0.0};
static int64_t g_click_state = 0;

// Cached cursor & display geometry to avoid per-frame WindowServer IPC stalls
static CGPoint g_cached_cursor = {0.0, 0.0};
static bool g_cursor_valid = false;
static uint64_t g_last_cursor_move_ms = 0;

static CGRect g_cached_displays[16];
static uint32_t g_cached_display_count = 0;
static CGRect g_cached_main_bounds = {{0, 0}, {1440, 900}};
static uint64_t g_last_display_refresh_ms = 0;

static uint64_t now_mono_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000ULL);
}

static void refresh_displays_if_needed(uint64_t now_ms) {
    if (g_cached_display_count > 0 && (now_ms - g_last_display_refresh_ms) < 1500) {
        return;
    }
    g_last_display_refresh_ms = now_ms;
    g_cached_main_bounds = CGDisplayBounds(CGMainDisplayID());
    CGDirectDisplayID ids[16];
    uint32_t cnt = 0;
    if (CGGetActiveDisplayList(16, ids, &cnt) == kCGErrorSuccess && cnt > 0) {
        g_cached_display_count = cnt;
        for (uint32_t i = 0; i < cnt; i++) {
            g_cached_displays[i] = CGDisplayBounds(ids[i]);
        }
    } else {
        g_cached_display_count = 1;
        g_cached_displays[0] = g_cached_main_bounds;
    }
}

static bool point_in_cached_displays(CGPoint pt) {
    for (uint32_t i = 0; i < g_cached_display_count; i++) {
        CGRect r = g_cached_displays[i];
        if (pt.x >= r.origin.x && pt.x < r.origin.x + r.size.width &&
            pt.y >= r.origin.y && pt.y < r.origin.y + r.size.height) {
            return true;
        }
    }
    return false;
}

static CGPoint get_fast_cursor_pos(uint64_t now_ms) {
    // Re-query OS cursor only when idle > 280ms so local physical trackpad stays in sync
    if (!g_cursor_valid || (now_ms - g_last_cursor_move_ms) > 280) {
        CGEventRef ev = CGEventCreate(NULL);
        if (ev) {
            g_cached_cursor = CGEventGetLocation(ev);
            CFRelease(ev);
            g_cursor_valid = true;
        }
    }
    return g_cached_cursor;
}

// ─── Click-Through Visible Pointer Overlay (Zero-Allocation 60Hz Coalesced Updates) ───
#define OVERLAY_SIZE 44.0
#define TIP_OFFSET_X 8.0
#define TIP_OFFSET_Y 8.0

@interface VibeCursorView : NSView
@property (nonatomic, assign) BOOL dragging;
@property (nonatomic, assign) BOOL clicking;
@end

@implementation VibeCursorView
- (BOOL)isFlipped { return YES; }

- (void)drawRect:(NSRect)dirtyRect {
    [[NSColor clearColor] setFill];
    NSRectFill(dirtyRect);

    CGFloat tx = TIP_OFFSET_X;
    CGFloat ty = TIP_OFFSET_Y;

    NSColor *haloColor = self.dragging
        ? [NSColor colorWithSRGBRed:0.98 green:0.38 blue:0.42 alpha:0.42]
        : (self.clicking
            ? [NSColor colorWithSRGBRed:0.22 green:0.74 blue:0.98 alpha:0.48]
            : [NSColor colorWithSRGBRed:0.23 green:0.51 blue:0.96 alpha:0.24]);
    CGFloat haloRadius = self.clicking ? 11.0 : 8.5;
    NSBezierPath *halo = [NSBezierPath bezierPathWithOvalInRect:NSMakeRect(tx - haloRadius, ty - haloRadius, haloRadius * 2.0, haloRadius * 2.0)];
    [haloColor setFill];
    [halo fill];

    NSBezierPath *arrow = [NSBezierPath bezierPath];
    [arrow moveToPoint:NSMakePoint(tx, ty)];
    [arrow lineToPoint:NSMakePoint(tx, ty + 21.0)];
    [arrow lineToPoint:NSMakePoint(tx + 5.2, ty + 16.2)];
    [arrow lineToPoint:NSMakePoint(tx + 8.8, ty + 24.0)];
    [arrow lineToPoint:NSMakePoint(tx + 11.8, ty + 22.6)];
    [arrow lineToPoint:NSMakePoint(tx + 8.2, ty + 14.8)];
    [arrow lineToPoint:NSMakePoint(tx + 15.0, ty + 14.8)];
    [arrow closePath];

    arrow.lineJoinStyle = NSLineJoinStyleRound;
    arrow.lineWidth = 2.4;
    [[NSColor whiteColor] setStroke];
    [arrow stroke];

    if (self.dragging) {
        [[NSColor colorWithSRGBRed:0.86 green:0.15 blue:0.15 alpha:0.96] setFill];
    } else {
        [[NSColor colorWithSRGBRed:0.06 green:0.09 blue:0.16 alpha:0.96] setFill];
    }
    [arrow fill];
}
@end

static NSPanel *g_cursor_panel = nil;
static VibeCursorView *g_cursor_view = nil;
static _Atomic uint64_t g_overlay_active_ms = 0;
static _Atomic bool g_overlay_update_queued = false;
static double g_overlay_target_x = 0.0;
static double g_overlay_target_y = 0.0;
static double g_overlay_main_h = 900.0;
static bool g_overlay_target_drag = false;
static bool g_overlay_target_click = false;

static void setup_cursor_overlay_on_main(void) {
    NSRect frame = NSMakeRect(-10000, -10000, OVERLAY_SIZE, OVERLAY_SIZE);
    g_cursor_panel = [[NSPanel alloc]
        initWithContentRect:frame
                  styleMask:(NSWindowStyleMaskBorderless | NSWindowStyleMaskNonactivatingPanel)
                    backing:NSBackingStoreBuffered
                      defer:NO];
    [g_cursor_panel setOpaque:NO];
    [g_cursor_panel setBackgroundColor:[NSColor clearColor]];
    [g_cursor_panel setHasShadow:YES];
    [g_cursor_panel setIgnoresMouseEvents:YES];
    [g_cursor_panel setFloatingPanel:YES];
    [g_cursor_panel setHidesOnDeactivate:NO];
    [g_cursor_panel setLevel:NSScreenSaverWindowLevel];
    [g_cursor_panel setSharingType:NSWindowSharingReadOnly];
    [g_cursor_panel setCollectionBehavior:(NSWindowCollectionBehaviorCanJoinAllSpaces |
                                           NSWindowCollectionBehaviorFullScreenAuxiliary |
                                           NSWindowCollectionBehaviorStationary |
                                           NSWindowCollectionBehaviorIgnoresCycle)];

    g_cursor_view = [[VibeCursorView alloc] initWithFrame:NSMakeRect(0, 0, OVERLAY_SIZE, OVERLAY_SIZE)];
    [g_cursor_panel setContentView:g_cursor_view];

    // Single lightweight 400ms watchdog timer to auto-hide cursor 2.5s after idle
    dispatch_source_t watchdog = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, dispatch_get_main_queue());
    dispatch_source_set_timer(watchdog, dispatch_time(DISPATCH_TIME_NOW, 400 * NSEC_PER_MSEC), 400 * NSEC_PER_MSEC, 80 * NSEC_PER_MSEC);
    dispatch_source_set_event_handler(watchdog, ^{
        if (!g_cursor_panel || ![g_cursor_panel isVisible] || g_cursor_view.dragging) return;
        uint64_t last = atomic_load(&g_overlay_active_ms);
        if (now_mono_ms() - last > 2500) {
            [g_cursor_panel orderOut:nil];
        }
    });
    dispatch_resume(watchdog);
    // Keep watchdog alive for process lifetime
    static dispatch_source_t s_keep_watchdog;
    s_keep_watchdog = watchdog;
}

static void request_overlay_update(CGPoint quartzPt, double mainH, bool dragging, bool pulseClick) {
    atomic_store(&g_overlay_active_ms, now_mono_ms());
    g_overlay_target_x = quartzPt.x;
    g_overlay_target_y = quartzPt.y;
    g_overlay_main_h = mainH;
    g_overlay_target_drag = dragging;
    if (pulseClick) g_overlay_target_click = true;

    // Coalesce main-thread UI updates: at most 1 queued dispatch_async in flight at a time!
    bool expected = false;
    if (!atomic_compare_exchange_strong(&g_overlay_update_queued, &expected, true)) {
        return;
    }

    dispatch_async(dispatch_get_main_queue(), ^{
        atomic_store(&g_overlay_update_queued, false);
        if (!g_cursor_panel) setup_cursor_overlay_on_main();

        CGFloat cocoaTopLeftX = g_overlay_target_x - TIP_OFFSET_X;
        CGFloat cocoaTopLeftY = (g_overlay_main_h - g_overlay_target_y) + TIP_OFFSET_Y;
        BOOL drag = g_overlay_target_drag;
        BOOL click = g_overlay_target_click;
        g_overlay_target_click = false;

        if (g_cursor_view.dragging != drag || (click && !g_cursor_view.clicking)) {
            g_cursor_view.dragging = drag;
            if (click) g_cursor_view.clicking = YES;
            [g_cursor_view setNeedsDisplay:YES];
        }

        [g_cursor_panel setFrameTopLeftPoint:NSMakePoint(cocoaTopLeftX, cocoaTopLeftY)];
        if (![g_cursor_panel isVisible]) {
            [g_cursor_panel setAlphaValue:1.0];
            [g_cursor_panel orderFrontRegardless];
        }

        if (click) {
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(120 * NSEC_PER_MSEC)), dispatch_get_main_queue(), ^{
                if (g_cursor_view.clicking) {
                    g_cursor_view.clicking = NO;
                    [g_cursor_view setNeedsDisplay:YES];
                }
            });
        }
    });
}

static CGPoint clamp_move_target_fast(CGPoint cur, double dx, double dy) {
    CGPoint full = CGPointMake(cur.x + dx, cur.y + dy);
    if (point_in_cached_displays(full)) return full;

    CGPoint slide_x = CGPointMake(cur.x + dx, cur.y);
    if (point_in_cached_displays(slide_x)) return slide_x;

    CGPoint slide_y = CGPointMake(cur.x, cur.y + dy);
    if (point_in_cached_displays(slide_y)) return slide_y;

    CGRect mb = g_cached_main_bounds;
    double cx = fmax(mb.origin.x, fmin(mb.origin.x + mb.size.width - 1.0, full.x));
    double cy = fmax(mb.origin.y, fmin(mb.origin.y + mb.size.height - 1.0, full.y));
    return CGPointMake(cx, cy);
}

static void post_mouse_event_full(CGEventType type, CGPoint pt, CGMouseButton btn, int64_t click_state, int64_t dx, int64_t dy) {
    CGEventRef ev = CGEventCreateMouseEvent(g_mouse_src, type, pt, btn);
    if (!ev) return;
    if (click_state > 0) {
        CGEventSetIntegerValueField(ev, kCGMouseEventClickState, click_state);
    }
    if (dx != 0 || dy != 0) {
        CGEventSetIntegerValueField(ev, kCGMouseEventDeltaX, dx);
        CGEventSetIntegerValueField(ev, kCGMouseEventDeltaY, dy);
    }
    CGEventPost(kCGHIDEventTap, ev);
    CFRelease(ev);
}

static void mouse_move_by(double dx, double dy) {
    if (dx == 0.0 && dy == 0.0) return;
    uint64_t now_ms = now_mono_ms();
    refresh_displays_if_needed(now_ms);
    CGPoint cur = get_fast_cursor_pos(now_ms);
    CGPoint dst = clamp_move_target_fast(cur, dx, dy);

    int64_t idx = (int64_t)llround(dst.x - cur.x);
    int64_t idy = (int64_t)llround(dst.y - cur.y);
    g_cached_cursor = dst;
    g_last_cursor_move_ms = now_ms;

    CGWarpMouseCursorPosition(dst);
    CGEventType type = g_mouse_left_down ? kCGEventLeftMouseDragged : kCGEventMouseMoved;
    post_mouse_event_full(type, dst, kCGMouseButtonLeft, 0, idx, idy);
    request_overlay_update(dst, g_cached_main_bounds.size.height, g_mouse_left_down, false);
}

static void mouse_scroll_by(int32_t dx, int32_t dy) {
    if (dx == 0 && dy == 0) return;
    uint64_t now_ms = now_mono_ms();
    refresh_displays_if_needed(now_ms);
    CGPoint cur = get_fast_cursor_pos(now_ms);
    request_overlay_update(cur, g_cached_main_bounds.size.height, g_mouse_left_down, false);
    CGEventRef ev = CGEventCreateScrollWheelEvent(g_mouse_src, kCGScrollEventUnitPixel, 2, dy, dx);
    if (!ev) return;
    CGEventPost(kCGHIDEventTap, ev);
    CFRelease(ev);
}

static void mouse_left_click(void) {
    uint64_t now = now_mono_ms();
    refresh_displays_if_needed(now);
    CGPoint pt = get_fast_cursor_pos(now);
    double dist = hypot(pt.x - g_last_click_pt.x, pt.y - g_last_click_pt.y);
    if (now - g_last_click_ms <= 430 && dist <= 8.0 && g_click_state < 3) {
        g_click_state += 1;
    } else {
        g_click_state = 1;
    }
    g_last_click_ms = now;
    g_last_click_pt = pt;

    request_overlay_update(pt, g_cached_main_bounds.size.height, false, true);
    post_mouse_event_full(kCGEventLeftMouseDown, pt, kCGMouseButtonLeft, g_click_state, 0, 0);
    usleep(8000);
    post_mouse_event_full(kCGEventLeftMouseUp, pt, kCGMouseButtonLeft, g_click_state, 0, 0);
    g_mouse_left_down = false;
}

static void mouse_double_click(void) {
    uint64_t now = now_mono_ms();
    refresh_displays_if_needed(now);
    CGPoint pt = get_fast_cursor_pos(now);
    request_overlay_update(pt, g_cached_main_bounds.size.height, false, true);
    post_mouse_event_full(kCGEventLeftMouseDown, pt, kCGMouseButtonLeft, 1, 0, 0);
    usleep(8000);
    post_mouse_event_full(kCGEventLeftMouseUp, pt, kCGMouseButtonLeft, 1, 0, 0);
    usleep(18000);
    post_mouse_event_full(kCGEventLeftMouseDown, pt, kCGMouseButtonLeft, 2, 0, 0);
    usleep(8000);
    post_mouse_event_full(kCGEventLeftMouseUp, pt, kCGMouseButtonLeft, 2, 0, 0);
    g_mouse_left_down = false;
    g_click_state = 2;
    g_last_click_ms = now;
    g_last_click_pt = pt;
}

static void mouse_right_click(void) {
    uint64_t now = now_mono_ms();
    refresh_displays_if_needed(now);
    CGPoint pt = get_fast_cursor_pos(now);
    request_overlay_update(pt, g_cached_main_bounds.size.height, false, true);
    post_mouse_event_full(kCGEventRightMouseDown, pt, kCGMouseButtonRight, 1, 0, 0);
    usleep(10000);
    post_mouse_event_full(kCGEventRightMouseUp, pt, kCGMouseButtonRight, 1, 0, 0);
}

static void mouse_left_down_hold(void) {
    if (g_mouse_left_down) return;
    uint64_t now = now_mono_ms();
    refresh_displays_if_needed(now);
    CGPoint pt = get_fast_cursor_pos(now);
    g_mouse_left_down = true;
    request_overlay_update(pt, g_cached_main_bounds.size.height, true, true);
    post_mouse_event_full(kCGEventLeftMouseDown, pt, kCGMouseButtonLeft, 1, 0, 0);
}

static void mouse_left_up_release(void) {
    if (!g_mouse_left_down) return;
    uint64_t now = now_mono_ms();
    refresh_displays_if_needed(now);
    CGPoint pt = get_fast_cursor_pos(now);
    g_mouse_left_down = false;
    request_overlay_update(pt, g_cached_main_bounds.size.height, false, false);
    post_mouse_event_full(kCGEventLeftMouseUp, pt, kCGMouseButtonLeft, 1, 0, 0);
}

static void post_modifier(CGKeyCode kc, CGEventFlags flags, bool down) {
    CGEventRef ev = CGEventCreateKeyboardEvent(g_key_src, kc, down);
    if (!ev) return;
    CGEventSetType(ev, kCGEventFlagsChanged);
    CGEventSetFlags(ev, down ? flags : 0);
    CGEventPost(kCGHIDEventTap, ev);
    CFRelease(ev);
}

static void post_regular_key_with_flags(CGKeyCode kc, CGEventFlags flags, bool down) {
    CGEventRef ev = CGEventCreateKeyboardEvent(g_key_src, kc, down);
    if (!ev) return;
    CGEventSetFlags(ev, flags);
    CGEventPost(kCGHIDEventTap, ev);
    CFRelease(ev);
}

static void post_regular_key(CGKeyCode kc, bool down) {
    post_regular_key_with_flags(kc, 0, down);
}

static void tap_regular_key(CGKeyCode kc, useconds_t hold_us) {
    post_regular_key(kc, true);
    usleep(hold_us);
    post_regular_key(kc, false);
}

static void tap_combo_key(CGKeyCode mod_kc, CGEventFlags mod_flags, CGKeyCode kc, bool with_shift) {
    CGEventFlags flags = mod_flags | (with_shift ? kCGEventFlagMaskShift : 0);
    post_modifier(mod_kc, mod_flags, true);
    if (with_shift) {
        post_modifier(KVK_SHIFT, flags, true);
    }
    usleep(8000);
    post_regular_key_with_flags(kc, flags, true);
    usleep(18000);
    post_regular_key_with_flags(kc, flags, false);
    usleep(8000);
    if (with_shift) {
        post_modifier(KVK_SHIFT, mod_flags, false);
    }
    post_modifier(mod_kc, 0, false);
}

static int parse_clamped_count(const char *arg, int max_count) {
    if (!arg || !*arg) return 1;
    int n = atoi(arg);
    if (n < 1) return 1;
    if (n > max_count) return max_count;
    return n;
}

static void trigger_down(void) {
    if (g_trigger.is_modifier) {
        post_modifier(g_trigger.keycode, g_trigger.flag, true);
    } else {
        post_regular_key(g_trigger.keycode, true);
    }
    g_trigger_held = true;
}

static void trigger_up(void) {
    if (g_trigger.is_modifier) {
        post_modifier(g_trigger.keycode, 0, false);
    } else {
        post_regular_key(g_trigger.keycode, false);
    }
    g_trigger_held = false;
}

static void release_all(void) {
    if (g_mouse_left_down) {
        mouse_left_up_release();
    }
    if (g_trigger_held) {
        trigger_up();
    } else if (g_trigger.is_modifier) {
        post_modifier(g_trigger.keycode, 0, false);
    }
}

static void on_signal(int sig) {
    (void)sig;
    g_stop = 1;
    release_all();
    _exit(0);
}

static void print_status(void) {
    bool ax = AXIsProcessTrusted();
    bool post = CGPreflightPostEventAccess();
    fprintf(stderr, "[cgevent_key] status ax=%d post=%d key=%s\n", ax ? 1 : 0, post ? 1 : 0, g_trigger.name);
    fflush(stderr);
}

static void execute_single_line(const char *line, double *accum_dx, double *accum_dy, int32_t *accum_sx, int32_t *accum_sy) {
    if (strncmp(line, "move ", 5) == 0) {
        double dx = 0.0, dy = 0.0;
        if (sscanf(line + 5, "%lf %lf", &dx, &dy) == 2) {
            *accum_dx += dx;
            *accum_dy += dy;
        }
        return;
    }
    if (strncmp(line, "scroll ", 7) == 0) {
        int dx = 0, dy = 0;
        if (sscanf(line + 7, "%d %d", &dx, &dy) == 2) {
            *accum_sx += dx;
            *accum_sy += dy;
        }
        return;
    }

    // Flush any accumulated move/scroll BEFORE button clicks or keys so clicks land at exact destination!
    if (*accum_dx != 0.0 || *accum_dy != 0.0) {
        mouse_move_by(*accum_dx, *accum_dy);
        *accum_dx = 0.0;
        *accum_dy = 0.0;
    }
    if (*accum_sx != 0 || *accum_sy != 0) {
        mouse_scroll_by(*accum_sx, *accum_sy);
        *accum_sx = 0;
        *accum_sy = 0;
    }

    if (strcmp(line, "click") == 0) {
        mouse_left_click();
    } else if (strcmp(line, "dblclick") == 0) {
        mouse_double_click();
    } else if (strcmp(line, "rclick") == 0) {
        mouse_right_click();
    } else if (strcmp(line, "ldown") == 0) {
        mouse_left_down_hold();
    } else if (strcmp(line, "lup") == 0) {
        mouse_left_up_release();
    } else if (strcmp(line, "tap") == 0) {
        trigger_down();
        usleep(85000);
        trigger_up();
        fprintf(stderr, "[cgevent_key] TAP (%s)\n", g_trigger.name);
        fflush(stderr);
    } else if (strcmp(line, "down") == 0) {
        trigger_down();
        fprintf(stderr, "[cgevent_key] DOWN (%s)\n", g_trigger.name);
        fflush(stderr);
    } else if (strcmp(line, "up") == 0) {
        trigger_up();
        fprintf(stderr, "[cgevent_key] UP (%s)\n", g_trigger.name);
        fflush(stderr);
    } else if (strcmp(line, "enter") == 0) {
        tap_regular_key(KVK_RETURN, 50000);
        fprintf(stderr, "[cgevent_key] ENTER\n");
        fflush(stderr);
    } else if (strcmp(line, "escape") == 0) {
        release_all();
        tap_regular_key(KVK_ESCAPE, 50000);
        fprintf(stderr, "[cgevent_key] ESCAPE\n");
        fflush(stderr);
    } else if (strncmp(line, "backspace", 9) == 0 && (line[9] == '\0' || line[9] == ' ')) {
        int count = parse_clamped_count(line[9] == ' ' ? line + 10 : NULL, 25);
        for (int i = 0; i < count; i++) {
            tap_regular_key(KVK_DELETE, 14000);
            if (i + 1 < count) usleep(8000);
        }
        fprintf(stderr, "[cgevent_key] BACKSPACE x%d\n", count);
        fflush(stderr);
    } else if (strcmp(line, "forward_delete") == 0) {
        tap_regular_key(KVK_FORWARD_DELETE, 16000);
        fprintf(stderr, "[cgevent_key] FORWARD_DELETE\n");
        fflush(stderr);
    } else if (strncmp(line, "delete_word", 11) == 0 && (line[11] == '\0' || line[11] == ' ')) {
        int count = parse_clamped_count(line[11] == ' ' ? line + 12 : NULL, 10);
        for (int i = 0; i < count; i++) {
            tap_combo_key(KVK_OPTION, kCGEventFlagMaskAlternate, KVK_DELETE, false);
            if (i + 1 < count) usleep(12000);
        }
        fprintf(stderr, "[cgevent_key] DELETE_WORD x%d\n", count);
        fflush(stderr);
    } else if (strcmp(line, "delete_line") == 0) {
        tap_combo_key(KVK_COMMAND, kCGEventFlagMaskCommand, KVK_DELETE, false);
        fprintf(stderr, "[cgevent_key] DELETE_LINE\n");
        fflush(stderr);
    } else if (strcmp(line, "clear_all") == 0) {
        tap_combo_key(KVK_COMMAND, kCGEventFlagMaskCommand, KVK_ANSI_A, false);
        usleep(26000);
        tap_regular_key(KVK_DELETE, 18000);
        fprintf(stderr, "[cgevent_key] CLEAR_ALL\n");
        fflush(stderr);
    } else if (strcmp(line, "undo") == 0) {
        tap_combo_key(KVK_COMMAND, kCGEventFlagMaskCommand, KVK_ANSI_Z, false);
        fprintf(stderr, "[cgevent_key] UNDO\n");
        fflush(stderr);
    } else if (strcmp(line, "redo") == 0) {
        tap_combo_key(KVK_COMMAND, kCGEventFlagMaskCommand, KVK_ANSI_Z, true);
        fprintf(stderr, "[cgevent_key] REDO\n");
        fflush(stderr);
    } else if (strcmp(line, "ctrl_w") == 0) {
        tap_combo_key(KVK_CONTROL, kCGEventFlagMaskControl, KVK_ANSI_W, false);
        fprintf(stderr, "[cgevent_key] CTRL_W\n");
        fflush(stderr);
    } else if (strcmp(line, "ctrl_u") == 0) {
        tap_combo_key(KVK_CONTROL, kCGEventFlagMaskControl, KVK_ANSI_U, false);
        fprintf(stderr, "[cgevent_key] CTRL_U\n");
        fflush(stderr);
    } else if (strcmp(line, "release") == 0) {
        release_all();
        fprintf(stderr, "[cgevent_key] RELEASE\n");
        fflush(stderr);
    } else if (strcmp(line, "status") == 0) {
        print_status();
    }
}

static void stdin_command_loop(void) {
    int flags = fcntl(STDIN_FILENO, F_GETFL, 0);
    fcntl(STDIN_FILENO, F_SETFL, flags | O_NONBLOCK);

    struct pollfd pfd = { .fd = STDIN_FILENO, .events = POLLIN };
    char rx_buf[8192];
    size_t pending_len = 0;

    while (!g_stop) {
        int pr = poll(&pfd, 1, -1);
        if (pr <= 0) continue;

        double accum_dx = 0.0, accum_dy = 0.0;
        int32_t accum_sx = 0, accum_sy = 0;
        bool eof = false;

        // Drain all immediately available bytes from pipe and coalesce move/scroll bursts!
        while (true) {
            ssize_t n = read(STDIN_FILENO, rx_buf + pending_len, sizeof(rx_buf) - 1 - pending_len);
            if (n > 0) {
                pending_len += (size_t)n;
                rx_buf[pending_len] = '\0';

                char *start = rx_buf;
                char *nl = NULL;
                while ((nl = strchr(start, '\n')) != NULL) {
                    *nl = '\0';
                    size_t l = (size_t)(nl - start);
                    if (l > 0 && start[l - 1] == '\r') start[l - 1] = '\0';
                    if (*start) {
                        execute_single_line(start, &accum_dx, &accum_dy, &accum_sx, &accum_sy);
                    }
                    start = nl + 1;
                }
                size_t rem = pending_len - (size_t)(start - rx_buf);
                if (rem > 0 && start != rx_buf) {
                    memmove(rx_buf, start, rem);
                }
                pending_len = rem;
                if (pending_len >= sizeof(rx_buf) - 2) {
                    pending_len = 0; // safety reset on malformed giant line
                }
            } else if (n == 0) {
                eof = true;
                break;
            } else {
                // EAGAIN / EWOULDBLOCK -> pipe drained!
                break;
            }
        }

        if (accum_dx != 0.0 || accum_dy != 0.0) {
            mouse_move_by(accum_dx, accum_dy);
        }
        if (accum_sx != 0 || accum_sy != 0) {
            mouse_scroll_by(accum_sx, accum_sy);
        }

        if (eof) break;
    }

    release_all();
    _exit(0);
}

int main(int argc, char **argv) {
    @autoreleasepool {
        bool prompt_tcc = false;
        for (int i = 1; i < argc; i++) {
            if (strcmp(argv[i], "--prompt-tcc") == 0) {
                prompt_tcc = true;
                continue;
            }
            for (int j = 0; KEY_SPECS[j].name != NULL; j++) {
                if (strcmp(argv[i], KEY_SPECS[j].name) == 0) {
                    g_trigger = KEY_SPECS[j];
                    break;
                }
            }
        }

        if (prompt_tcc) {
            const void *keys[] = {kAXTrustedCheckOptionPrompt};
            const void *vals[] = {kCFBooleanTrue};
            CFDictionaryRef opts = CFDictionaryCreate(
                kCFAllocatorDefault, keys, vals, 1,
                &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
            bool ax = AXIsProcessTrustedWithOptions(opts);
            CFRelease(opts);
            bool post = CGPreflightPostEventAccess();
            fprintf(stderr, "[cgevent_key] prompt ax=%d post=%d\n", ax ? 1 : 0, post ? 1 : 0);
            return ax && post ? 0 : 2;
        }

        CGEventSourceSetLocalEventsSuppressionInterval(NULL, 0.0);
        g_key_src = CGEventSourceCreate(kCGEventSourceStatePrivate);
        if (g_key_src) {
            CGEventSourceSetLocalEventsSuppressionInterval(g_key_src, 0.0);
        }
        g_mouse_src = CGEventSourceCreate(kCGEventSourceStateHIDSystemState);
        if (g_mouse_src) {
            CGEventSourceSetLocalEventsSuppressionInterval(g_mouse_src, 0.0);
        }
        CGAssociateMouseAndMouseCursorPosition(true);

        signal(SIGINT, on_signal);
        signal(SIGTERM, on_signal);

        NSApplication *app = [NSApplication sharedApplication];
        [app setActivationPolicy:NSApplicationActivationPolicyAccessory];

        fprintf(stderr, "[cgevent_key] Keyboard ready (key=%s ax=%d post=%d)\n",
                g_trigger.name,
                AXIsProcessTrusted() ? 1 : 0,
                CGPreflightPostEventAccess() ? 1 : 0);
        fflush(stderr);

        dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INTERACTIVE, 0), ^{
            stdin_command_loop();
        });

        [app run];
    }
    return 0;
}
