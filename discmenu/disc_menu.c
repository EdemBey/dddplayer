// JNI bridge to libbluray: the disc's own menu.
//
// Two virtual machines live in this process, ART and the HotSpot that runs BD-J menus, and a thread must never be
// in both. So every bd_* call is made by one native thread ("nav"), and the threads of the app only take and put
// data here under a lock. Files of the disc go the other way: libbluray asks, a thread of the app answers.
//
// The process ends together with the menu: HotSpot cannot be started twice, so nothing is freed here.

#include <android/bitmap.h>
#include <errno.h>
#include <jni.h>
#include <limits.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include <libbluray/bluray.h>
#include <libbluray/filesystem.h>
#include <libbluray/keys.h>
#include <libbluray/log_control.h>
#include <libbluray/overlay.h>

#include "java_libs.h"

// The same numbers are in DiscMenuEngine.kt
enum { MSG_NONE, MSG_LIST, MSG_OPEN, MSG_READ, MSG_CLOSE, MSG_PICTURE, MSG_PART, MSG_STILL, MSG_FILM, MSG_DRAIN, MSG_FAILED, MSG_READY };
enum { CMD_KEY, CMD_MENU, CMD_CLICK, CMD_FILM_DONE };
enum { FAIL_OPEN = 1, FAIL_NO_MENU, FAIL_JAVA, FAIL_PLAY, FAIL_ENCRYPTED };

#define UNIT 6144
#define RING_SIZE (UNIT * 340)           // ~2 MB, half a second of the fastest disc
#define MAX_PARTS 64
#define FILM_TICKS (20LL * 60 * 90000)   // anything longer is a film and goes to the ordinary player
#define END_TICKS 90000                  // where the film is left so that the disc sees its end
#define DRAIN_TIMEOUT_MS 15000
#define FILM_QUIET_MS 200                // the disc's program sets the place, sound and subtitles one after another

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t changed;           // broadcast on every change, waited with CLOCK_MONOTONIC

static int64_t now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000LL + t.tv_nsec / 1000000;
}

static void wait_ms(int ms) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    t.tv_nsec += ms * 1000000L;
    t.tv_sec += t.tv_nsec / 1000000000L;
    t.tv_nsec %= 1000000000L;
    pthread_cond_timedwait(&changed, &lock, &t);
}

// ==================== Messages to the app ====================

typedef struct { int type; int64_t a, b, c, d; } message;
static message messages[256];
static unsigned msg_in, msg_out;

static void post_locked(int type, int64_t a, int64_t b, int64_t c, int64_t d) {
    if (type == MSG_PICTURE) { // one is enough, the newest picture is taken anyway
        for (unsigned i = msg_out; i != msg_in; i++) if (messages[i % 256].type == MSG_PICTURE) return;
    }
    if (msg_in - msg_out == 256) return;
    messages[msg_in++ % 256] = (message) { type, a, b, c, d };
    pthread_cond_broadcast(&changed);
}

static void post(int type, int64_t a, int64_t b, int64_t c, int64_t d) {
    pthread_mutex_lock(&lock);
    post_locked(type, a, b, c, d);
    pthread_mutex_unlock(&lock);
}

// ==================== Files of the disc ====================

// One request at a time: the nav thread and the threads of the disc's program take turns
static pthread_mutex_t file_turn = PTHREAD_MUTEX_INITIALIZER;
static struct {
    int waiting;
    char path[1024];
    uint8_t *buffer;     // where a read goes
    char *names;         // the answer to a list, names with "\n" between them
    int64_t result, size;
} request;

static int64_t ask(int type, const char *path, int64_t id, int64_t position, uint8_t *buffer, int64_t length, int64_t *size, char **names) {
    pthread_mutex_lock(&file_turn);
    pthread_mutex_lock(&lock);
    snprintf(request.path, sizeof request.path, "%s", path ? path : "");
    request.buffer = buffer;
    request.names = NULL;
    request.waiting = 1;
    post_locked(type, id, position, length, 0);
    while (request.waiting) pthread_cond_wait(&changed, &lock);
    int64_t result = request.result;
    if (size) *size = request.size;
    if (names) *names = request.names;
    pthread_mutex_unlock(&lock);
    pthread_mutex_unlock(&file_turn);
    return result;
}

typedef struct {
    int64_t id, size, position;
    int64_t from; int count;
    uint8_t ahead[256 * 1024];  // the unit is 6 KB, a request per unit would be slow over the network
} disc_file;

static void file_close(BD_FILE_H *h) {
    disc_file *f = h->internal;
    ask(MSG_CLOSE, NULL, f->id, 0, NULL, 0, NULL, NULL);
    free(f);
    free(h);
}

static int64_t file_seek(BD_FILE_H *h, int64_t offset, int32_t origin) {
    disc_file *f = h->internal;
    int64_t to = offset + (origin == SEEK_SET ? 0 : origin == SEEK_CUR ? f->position : f->size);
    if (to < 0) return -1;
    return f->position = to;
}

static int64_t file_tell(BD_FILE_H *h) { return ((disc_file *) h->internal)->position; }

static int64_t file_read(BD_FILE_H *h, uint8_t *buf, int64_t size) {
    disc_file *f = h->internal;
    int64_t done = 0;
    while (done < size && f->position < f->size) {
        int64_t at = f->position - f->from;
        if (at < 0 || at >= f->count) {
            f->count = 0;
            int64_t n = ask(MSG_READ, NULL, f->id, f->position, f->ahead, sizeof f->ahead, NULL, NULL);
            if (n <= 0) return done ? done : -1;
            f->from = f->position;
            f->count = (int) n;
            at = 0;
        }
        int64_t n = f->count - at < size - done ? f->count - at : size - done;
        memcpy(buf + done, f->ahead + at, n);
        done += n;
        f->position += n;
    }
    return done;
}

static BD_FILE_H *open_file(void *handle, const char *path) {
    int64_t size = 0, id = ask(MSG_OPEN, path, 0, 0, NULL, 0, &size, NULL);
    if (id < 0) return NULL;
    disc_file *f = calloc(1, sizeof *f);
    BD_FILE_H *h = calloc(1, sizeof *h);
    if (!f || !h) { free(f); free(h); return NULL; }
    f->id = id;
    f->size = size;
    h->internal = f;
    h->close = file_close;
    h->seek = file_seek;
    h->tell = file_tell;
    h->read = file_read;
    return h;
}

typedef struct { char *names, *next; } disc_dir;

static void dir_close(BD_DIR_H *h) {
    disc_dir *d = h->internal;
    free(d->names);
    free(d);
    free(h);
}

static int dir_read(BD_DIR_H *h, BD_DIRENT *entry) {
    disc_dir *d = h->internal;
    if (!*d->next) return 1;
    size_t n = strcspn(d->next, "\n");
    snprintf(entry->d_name, sizeof entry->d_name, "%.*s", (int) n, d->next);
    d->next += n + (d->next[n] == '\n');
    return 0;
}

static BD_DIR_H *open_dir(void *handle, const char *path) {
    char *names = NULL;
    if (ask(MSG_LIST, path, 0, 0, NULL, 0, NULL, &names) < 0 || !names) return NULL;
    disc_dir *d = calloc(1, sizeof *d);
    BD_DIR_H *h = calloc(1, sizeof *h);
    if (!d || !h) { free(d); free(h); free(names); return NULL; }
    d->names = d->next = names;
    h->internal = d;
    h->close = dir_close;
    h->read = dir_read;
    return h;
}

// ==================== The picture of the menu ====================

// Planes as the library numbers them: 1 is the menu, 2 is the background behind the video. Subtitles (0) are not drawn
typedef struct { int w, h; uint32_t *back, *front; } plane;
static plane planes[3];

static void plane_init(plane *p, int w, int h) {
    pthread_mutex_lock(&lock);
    if (p->w != w || p->h != h) {
        free(p->back);
        free(p->front);
        p->back = calloc((size_t) w * h, 4);
        p->front = calloc((size_t) w * h, 4);
        if (!p->back || !p->front) { free(p->back); free(p->front); p->back = p->front = NULL; w = h = 0; }
        p->w = w;
        p->h = h;
    } else if (p->back) {
        memset(p->back, 0, (size_t) w * h * 4);
    }
    pthread_mutex_unlock(&lock);
}

static void plane_fill(plane *p, int x, int y, int w, int h) {
    for (int row = y; row < y + h && row < p->h; row++) {
        if (x < p->w) memset(p->back + (size_t) row * p->w + x, 0, 4 * (size_t) (x + w > p->w ? p->w - x : w));
    }
}

static void plane_flush(plane *p) {
    pthread_mutex_lock(&lock);
    if (p->back) memcpy(p->front, p->back, (size_t) p->w * p->h * 4);
    post_locked(MSG_PICTURE, 0, 0, 0, 0);
    pthread_mutex_unlock(&lock);
}

// 0xAARRGGBB -> bytes R, G, B, A with the color multiplied by alpha, as a Bitmap keeps them
static inline uint32_t to_bitmap(uint32_t c) {
    uint32_t a = c >> 24;
    if (a == 0) return 0;
    uint32_t r = c >> 16 & 255, g = c >> 8 & 255, b = c & 255;
    if (a != 255) { r = (r * a + 127) / 255; g = (g * a + 127) / 255; b = (b * a + 127) / 255; }
    return a << 24 | b << 16 | g << 8 | r;
}

static void on_argb(void *handle, const BD_ARGB_OVERLAY *o) {
    if (!o || o->plane < 1 || o->plane > 2) return;
    plane *p = &planes[o->plane];
    switch (o->cmd) {
        case BD_ARGB_OVERLAY_INIT: plane_init(p, o->w, o->h); break;
        case BD_ARGB_OVERLAY_CLOSE: if (p->back) { plane_fill(p, 0, 0, p->w, p->h); plane_flush(p); } break;
        case BD_ARGB_OVERLAY_DRAW:
            if (!p->back || !o->argb || o->x + o->w > p->w || o->y + o->h > p->h) break;
            for (int y = 0; y < o->h; y++) {
                uint32_t *to = p->back + (size_t) (o->y + y) * p->w + o->x;
                const uint32_t *from = o->argb + (size_t) y * o->stride;
                for (int x = 0; x < o->w; x++) to[x] = to_bitmap(from[x]);
            }
            break;
        case BD_ARGB_OVERLAY_FLUSH: if (p->back) plane_flush(p); break;
    }
}

static int clamp(int v) { return v < 0 ? 0 : v > 255 ? 255 : v; }

static uint32_t from_palette(BD_PG_PALETTE_ENTRY e, int hd) {
    int y = 298 * (e.Y - 16) + 128, cr = e.Cr - 128, cb = e.Cb - 128;
    int r, g, b;
    if (hd) { r = y + 459 * cr; g = y - 55 * cb - 136 * cr; b = y + 541 * cb; }       // BT.709
    else { r = y + 409 * cr; g = y - 100 * cb - 208 * cr; b = y + 516 * cb; }         // BT.601
    return to_bitmap((uint32_t) e.T << 24 | (uint32_t) clamp(r >> 8) << 16 | (uint32_t) clamp(g >> 8) << 8 | (uint32_t) clamp(b >> 8));
}

static void plane_draw(plane *p, const BD_OVERLAY *o) {
    if (!p->back || !o->img || !o->palette || o->x + o->w > p->w || o->y + o->h > p->h) return;
    uint32_t colors[256];
    for (int i = 0; i < 256; i++) colors[i] = i == 255 ? 0 : from_palette(o->palette[i], p->h > 576);
    const BD_PG_RLE_ELEM *run = o->img;
    for (int y = 0; y < o->h; y++) {
        uint32_t *to = p->back + (size_t) (o->y + y) * p->w + o->x;
        for (int x = 0; x < o->w; run++) {
            // A run without pixels marks the end of a line; libbluray does not let images with missing pixels through
            int n = run->len > o->w - x ? o->w - x : run->len;
            uint32_t c = colors[run->color & 255];
            for (int i = 0; i < n; i++) to[x + i] = c;
            x += n;
        }
    }
}

static void on_yuv(void *handle, const BD_OVERLAY *o) {
    if (!o || o->plane != BD_OVERLAY_IG) return;
    plane *p = &planes[BD_OVERLAY_IG];
    switch (o->cmd) {
        case BD_OVERLAY_INIT: plane_init(p, o->w, o->h); break;
        case BD_OVERLAY_CLEAR: if (p->back) plane_fill(p, 0, 0, p->w, p->h); break;
        case BD_OVERLAY_CLOSE:
        case BD_OVERLAY_HIDE: if (p->back) { plane_fill(p, 0, 0, p->w, p->h); plane_flush(p); } break;
        case BD_OVERLAY_WIPE: if (p->back) plane_fill(p, o->x, o->y, o->w, o->h); break;
        case BD_OVERLAY_DRAW: plane_draw(p, o); break;
        case BD_OVERLAY_FLUSH: if (p->back) plane_flush(p); break;
    }
}

// ==================== The video under the menu ====================

// The stream is cut into parts: inside one the timestamps do not jump, each is a separate item of the player
#define CUT_STEP 4
static uint8_t ring[RING_SIZE];
static int64_t ring_in, ring_out;
static struct { int64_t start, end; } parts[MAX_PARTS];  // end < 0 while the part is being written
static int part = -1, first_part;                        // parts before the first one have been dropped
static int reading;                                      // the last part the player has come to
static int drained = -1;                                 // the player has shown everything up to this part

static void end_part_locked(void) {
    if (part >= 0 && parts[part % MAX_PARTS].end < 0) parts[part % MAX_PARTS].end = ring_in;
}

/** @param cut drop what has not been shown yet: the disc has jumped */
static void new_part(int cut) {
    pthread_mutex_lock(&lock);
    // A part without data yet is used again, unless the player has already been told that it is over
    int empty = part >= 0 && parts[part % MAX_PARTS].end < 0 && parts[part % MAX_PARTS].start == ring_in;
    // A disc often jumps twice at once: there is nothing more to drop, and the player already reads this part
    if (empty && part == first_part) cut = 0;
    end_part_locked();
    if (cut) {
        // The player opens the next part ahead. The number of this one is another, or its beginning would go to the
        // source that is about to be thrown away
        part += CUT_STEP;
        first_part = part;
        ring_out = ring_in;
    } else if (!empty) part++;
    parts[part % MAX_PARTS].start = ring_in;
    parts[part % MAX_PARTS].end = -1;
    post_locked(MSG_PART, part, cut, 0, 0);
    pthread_mutex_unlock(&lock);
}

static void append(const uint8_t *data, int size) {
    pthread_mutex_lock(&lock);
    int at = (int) (ring_in % RING_SIZE), n = size < RING_SIZE - at ? size : RING_SIZE - at;
    memcpy(ring + at, data, n);
    memcpy(ring, data + n, size - n);
    ring_in += size;
    pthread_cond_broadcast(&changed);
    pthread_mutex_unlock(&lock);
}

// ==================== The nav thread ====================

static struct { int type, a, b; } commands[32];
static unsigned cmd_in, cmd_out;

static char java_home[PATH_MAX], language[8], country[8];

static void on_log(const char *text) { __android_log_write(ANDROID_LOG_INFO, "DiscMenu", text); }

typedef struct {
    BLURAY *bd;
    uint32_t playlist;
    BLURAY_TITLE_INFO *info;     // of the current playlist
    int is_film, film_sent;      // the ordinary player takes this playlist
    int64_t film_start;          // -1 until the disc has chosen the place to start from
    int64_t film_at;             // when it last changed the place, sound or subtitles
    int hold;                    // the ordinary player is at work
    int skip;                    // the rest of a film is read only for the disc to see its end
    int ended;                   // the last playlist has ended by itself: the next one does not cut it
    int waiting; int64_t wait_until; // for the player to show this part to the end
    int64_t still_until;         // 0 is no still, INT64_MAX is a still without an end
    int audio, subtitle, subtitle_on, subtitle_off; // off is a choice of the viewer, not the state at the start
    int touched;                 // the viewer has pressed something
    int is_java;
    int film_done;               // what the disc shows after a film before its menu, credits of the dub, is skipped
} navigator;

static int64_t unique_ticks(const BLURAY_TITLE_INFO *t) {
    int64_t sum = 0;
    for (uint32_t i = 0; i < t->clip_count; i++) {
        int seen = 0;
        // A menu is one short clip repeated hundreds of times
        for (uint32_t j = 0; j < i && !seen; j++) {
            seen = !strcmp(t->clips[i].clip_id, t->clips[j].clip_id) && t->clips[i].in_time == t->clips[j].in_time;
        }
        if (!seen) sum += (int64_t) (t->clips[i].out_time - t->clips[i].in_time);
    }
    return sum;
}

static int pid_of(const BLURAY_STREAM_INFO *streams, int count, int number) {
    return streams && number >= 1 && number <= count ? streams[number - 1].pid : 0;
}

/** Returns whether the data read before this event belongs to what has been left. */
static int handle(navigator *n, const BD_EVENT *e) {
    switch (e->event) {
        case BD_EVENT_PLAYLIST:
            LOG("playlist %u", e->param);
            if (n->info) bd_free_title_info(n->info);
            n->playlist = e->param;
            n->info = bd_get_playlist_info(n->bd, e->param, 0);
            n->is_film = n->info && unique_ticks(n->info) >= FILM_TICKS;
            n->film_sent = 0;
            n->film_start = -1;
            n->skip = 0;
            n->waiting = -1;
            n->still_until = 0;
            new_part(!n->ended);
            n->ended = 0;
            return 1;
        case BD_EVENT_PLAYITEM:
            new_part(0);
            return 0;
        case BD_EVENT_SEEK:
            n->film_start = -1;
            n->waiting = -1;
            n->still_until = 0;
            if (!n->skip) new_part(1);
            return 1;
        case BD_EVENT_DISCONTINUITY:
            new_part(0);
            return 0;
        case BD_EVENT_PLAYLIST_STOP:
            n->waiting = -1;
            n->still_until = 0;
            new_part(1);
            return 1;
        case BD_EVENT_END_OF_TITLE:
            n->ended = 1;
            n->skip = 0;
            return 0;
        case BD_EVENT_STILL:
            post(MSG_STILL, e->param, 0, 0, 0);
            return 0;
        case BD_EVENT_STILL_TIME:
            if (!n->still_until) {
                pthread_mutex_lock(&lock);
                end_part_locked(); // otherwise the player waits for more and never shows the last frame
                if (part >= 0) post_locked(MSG_DRAIN, part, 0, 0, 0);
                pthread_cond_broadcast(&changed);
                pthread_mutex_unlock(&lock);
                n->still_until = e->param ? now_ms() + e->param * 1000LL : INT64_MAX;
            }
            return 0;
        case BD_EVENT_TITLE: {
            const BLURAY_DISC_INFO *disc = bd_get_disc_info(n->bd);
            const BLURAY_TITLE *title = e->param == BLURAY_TITLE_FIRST_PLAY ? disc->first_play
                : e->param <= disc->num_titles && disc->titles ? disc->titles[e->param] : NULL;
            n->is_java = title && title->bdj;
            return 0;
        }
        case BD_EVENT_AUDIO_STREAM:
            n->audio = (int) e->param;
            n->film_at = now_ms();
            return 0;
        case BD_EVENT_PG_TEXTST_STREAM:
            n->subtitle = (int) e->param;
            n->film_at = now_ms();
            return 0;
        case BD_EVENT_PG_TEXTST:
            n->film_at = now_ms();
            // Discs also set this on their own at the start, that says nothing about the wish of the viewer
            n->subtitle_off = !e->param && (n->subtitle_off || (n->subtitle_on && n->touched));
            n->subtitle_on = (int) e->param;
            return 0;
        case BD_EVENT_ENCRYPTED: post(MSG_FAILED, FAIL_ENCRYPTED, 0, 0, 0); return 0;
        case BD_EVENT_ERROR:
            LOG("error %u", e->param);
            post(MSG_FAILED, FAIL_PLAY, 0, 0, 0);
            n->hold = 1;
            return 0;
        default: return 0;
    }
}

/** The disc sees only the last second of the playlist, the player shows nothing of it. */
static void go_to_end(navigator *n) {
    n->skip = 1;
    n->ended = 0;
    n->waiting = -1;
    new_part(1);
    bd_seek_time(n->bd, n->info->duration > END_TICKS ? n->info->duration - END_TICKS : 0);
}

/** A logo or a warning: a short video without buttons. A video that repeats itself is the background of a menu. */
static int is_intro(const navigator *n) {
    if (!n->info || n->is_film || n->skip || n->ended || n->still_until || !bd_get_title_size(n->bd)) return 0;
    if (unique_ticks(n->info) < (int64_t) n->info->duration / 2) return 0;
    // Buttons inside the video are known only after it has been read
    for (uint32_t i = 0; i < n->info->clip_count; i++) if (n->info->clips[i].ig_stream_count) return 0;
    pthread_mutex_lock(&lock);
    const plane *p = &planes[BD_OVERLAY_IG];
    size_t i = 0, size = p->front ? (size_t) p->w * p->h : 0;
    while (i < size && !p->front[i]) i++;
    pthread_mutex_unlock(&lock);
    return i == size;
}

static void run_command(navigator *n, int type, int a, int b) {
    if (type != CMD_FILM_DONE) {
        n->touched = 1;
        n->film_done = 0; // what comes next is the choice of the viewer
    }
    // Discs mostly forbid to skip these, or do not listen at all
    if ((type == CMD_CLICK || (type == CMD_KEY && a == BD_VK_ENTER)) && is_intro(n)) {
        LOG("playlist %u is skipped", n->playlist);
        go_to_end(n);
        return;
    }
    switch (type) {
        case CMD_KEY: bd_user_input(n->bd, -1, (uint32_t) a); break;
        case CMD_MENU: bd_menu_call(n->bd, -1); break;
        case CMD_CLICK:
        {
            int over = bd_mouse_select(n->bd, -1, (uint16_t) a, (uint16_t) b);
            // A Java menu does not say what is under the pointer, and most of them ignore it: the selected button is pressed
            if (n->is_java) bd_user_input(n->bd, -1, BD_VK_ENTER);
            else if (over > 0) bd_user_input(n->bd, -1, BD_VK_MOUSE_ACTIVATE);
        }
            break;
        case CMD_FILM_DONE:
            n->hold = 0;
            if (!n->film_sent) break; // the disc has gone to another playlist by itself
            n->is_film = 0;
            go_to_end(n);
            n->film_done = 1;
            break;
    }
}

static void send_film(navigator *n) {
    const BLURAY_CLIP_INFO *clip = n->info->clip_count ? &n->info->clips[0] : NULL;
    int audio = clip ? pid_of(clip->audio_streams, clip->audio_stream_count, n->audio) : 0;
    int subtitle = clip && n->subtitle_on ? pid_of(clip->pg_streams, clip->pg_stream_count, n->subtitle) : n->subtitle_off ? -1 : 0;
    LOG("film %u from %lld s, audio %x, subtitles %x", n->playlist, (long long) n->film_start / 90000, audio, subtitle);
    n->film_sent = 1;
    n->hold = 1;
    pthread_mutex_lock(&lock);
    end_part_locked(); // the player of the menu has left it, the menu begins with a new one
    pthread_mutex_unlock(&lock);
    post(MSG_FILM, n->playlist, n->film_start / 90, audio, subtitle);
}

/** Returns how long to wait before the next step, in ms. */
static int step(navigator *n) {
    static uint8_t unit[UNIT];
    BD_EVENT e;
    while (bd_get_event(n->bd, &e)) handle(n, &e);
    if (n->hold) return 100;
    if (n->film_done && !n->skip && !n->ended && n->info && bd_get_title_size(n->bd)) {
        if (is_intro(n)) go_to_end(n);
        else n->film_done = 0;
    }

    if (n->waiting >= 0) {
        pthread_mutex_lock(&lock);
        int done = drained >= n->waiting;
        pthread_mutex_unlock(&lock);
        if (!done && now_ms() < n->wait_until) return 20;
        n->waiting = -1;
    } else if (n->still_until) {
        if (now_ms() < n->still_until) {
            // The menu of an HDMV disc lives while the picture stands
            if (bd_read_ext(n->bd, unit, 0, &e) >= 0 && e.event) handle(n, &e);
            return 20;
        }
        n->still_until = 0;
        bd_read_skip_still(n->bd);
    } else if (!n->skip && !n->is_film) {
        pthread_mutex_lock(&lock);
        // One step may add a few parts
        int full = ring_in - ring_out + UNIT > RING_SIZE || part - (reading > first_part ? reading : first_part) > MAX_PARTS - 8;
        pthread_mutex_unlock(&lock);
        uint64_t size = bd_get_title_size(n->bd);
        if (size && bd_tell(n->bd) >= size && !n->ended) {
            // The next read tells the disc that the playlist is over, but the player has not shown its end yet
            pthread_mutex_lock(&lock);
            end_part_locked();
            n->waiting = part;
            post_locked(MSG_DRAIN, part, 0, 0, 0);
            pthread_mutex_unlock(&lock);
            n->wait_until = now_ms() + DRAIN_TIMEOUT_MS;
            return 0;
        }
        if (full) return 20;
    }

    int64_t time = (int64_t) bd_tell_time(n->bd);
    e.event = BD_EVENT_NONE;
    int read = bd_read_ext(n->bd, unit, UNIT, &e);
    int idle = e.event == BD_EVENT_IDLE || e.event == BD_EVENT_STILL_TIME;
    if (e.event) handle(n, &e);
    if (read < 0) {
        if (e.event == BD_EVENT_NONE) { LOG("read failed"); return 100; }
        return 0;
    }
    int left = 0;
    while (bd_get_event(n->bd, &e)) {
        left |= handle(n, &e);
        idle |= e.event == BD_EVENT_IDLE; // it comes through the queue
    }
    if (read > 0 && !left) {
        if (n->is_film) {
            if (n->film_start < 0) { n->film_start = time; n->film_at = now_ms(); }
            if (now_ms() - n->film_at > FILM_QUIET_MS) send_film(n);
            return 20;
        }
        if (!n->skip) append(unit, read);
    }
    // Without a pause the lock of libbluray is almost never free for the Java program that starts at this time
    return idle || (read == 0 && n->ended) ? 20 : 0;
}

static void *run_nav(void *unused) {
    if (getenv("DDD_BD_DEBUG")) bd_set_debug_mask(DBG_BLURAY | DBG_BDJ | DBG_HDMV | DBG_CRIT);
    else bd_set_debug_mask(DBG_CRIT);
    bd_set_debug_handler(on_log);
    static navigator n = { .waiting = -1, .film_start = -1 };
    BLURAY *bd = n.bd = bd_init();
    if (!bd) { post(MSG_FAILED, FAIL_OPEN, 0, 0, 0); return NULL; }
    if (*java_home) bd_set_player_setting_str(bd, BLURAY_PLAYER_JAVA_HOME, java_home);
    if (!bd_open_files(bd, NULL, open_dir, open_file)) { post(MSG_FAILED, FAIL_OPEN, 0, 0, 0); return NULL; }
    const BLURAY_DISC_INFO *info = bd_get_disc_info(bd);
    LOG("titles %u, bdj %d, jvm %d, handled %d, first play %d, top menu %d", info->num_titles, info->bdj_detected,
        info->libjvm_detected, info->bdj_handled, info->first_play_supported, info->top_menu_supported);
    if (info->bdj_detected && !info->bdj_handled) { post(MSG_FAILED, FAIL_JAVA, 0, 0, 0); return NULL; }
    if (!info->bluray_detected || !(info->first_play_supported || info->top_menu_supported) || info->no_menu_support) {
        post(MSG_FAILED, FAIL_NO_MENU, 0, 0, 0);
        return NULL;
    }
    bd_set_player_setting_str(bd, BLURAY_PLAYER_SETTING_MENU_LANG, language);
    bd_set_player_setting_str(bd, BLURAY_PLAYER_SETTING_AUDIO_LANG, language);
    bd_set_player_setting_str(bd, BLURAY_PLAYER_SETTING_PG_LANG, language);
    bd_set_player_setting_str(bd, BLURAY_PLAYER_SETTING_COUNTRY_CODE, country);
    bd_register_overlay_proc(bd, NULL, on_yuv);
    bd_register_argb_overlay_proc(bd, NULL, on_argb, NULL);
    bd_get_event(bd, NULL);
    if (!bd_play(bd)) { post(MSG_FAILED, FAIL_PLAY, 0, 0, 0); return NULL; }
    post(MSG_READY, 0, 0, 0, 0);

    for (;;) {
        int pause = step(&n);
        pthread_mutex_lock(&lock);
        if (pause && cmd_out == cmd_in) wait_ms(pause);
        int type = -1, a = 0, b = 0;
        if (cmd_out != cmd_in) {
            type = commands[cmd_out % 32].type;
            a = commands[cmd_out % 32].a;
            b = commands[cmd_out % 32].b;
            cmd_out++;
        }
        pthread_mutex_unlock(&lock);
        if (type >= 0) run_command(&n, type, a, b);
    }
}

// ==================== JNI ====================

#define JNI(type, name) JNIEXPORT type JNICALL Java_top_rootu_dddplayer_disc_DiscMenuEngine_##name

static void copy_string(JNIEnv *env, jstring from, char *to, size_t size) {
    const char *s = (*env)->GetStringUTFChars(env, from, NULL);
    snprintf(to, size, "%s", s ? s : "");
    if (s) (*env)->ReleaseStringUTFChars(env, from, s);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    pthread_condattr_t clock;
    pthread_condattr_init(&clock);
    pthread_condattr_setclock(&clock, CLOCK_MONOTONIC);
    pthread_cond_init(&changed, &clock);
    return JNI_VERSION_1_6;
}

/** @param java the folder with "jre" and the jars, or empty: without it only HDMV menus work */
JNI(void, nativeStart)(JNIEnv *env, jobject self, jstring java, jstring data, jstring cache, jstring lang, jstring region) {
    char dir[PATH_MAX], text[2 * PATH_MAX + 128];
    copy_string(env, lang, language, sizeof language);
    copy_string(env, region, country, sizeof country);
    copy_string(env, data, dir, sizeof dir);
    setenv("LIBBLURAY_PERSISTENT_ROOT", dir, 1);
    copy_string(env, cache, dir, sizeof dir);
    setenv("LIBBLURAY_CACHE_ROOT", dir, 1);
    snprintf(text, sizeof text, "-Djava.io.tmpdir=%s -XX:-UsePerfData -XX:ErrorFile=%s/jvm-error.log", dir, dir);
    setenv("JAVA_TOOL_OPTIONS", text, 1);
    copy_string(env, java, dir, sizeof dir);
    if (*dir) {
        snprintf(text, sizeof text, "%s/", dir);
        setenv("LIBBLURAY_CP", text, 1);
        snprintf(java_home, sizeof java_home, "%.4000s/jre", dir);
        load_java(java_home);
    }

    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, 8 * 1024 * 1024); // it becomes the main thread of the Java machine
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    pthread_t thread;
    pthread_create(&thread, &attr, run_nav, NULL);
}

/** Waits up to a second for a message. [out] gets its type and four numbers, the path of a file is returned. */
JNI(jstring, nativeNext)(JNIEnv *env, jobject self, jlongArray out) {
    char path[sizeof request.path] = "";
    message m = { MSG_NONE, 0, 0, 0, 0 };
    pthread_mutex_lock(&lock);
    if (msg_in == msg_out) wait_ms(900);
    if (msg_in != msg_out) {
        m = messages[msg_out++ % 256];
        if (m.type == MSG_LIST || m.type == MSG_OPEN) memcpy(path, request.path, sizeof path);
    }
    pthread_mutex_unlock(&lock);
    jlong values[5] = { m.type, m.a, m.b, m.c, m.d };
    (*env)->SetLongArrayRegion(env, out, 0, 5, values);
    return m.type == MSG_LIST || m.type == MSG_OPEN ? (*env)->NewStringUTF(env, path) : NULL;
}

/** The answer to a request about a file: a negative [result] is a failure. */
JNI(void, nativeReply)(JNIEnv *env, jobject self, jlong result, jlong size, jbyteArray data, jstring names) {
    char *list = NULL;
    if (names) {
        const char *s = (*env)->GetStringUTFChars(env, names, NULL);
        list = s ? strdup(s) : NULL;
        if (s) (*env)->ReleaseStringUTFChars(env, names, s);
    }
    // The one who asked waits for the answer, so the buffer is not touched by anyone else
    if (data && result > 0) (*env)->GetByteArrayRegion(env, data, 0, (jsize) result, (jbyte *) request.buffer);
    pthread_mutex_lock(&lock);
    request.result = result;
    request.size = size;
    request.names = list;
    request.waiting = 0;
    pthread_cond_broadcast(&changed);
    pthread_mutex_unlock(&lock);
}

JNI(void, nativeCommand)(JNIEnv *env, jobject self, jint type, jint a, jint b) {
    pthread_mutex_lock(&lock);
    if (cmd_in - cmd_out < 32) {
        commands[cmd_in % 32].type = type;
        commands[cmd_in % 32].a = a;
        commands[cmd_in % 32].b = b;
        cmd_in++;
    }
    pthread_cond_broadcast(&changed);
    pthread_mutex_unlock(&lock);
}

JNI(void, nativeDrained)(JNIEnv *env, jobject self, jint number) {
    pthread_mutex_lock(&lock);
    if (number > drained) drained = number;
    pthread_cond_broadcast(&changed);
    pthread_mutex_unlock(&lock);
}

/** Bytes of a part: -1 at its end, 0 when there is nothing yet after a short wait. */
JNI(jint, nativeRead)(JNIEnv *env, jobject self, jint number, jbyteArray buffer, jint offset, jint length) {
    pthread_mutex_lock(&lock);
    jint result = 0;
    int newest = part;
    for (int attempt = 0; attempt < 2; attempt++) {
        if (number < first_part) { result = -1; break; }
        // The player has left a part that it cannot play, and nobody else takes its bytes: without a place the next one never begins
        if (number > part && drained >= part) ring_out = ring_in;
        if (number <= part) {
            if (number > reading) reading = number;
            int64_t start = parts[number % MAX_PARTS].start, end = parts[number % MAX_PARTS].end;
            if (ring_out < start) ring_out = start; // the rest of a part that was left by the player
            int64_t ready = (end < 0 ? ring_in : end) - ring_out;
            if (ready > 0) {
                int at = (int) (ring_out % RING_SIZE);
                int64_t n = length < ready ? length : ready;
                if (n > RING_SIZE - at) n = RING_SIZE - at;
                (*env)->SetByteArrayRegion(env, buffer, offset, (jsize) n, (const jbyte *) ring + at);
                ring_out += n;
                pthread_cond_broadcast(&changed);
                result = (jint) n;
                break;
            }
            if (end >= 0) { result = -1; break; }
        }
        if (attempt == 0) wait_ms(100);
        // The player may have left this part while it waited, and the bytes would be lost for the one who asks again
        if (number > newest) break;
    }
    pthread_mutex_unlock(&lock);
    return result;
}

/** The size of the menu: width << 32 | height, 0 when there is none yet. */
JNI(jlong, nativePictureSize)(JNIEnv *env, jobject self) {
    pthread_mutex_lock(&lock);
    plane *p = planes[1].front ? &planes[1] : &planes[2];
    jlong size = p->front ? (jlong) p->w << 32 | p->h : 0;
    pthread_mutex_unlock(&lock);
    return size;
}

/** Draws the menu. [background] is for a menu without video: the disc's own picture goes behind it. */
JNI(jboolean, nativePicture)(JNIEnv *env, jobject self, jobject bitmap, jboolean background) {
    AndroidBitmapInfo info;
    void *pixels;
    if (AndroidBitmap_getInfo(env, bitmap, &info) || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels)) return JNI_FALSE;
    pthread_mutex_lock(&lock);
    plane *menu = &planes[1], *back = &planes[2];
    int has_menu = menu->front && menu->w == (int) info.width && menu->h == (int) info.height;
    int has_back = background && back->front && back->w == (int) info.width && back->h == (int) info.height;
    for (uint32_t y = 0; y < info.height; y++) {
        uint32_t *to = (uint32_t *) ((char *) pixels + (size_t) y * info.stride);
        const uint32_t *top = has_menu ? menu->front + (size_t) y * info.width : NULL;
        const uint32_t *under = has_back ? back->front + (size_t) y * info.width : NULL;
        if (!under) {
            if (top) memcpy(to, top, info.width * 4);
            else memset(to, 0, info.width * 4);
            continue;
        }
        for (uint32_t x = 0; x < info.width; x++) {
            uint32_t a = top ? top[x] : 0, b = under[x], rest = 255 - (a >> 24), c = 0;
            for (int s = 0; s < 32; s += 8) c |= ((a >> s & 255) + ((b >> s & 255) * rest + 127) / 255) << s;
            to[x] = c;
        }
    }
    pthread_mutex_unlock(&lock);
    AndroidBitmap_unlockPixels(env, bitmap);
    return JNI_TRUE;
}
