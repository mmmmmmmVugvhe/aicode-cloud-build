#define _GNU_SOURCE
#include <arpa/inet.h>
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <fnmatch.h>
#include <limits.h>
#include <poll.h>
#include <pthread.h>
#include <regex.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stddef.h>
#include <sys/inotify.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include "rstokens.h"

#define VERSION "8.1.1-memory"
#define NGRAM 2048u
#define GBYTES (NGRAM / 8)
#define MAX_FILE (256u * 1024u * 1024u)
#define MAX_PACKET (64u * 1024u * 1024u)
#define MASK (IN_MODIFY | IN_CLOSE_WRITE | IN_CREATE | IN_DELETE | IN_MOVED_FROM | IN_MOVED_TO | IN_ATTRIB | IN_DELETE_SELF | IN_MOVE_SELF | IN_ONLYDIR | IN_DONT_FOLLOW)

static char root[PATH_MAX];
static volatile sig_atomic_t stopping;
static int ifd = -1, listenfd = -1, failures, read_errors, watch_failures;
static uint64_t generation, updates;
static double started, cold_seconds;
static int startup_fd = -1;
static uid_t kernel_uid = (uid_t)-1;

typedef struct {
    dev_t device;
    ino_t inode;
    off_t size;
    struct timespec modified, changed;
} source_version;

typedef struct {
    char *path, *folded_path;
    unsigned char *grams;
    size_t size;
    source_version version;
    int alive, text, error, pending;
    double recheck_until;
} file_t;
static file_t *files;
static size_t nf, fcap, words;
static uint32_t *path_slots;
static size_t path_capacity;
static uint64_t *inverted;
static uint32_t populations[NGRAM];
static size_t *order, no;
static int order_dirty;
static char **watchpaths;
static size_t nw;
static char **rules;
static size_t nrules;
static source_version rules_version;
static int rules_present;
static uint32_t *recent;
static size_t nrecent, recent_cap;

static double now(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec + t.tv_nsec / 1e9;
}
static void *allocate(size_t n) {
    void *p = calloc(n ? n : 1, 1);
    if (!p) { perror("rslive calloc"); exit(2); }
    return p;
}
static char *duplicate(const char *s) {
    char *p = strdup(s);
    if (!p) { perror("rslive strdup"); exit(2); }
    return p;
}
static unsigned char lower(unsigned char c) { return c >= 'A' && c <= 'Z' ? c + 32 : c; }
static uint64_t hash_path(const char *s) {
    uint64_t h = UINT64_C(14695981039346656037);
    for (; *s; s++) { h ^= (unsigned char)*s; h *= UINT64_C(1099511628211); }
    return h;
}
static unsigned gram(const unsigned char *p) {
    uint32_t v = (uint32_t)lower(p[0]) * 0x1e35a7bdu;
    v ^= (uint32_t)lower(p[1]) * 0x9e3779b1u;
    v ^= (uint32_t)lower(p[2]) * 0x85ebca6bu;
    v ^= v >> 16;
    return v & (NGRAM - 1);
}
static int fullpath(char *out, const char *rel) {
    int n = snprintf(out, PATH_MAX, "%s%s%s", root, *rel ? "/" : "", rel);
    return n >= 0 && n < PATH_MAX;
}
static int prefix(const char *path, const char *dir) {
    size_t n = strlen(dir);
    return !n || (!strncmp(path, dir, n) && (path[n] == 0 || path[n] == '/'));
}
static int component(const char *path, const char *pattern) {
    char copy[PATH_MAX];
    snprintf(copy, sizeof copy, "%s", path);
    char *save = NULL;
    for (char *p = strtok_r(copy, "/", &save); p; p = strtok_r(NULL, "/", &save))
        if (!fnmatch(pattern, p, 0)) return 1;
    return 0;
}
static int ignored(const char *rel, int dir) {
    const char *base = strrchr(rel, '/');
    base = base ? base + 1 : rel;
    if (*base == '.') return 1;
    static const char *skip[] = {"node_modules", "__pycache__", "build", "bin", "obj", "assets", "res", "generated", "decompile", "smali", "backup", NULL};
    if (dir) for (int i = 0; skip[i]; i++) if (!strcmp(base, skip[i])) return 1;
    for (size_t i = 0; i < nrules; i++) {
        char pattern[PATH_MAX];
        snprintf(pattern, sizeof pattern, "%s", rules[i]);
        size_t n = strlen(pattern);
        int onlydir = n && pattern[n - 1] == '/';
        if (onlydir) pattern[--n] = 0;
        if (onlydir && !dir) continue;
        if (strchr(pattern, '/')) {
            if (pattern[0] == '/') memmove(pattern, pattern + 1, strlen(pattern));
            if (!fnmatch(pattern, rel, FNM_PATHNAME) || prefix(rel, pattern)) return 1;
        } else if (component(rel, pattern)) return 1;
    }
    return 0;
}
static int extension_ok(const char *path) {
    const char *b = strrchr(path, '/');
    b = b ? b + 1 : path;
    if (!strcmp(b, "Makefile") || !strcmp(b, "LICENSE")) return 1;
    const char *e = strrchr(b, '.');
    if (!e) return 0;
    static const char *ext[] = {"c","h","cc","cpp","cxx","hpp","cs","py","js","mjs","cjs","ts","tsx","jsx","lua","java","kt","kts","go","rs","php","sh","bash","md","txt","json","xml","yml","yaml","ini","cfg","conf","proto","sql","gradle","properties","toml","html","htm","css","scss","bat","ps1","smali",NULL};
    for (int i = 0; ext[i]; i++) if (!strcasecmp(e + 1, ext[i])) return 1;
    return 0;
}
static source_version version_of(const struct stat *st);
static int same_version(source_version a, source_version b);
static void load_rules(void) {
    for (size_t i = 0; i < nrules; i++) free(rules[i]);
    free(rules); rules = NULL; nrules = 0;
    char path[PATH_MAX];
    if (!fullpath(path, ".rsignore")) return;
    struct stat st;
    rules_present = !lstat(path, &st);
    if (rules_present) rules_version = version_of(&st);
    FILE *f = fopen(path, "r");
    if (!f) { if (errno != ENOENT) failures++; return; }
    char *line = NULL; size_t cap = 0;
    while (getline(&line, &cap, f) >= 0) {
        char *p = line;
        while (*p && isspace((unsigned char)*p)) p++;
        size_t n = strlen(p);
        while (n && isspace((unsigned char)p[n - 1])) p[--n] = 0;
        if (!n || *p == '#') continue;
        char **v = realloc(rules, (nrules + 1) * sizeof(*v));
        if (!v) { perror("rules"); exit(2); }
        rules = v; rules[nrules++] = duplicate(p);
    }
    free(line); fclose(f);
}
static void index_paths(void) {
    size_t cap = 2048;
    while (cap < nf * 2) cap *= 2;
    free(path_slots); path_slots = allocate(cap * sizeof(*path_slots)); path_capacity = cap;
    for (size_t i = 0; i < nf; i++) {
        size_t at = hash_path(files[i].path) & (cap - 1);
        while (path_slots[at]) at = (at + 1) & (cap - 1);
        path_slots[at] = (uint32_t)i + 1;
    }
}
static ssize_t lookup(const char *path) {
    if (!path_capacity) return -1;
    size_t at = hash_path(path) & (path_capacity - 1);
    while (path_slots[at]) {
        size_t id = path_slots[at] - 1;
        if (!strcmp(files[id].path, path)) return (ssize_t)id;
        at = (at + 1) & (path_capacity - 1);
    }
    return -1;
}
static void grow(void) {
    size_t nc = fcap ? fcap * 2 : 1024;
    file_t *v = realloc(files, nc * sizeof(*v));
    if (!v) { perror("files"); exit(2); }
    files = v; memset(files + fcap, 0, (nc - fcap) * sizeof(*files));
    size_t newwords = (nc + 63) / 64;
    if (inverted) {
        uint64_t *b = allocate((size_t)NGRAM * newwords * sizeof(*b));
        for (unsigned g = 0; g < NGRAM; g++) memcpy(b + g * newwords, inverted + g * words, words * sizeof(*b));
        free(inverted); inverted = b;
    }
    words = newwords; fcap = nc;
}
static size_t add_file(const char *rel) {
    ssize_t old = inverted ? lookup(rel) : -1;
    if (old >= 0) return (size_t)old;
    if (nf == fcap) grow();
    size_t id = nf++;
    files[id].path = duplicate(rel);
    files[id].folded_path = duplicate(rel);
    for (char *p = files[id].folded_path; *p; p++) *p = (char)lower((unsigned char)*p);
    files[id].alive = 1;
    if (path_capacity) {
        if (nf * 2 >= path_capacity) index_paths();
        else {
            size_t at = hash_path(rel) & (path_capacity - 1);
            while (path_slots[at]) at = (at + 1) & (path_capacity - 1);
            path_slots[at] = (uint32_t)id + 1;
        }
    }
    order_dirty = 1;
    return id;
}
static void watch_dir(const char *rel) {
    char path[PATH_MAX];
    if (!fullpath(path, rel)) { failures++; return; }
    int wd = inotify_add_watch(ifd, path, MASK);
    if (wd < 0) {
        if (errno != ENOENT) { fprintf(stderr, "rslive: watch %s: %s\n", path, strerror(errno)); watch_failures++; }
        return;
    }
    if ((size_t)wd >= nw) {
        size_t n = (size_t)wd + 1024;
        char **v = realloc(watchpaths, n * sizeof(*v));
        if (!v) { perror("watchpaths"); exit(2); }
        watchpaths = v; memset(watchpaths + nw, 0, (n - nw) * sizeof(*v)); nw = n;
    }
    free(watchpaths[wd]); watchpaths[wd] = duplicate(rel);
}
static source_version version_of(const struct stat *st) {
    return (source_version){st->st_dev, st->st_ino, st->st_size, st->st_mtim, st->st_ctim};
}
static int same_version(source_version a, source_version b) {
    return a.device == b.device && a.inode == b.inode && a.size == b.size &&
        a.modified.tv_sec == b.modified.tv_sec && a.modified.tv_nsec == b.modified.tv_nsec &&
        a.changed.tv_sec == b.changed.tv_sec && a.changed.tv_nsec == b.changed.tv_nsec;
}
static int read_source_once(const char *rel, char **data, size_t *length, source_version *version) {
    char path[PATH_MAX];
    if (!fullpath(path, rel)) { errno = ENAMETOOLONG; return -1; }
    int fd = open(path, O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return -1;
    struct stat before, after;
    if (fstat(fd, &before)) {
        int saved = errno; close(fd); errno = saved; return -1;
    }
    if (!S_ISREG(before.st_mode) || before.st_size < 0 || (uint64_t)before.st_size > MAX_FILE) {
        close(fd); errno = EFBIG; return -1;
    }
    size_t size = (size_t)before.st_size, n = 0;
    char *p = allocate(size + 1);
    while (n < size) {
        ssize_t r = read(fd, p + n, size - n);
        if (r < 0 && errno == EINTR) continue;
        if (r < 0) {
            int saved = errno; free(p); close(fd); errno = saved; return -1;
        }
        if (!r) break;
        n += (size_t)r;
    }
    if (fstat(fd, &after)) {
        int saved = errno; free(p); close(fd); errno = saved; return -1;
    }
    int ok = n == size && same_version(version_of(&before), version_of(&after));
    close(fd);
    if (!ok) { free(p); errno = EAGAIN; return -1; }
    *data = p; *length = n;
    if (version) *version = version_of(&after);
    return 0;
}
static int read_source(const char *rel, char **data, size_t *length, source_version *version) {
    for (int attempt = 0;; attempt++) {
        if (!read_source_once(rel, data, length, version)) return 0;
        if (errno != EAGAIN || attempt >= 4) return -1;
        usleep(500);
    }
}
static void replace_grams(size_t id, unsigned char *bits) {
    file_t *f = files + id;
    for (unsigned byte = 0; byte < GBYTES; byte++) {
        unsigned old = f->grams ? f->grams[byte] : 0;
        unsigned current = bits ? bits[byte] : 0;
        unsigned diff = old ^ current;
        while (diff) {
            unsigned b = (unsigned)__builtin_ctz(diff);
            unsigned g = byte * 8 + b;
            uint64_t mask = UINT64_C(1) << (id & 63);
            uint64_t *target = inverted + (size_t)g * words + id / 64;
            if (current & (1u << b)) {
                __atomic_fetch_or(target, mask, __ATOMIC_RELAXED);
                __atomic_fetch_add(populations + g, 1u, __ATOMIC_RELAXED);
            } else {
                __atomic_fetch_and(target, ~mask, __ATOMIC_RELAXED);
                __atomic_fetch_sub(populations + g, 1u, __ATOMIC_RELAXED);
            }
            diff &= diff - 1;
        }
    }
    free(f->grams); f->grams = bits;
}
static void refresh_file(size_t id) {
    file_t *f = files + id;
    char *data = NULL; size_t n = 0;
    rt_remove((uint32_t)id);
    if (f->error) { __atomic_fetch_sub(&read_errors, 1, __ATOMIC_RELAXED); f->error = 0; }
    if (read_source(f->path, &data, &n, &f->version)) {
        if (errno != ENOENT && errno != ELOOP && errno != EFBIG) {
            fprintf(stderr, "rslive: read %s: %s\n", f->path, strerror(errno));
            f->error = 1; __atomic_fetch_add(&read_errors, 1, __ATOMIC_RELAXED);
        }
        replace_grams(id, NULL); f->alive = 0; f->text = 0;
        __atomic_store_n(&order_dirty, 1, __ATOMIC_RELAXED); return;
    }
    if (!f->alive) __atomic_store_n(&order_dirty, 1, __ATOMIC_RELAXED);
    f->alive = 1; f->size = n;
    f->text = memchr(data, 0, n) == NULL;
    unsigned char *bits = NULL;
    if (f->text) {
        bits = allocate(GBYTES);
        for (size_t i = 0; i + 2 < n; i++) {
            unsigned g = gram((unsigned char *)data + i);
            bits[g / 8] |= (unsigned char)(1u << (g & 7));
        }
    }
    replace_grams(id, bits);
    if (f->text) rt_add((uint32_t)id, data, n);
    free(data);
}
static void refresh_changed_file(size_t id) {
    refresh_file(id);
    files[id].recheck_until = now() + 1;
    if (files[id].pending) return;
    if (nrecent == recent_cap) {
        size_t cap = recent_cap ? recent_cap * 2 : 64;
        uint32_t *v = realloc(recent, cap * sizeof(*v));
        if (!v) { perror("recent paths"); exit(2); }
        recent = v; recent_cap = cap;
    }
    recent[nrecent++] = (uint32_t)id; files[id].pending = 1;
}
static void recheck_recent(void) {
    size_t kept = 0;
    double checked = now();
    for (size_t i = 0; i < nrecent; i++) {
        size_t id = recent[i]; file_t *f = files + id;
        char path[PATH_MAX]; struct stat st;
        int exists = fullpath(path, f->path) && !lstat(path, &st) && S_ISREG(st.st_mode);
        if ((exists && (!f->alive || !same_version(version_of(&st), f->version))) ||
            (!exists && f->alive)) {
            refresh_file(id); generation++; updates++;
            f->recheck_until = checked + 1;
        }
        if (checked < f->recheck_until) recent[kept++] = (uint32_t)id;
        else f->pending = 0;
    }
    nrecent = kept;
}
static int rules_changed(void) {
    char path[PATH_MAX]; struct stat st;
    if (!fullpath(path, ".rsignore")) return 0;
    int present = !lstat(path, &st);
    return present != rules_present || (present && !same_version(version_of(&st), rules_version));
}
static void remove_tree(const char *rel) {
    for (size_t i = 0; i < nf; i++) if (files[i].alive && prefix(files[i].path, rel)) {
        rt_remove((uint32_t)i);
        replace_grams(i, NULL); files[i].alive = 0; files[i].text = 0;
        if (files[i].error) { read_errors--; files[i].error = 0; }
    }
    for (size_t i = 0; i < nw; i++) if (watchpaths[i] && prefix(watchpaths[i], rel)) {
        inotify_rm_watch(ifd, (int)i);
        free(watchpaths[i]); watchpaths[i] = NULL;
    }
    order_dirty = 1;
}
static void walk(const char *rel) {
    char path[PATH_MAX];
    if (!fullpath(path, rel)) { failures++; return; }
    watch_dir(rel);
    DIR *d = opendir(path);
    if (!d) { if (errno != ENOENT) failures++; return; }
    struct dirent *ent;
    for (;;) {
        errno = 0;
        ent = readdir(d);
        if (!ent) {
            if (errno) { fprintf(stderr, "rslive: readdir %s: %s\n", path, strerror(errno)); failures++; }
            break;
        }
        if (ent->d_name[0] == '.') continue;
        char child[PATH_MAX], abs[PATH_MAX];
        int n = snprintf(child, sizeof child, "%s%s%s", rel, *rel ? "/" : "", ent->d_name);
        if (n < 0 || n >= (int)sizeof child || !fullpath(abs, child)) { failures++; continue; }
        unsigned type = ent->d_type;
        if (type == DT_UNKNOWN) {
            struct stat st;
            if (lstat(abs, &st)) { if (errno != ENOENT) failures++; continue; }
            type = S_ISDIR(st.st_mode) ? DT_DIR : S_ISREG(st.st_mode) ? DT_REG : DT_LNK;
        }
        if (type == DT_DIR && !ignored(child, 1)) walk(child);
        else if (type == DT_REG && extension_ok(child) && !ignored(child, 0)) {
            size_t id = add_file(child);
            if (inverted) refresh_changed_file(id);
        }
    }
    closedir(d);
}
static int order_cmp(const void *a, const void *b) {
    return strcmp(files[*(const size_t *)a].path, files[*(const size_t *)b].path);
}
static void sort_order(void) {
    if (!order_dirty) return;
    free(order); order = allocate((nf ? nf : 1) * sizeof(*order)); no = 0;
    for (size_t i = 0; i < nf; i++) if (files[i].alive) order[no++] = i;
    qsort(order, no, sizeof(*order), order_cmp); order_dirty = 0;
}
static size_t next_file;
static void *build_worker(void *arg) {
    (void)arg;
    for (;;) {
        size_t id = __atomic_fetch_add(&next_file, 1, __ATOMIC_RELAXED);
        if (id >= nf) break;
        refresh_file(id);
    }
    return NULL;
}
static void rebuild(void) {
    nrecent = 0;
    rt_reset();
    for (size_t i = 0; i < nf; i++) { free(files[i].path); free(files[i].folded_path); free(files[i].grams); }
    free(files); files = NULL; nf = fcap = words = 0;
    free(path_slots); path_slots = NULL; path_capacity = 0;
    free(inverted); inverted = NULL;
    free(order); order = NULL; no = 0;
    memset(populations, 0, sizeof populations);
    for (size_t i = 0; i < nw; i++) if (watchpaths[i]) { inotify_rm_watch(ifd, (int)i); free(watchpaths[i]); }
    free(watchpaths); watchpaths = NULL; nw = 0;
    close(ifd); ifd = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
    if (ifd < 0) { perror("inotify_init1"); exit(2); }
    failures = read_errors = watch_failures = 0;
    load_rules(); walk(""); index_paths();
    inverted = allocate((size_t)NGRAM * words * sizeof(*inverted));
    next_file = 0;
    pthread_t threads[4]; int n = 0;
    for (int i = 0; i < 4; i++) if (!pthread_create(threads + n, NULL, build_worker, NULL)) n++;
    if (!n) build_worker(NULL);
    for (int i = 0; i < n; i++) pthread_join(threads[i], NULL);
    order_dirty = 1; sort_order(); generation++;
}
static void drain_events(void) {
    _Alignas(struct inotify_event) char buffer[65536];
    char **dirty = NULL; size_t ndirty = 0;
    int rescan = rules_changed();
    for (;;) {
        ssize_t n = read(ifd, buffer, sizeof buffer);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        for (size_t pos = 0; pos < (size_t)n;) {
            struct inotify_event *e = (struct inotify_event *)(buffer + pos);
            pos += sizeof(*e) + e->len;
            if (e->mask & IN_Q_OVERFLOW) { rescan = 1; continue; }
            if (e->wd < 0 || (size_t)e->wd >= nw || !watchpaths[e->wd]) continue;
            if (e->mask & IN_IGNORED) { free(watchpaths[e->wd]); watchpaths[e->wd] = NULL; continue; }
            char rel[PATH_MAX];
            const char *parent = watchpaths[e->wd];
            int k = snprintf(rel, sizeof rel, "%s%s%s", parent, *parent && e->len ? "/" : "", e->len ? e->name : "");
            if (k < 0 || k >= (int)sizeof rel) { rescan = 1; continue; }
            if (!strcmp(rel, ".rsignore")) { rescan = 1; continue; }
            if ((e->mask & (IN_DELETE_SELF | IN_MOVE_SELF)) && !*parent) { rescan = 1; continue; }
            if (!e->len) continue;
            if (ignored(rel, (e->mask & IN_ISDIR) != 0)) continue;
            if (e->mask & IN_ISDIR) {
                if (e->mask & (IN_DELETE | IN_MOVED_FROM)) remove_tree(rel);
                if (e->mask & (IN_CREATE | IN_MOVED_TO)) walk(rel);
                order_dirty = 1; updates++; generation++;
            } else if (extension_ok(rel)) {
                int seen = 0;
                for (size_t i = 0; i < ndirty; i++) if (!strcmp(dirty[i], rel)) { seen = 1; break; }
                if (!seen) {
                    char **v = realloc(dirty, (ndirty + 1) * sizeof(*v));
                    if (!v) { perror("dirty paths"); exit(2); }
                    dirty = v; dirty[ndirty++] = duplicate(rel);
                }
            }
        }
    }
    if (rescan) rebuild();
    else for (size_t i = 0; i < ndirty; i++) {
        size_t id = add_file(dirty[i]);
        refresh_changed_file(id); generation++; updates++; order_dirty = 1;
    }
    for (size_t i = 0; i < ndirty; i++) free(dirty[i]);
    free(dirty);
    if (read_errors) for (size_t i = 0; i < nf; i++) if (files[i].error) refresh_file(i);
    recheck_recent();
    sort_order();
}

typedef struct {
    const char *cmd, *word, *scope, *exclude[32], *andword[32], *orword[32];
    int nexclude, nand, nor, sensitive, regex, count, byfile, justfiles, json, quiet, before, after, color;
    size_t limit;
    regex_t re;
    char scope_path[PATH_MAX];
    int scope_kind;
} options;
static int integer(const char *s, size_t *v) {
    if (!s || !*s || *s == '-') return 0;
    char *end; errno = 0;
    unsigned long long n = strtoull(s, &end, 10);
    if (errno || *end || n > INT_MAX) return 0;
    *v = (size_t)n; return 1;
}
static int parse(int argc, char **argv, options *o, FILE *err) {
    memset(o, 0, sizeof(*o)); o->limit = 200;
    if (argc < 2) { fprintf(err, "用法: rslive find|def|file <词> [路径] [选项]\n"); return 2; }
    o->cmd = argv[0]; o->word = argv[1];
    if (!*o->word && strcmp(o->cmd, "file")) { fprintf(err, "rslive: 查询词不能为空\n"); return 2; }
    for (int i = 2; i < argc; i++) {
        const char *a = argv[i];
        if (!strcmp(a, "-s") || !strcmp(a, "--case")) o->sensitive = 1;
        else if (!strcmp(a, "-e") || !strcmp(a, "--regex")) o->regex = 1;
        else if (!strcmp(a, "-c") || !strcmp(a, "--count")) o->count = 1;
        else if (!strcmp(a, "--count-by-file")) o->byfile = 1;
        else if (!strcmp(a, "-l") || !strcmp(a, "--files")) o->justfiles = 1;
        else if (!strcmp(a, "--json")) o->json = 1;
        else if (!strcmp(a, "--color")) o->color = 1;
        else if (!strcmp(a, "--no-color")) o->color = 0;
        else if (!strcmp(a, "-q") || !strcmp(a, "--quiet")) o->quiet = 1;
        else if (!strcmp(a, "--no-cache") || !strcmp(a, "--all")) { }
        else if (!strcmp(a, "--and") || !strcmp(a, "--or") || !strcmp(a, "--exclude")) {
            if (i + 1 >= argc) { fprintf(err, "rslive: %s 缺少参数\n", a); return 2; }
            const char *v = argv[++i];
            if (!*v) { fprintf(err, "rslive: %s 参数为空\n", a); return 2; }
            if (!strcmp(a, "--and") && o->nand < 32) o->andword[o->nand++] = v;
            else if (!strcmp(a, "--or") && o->nor < 32) o->orword[o->nor++] = v;
            else if (!strcmp(a, "--exclude") && o->nexclude < 32) o->exclude[o->nexclude++] = v;
            else { fprintf(err, "rslive: 过滤词过多\n"); return 2; }
        } else if (!strcmp(a, "-n") || !strcmp(a, "--limit") || !strcmp(a, "-C") || !strcmp(a, "-A") || !strcmp(a, "-B") || !strcmp(a, "-j")) {
            size_t n;
            if (++i >= argc || !integer(argv[i], &n) || (!strcmp(a, "-j") && (n == 0 || n > 32)) || ((a[1] == 'C' || a[1] == 'A' || a[1] == 'B') && n > 10000)) {
                fprintf(err, "rslive: %s 参数无效\n", a); return 2;
            }
            if (!strcmp(a, "-C")) o->before = o->after = (int)n;
            else if (!strcmp(a, "-A")) o->after = (int)n;
            else if (!strcmp(a, "-B")) o->before = (int)n;
            else if (strcmp(a, "-j")) o->limit = n;
        } else if (*a == '-') { fprintf(err, "rslive: 未知选项 %s\n", a); return 2; }
        else if (o->scope) { fprintf(err, "rslive: 路径参数过多\n"); return 2; }
        else o->scope = a;
    }
    if (o->scope) {
        char abs[PATH_MAX], resolved[PATH_MAX];
        if (o->scope[0] == '/') snprintf(abs, sizeof abs, "%s", o->scope);
        else if (!fullpath(abs, o->scope)) return 2;
        struct stat st;
        if (!lstat(abs, &st) && realpath(abs, resolved)) {
            size_t n = strlen(root);
            if (!prefix(resolved, root)) {
                fprintf(err, "rslive: 路径须位于工作区内\n"); return 2;
            }
            char check[PATH_MAX]; snprintf(check, sizeof check, "%s", abs);
            int link = S_ISLNK(st.st_mode);
            for (char *p = check + 1; *p; p++) if (*p == '/') {
                *p = 0;
                struct stat parent;
                if (!lstat(check, &parent) && S_ISLNK(parent.st_mode)) link = 1;
                *p = '/';
            }
            if (link) o->scope_kind = 3;
            const char *rel = resolved + n;
            if (*rel == '/') rel++;
            snprintf(o->scope_path, sizeof o->scope_path, "%s", rel);
            if (!link) o->scope_kind = S_ISDIR(st.st_mode) ? 2 : 1;
        } else if (o->scope[0] == '/' || strstr(o->scope, "..")) {
            fprintf(err, "rslive: 路径不存在或越出工作区\n"); return 2;
        }
    }
    if (o->count) o->byfile = o->justfiles = 0;
    else if (o->byfile) o->justfiles = 0;
    if (o->regex) {
        int rc = regcomp(&o->re, o->word, REG_EXTENDED | (o->sensitive ? 0 : REG_ICASE));
        if (rc) { char msg[256]; regerror(rc, &o->re, msg, sizeof msg); fprintf(err, "rslive: 正则无效: %s\n", msg); return 2; }
    }
    return 0;
}
static int path_ok(const char *path, const options *o) {
    if (o->scope_kind == 3) return 0;
    if (o->scope_kind == 1 && strcmp(path, o->scope_path)) return 0;
    if (o->scope_kind == 2 && !prefix(path, o->scope_path)) return 0;
    if (o->scope && !o->scope_kind && !strstr(path, o->scope)) return 0;
    for (int i = 0; i < o->nexclude; i++) if (strstr(path, o->exclude[i])) return 0;
    return 1;
}
static int contains(const char *data, size_t n, const char *word, int sensitive) {
    size_t m = strlen(word);
    if (!m) return 1;
    if (m > n) return 0;
    if (sensitive) return memmem(data, n, word, m) != NULL;
    unsigned char folded[256];
    if (m <= sizeof folded) {
        for (size_t i = 0; i < m; i++) folded[i] = lower((unsigned char)word[i]);
        unsigned char shift[256];
        memset(shift, m < 255 ? (int)m : 255, sizeof shift);
        for (size_t i = 0; i + 1 < m; i++) {
            size_t distance = m - i - 1;
            shift[folded[i]] = (unsigned char)(distance < 255 ? distance : 255);
        }
        size_t end = m - 1;
        while (end < n) {
            size_t k = 0;
            while (k < m && lower((unsigned char)data[end - k]) == folded[m - k - 1]) k++;
            if (k == m) return 1;
            end += shift[lower((unsigned char)data[end])];
        }
        return 0;
    }
    for (size_t i = 0; i + m <= n; i++) {
        size_t k = 0;
        while (k < m && lower((unsigned char)data[i + k]) == lower((unsigned char)word[k])) k++;
        if (k == m) return 1;
    }
    return 0;
}
static uint64_t *term_candidates(const char *term) {
    uint64_t *b = allocate(words * sizeof(*b));
    for (size_t i = 0; i < words; i++) b[i] = UINT64_MAX;
    size_t n = strlen(term);
    unsigned best[6], count = 0;
    for (size_t i = 0; i + 2 < n; i++) {
        unsigned g = gram((const unsigned char *)term + i);
        int seen = 0;
        for (unsigned k = 0; k < count; k++) if (best[k] == g) seen = 1;
        if (seen) continue;
        unsigned at = count;
        if (at == 6) { if (populations[g] >= populations[best[5]]) continue; at = 5; }
        else count++;
        while (at && populations[g] < populations[best[at - 1]]) { best[at] = best[at - 1]; at--; }
        best[at] = g;
    }
    for (unsigned g = 0; g < count; g++)
        for (size_t i = 0; i < words; i++) b[i] &= inverted[(size_t)best[g] * words + i];
    return b;
}
static int member(const char *s, const char *const *set) {
    for (int i = 0; set[i]; i++) if (!strcmp(s, set[i])) return 1;
    return 0;
}
static int ident(unsigned char c) { return isalnum(c) || c == '_' || c >= 128; }
static int definition(const char *data, size_t n, const char *word, int sensitive, const char **kind) {
    const char *p = data;
    while (n && isspace((unsigned char)*p)) { p++; n--; }
    if (!n || *p == '/' || *p == '#' || *p == '*') return 0;
    char first[32]; size_t j = 0;
    while (j < n && ident((unsigned char)p[j]) && j < sizeof first - 1) { first[j] = p[j]; j++; }
    first[j] = 0;
    static const char *const stop[] = {"return","await","yield","throw","if","else","while","for","switch","case","new","delete","break","continue","catch","assert","print",NULL};
    if (member(first, stop)) return 0;
    size_t m = strlen(word);
    for (size_t i = 0; i + m <= n; i++) {
        if (i && ident((unsigned char)p[i - 1])) continue;
        size_t k = 0;
        while (k < m && (sensitive ? p[i + k] == word[k] : lower((unsigned char)p[i + k]) == lower((unsigned char)word[k]))) k++;
        if (k != m || (i + m < n && ident((unsigned char)p[i + m]))) continue;
        size_t end = i + m;
        while (end < n && isspace((unsigned char)p[end])) end++;
        if (end < n && p[end] == '<') {
            int depth = 1; end++;
            while (end < n && depth) { if (p[end] == '<') depth++; if (p[end] == '>') depth--; end++; }
            while (end < n && isspace((unsigned char)p[end])) end++;
        }
        if (end >= n || (p[end] != '(' && p[end] != '{' && p[end] != ':' && p[end] != ';')) continue;
        int type = strstr(first, "class") || !strcmp(first,"struct") || !strcmp(first,"interface") || !strcmp(first,"enum") || !strcmp(first,"type") || !strcmp(first,"trait");
        if (p[end] == ';' && !type) continue;
        int keyword = !strcmp(first,"def") || !strcmp(first,"async") || !strcmp(first,"function") || !strcmp(first,"func") || !strcmp(first,"fn") || !strcmp(first,"local");
        if (i == 0 && !keyword && !type) continue;
        size_t parens = 0;
        for (size_t x = 0; x < i; x++) {
            if (p[x] == '=' || p[x] == ';' || p[x] == '.') return 0;
            if (p[x] == '(') parens++;
            else if (p[x] == ')' && parens) parens--;
        }
        if (parens) continue;
        *kind = type ? "type" : "func";
        return 1;
    }
    return 0;
}
static int line_match(char *data, size_t n, const options *o, const char **kind) {
    int ok;
    if (!strcmp(o->cmd, "def")) {
        ok = definition(data, n, o->word, o->sensitive, kind);
        for (int i = 0; !ok && i < o->nor; i++) ok = definition(data, n, o->orword[i], o->sensitive, kind);
    } else if (o->regex) {
        regmatch_t match = {0, (regoff_t)n};
        ok = regexec(&o->re, data, 1, &match, REG_STARTEND) == 0;
    } else {
        ok = contains(data, n, o->word, o->sensitive);
        for (int i = 0; !ok && i < o->nor; i++) ok = contains(data, n, o->orword[i], o->sensitive);
    }
    for (int i = 0; ok && i < o->nand; i++) ok = contains(data, n, o->andword[i], o->sensitive);
    return ok;
}
static void json_string(FILE *out, const char *s, size_t n) {
    fputc('"', out);
    for (size_t i = 0; i < n; i++) {
        unsigned char c = (unsigned char)s[i];
        if (c == '\\' || c == '"') { fputc('\\', out); fputc(c, out); }
        else if (c == '\n') fputs("\\n", out);
        else if (c == '\r') fputs("\\r", out);
        else if (c == '\t') fputs("\\t", out);
        else if (c < 32) fprintf(out, "\\u%04x", c);
        else fputc(c, out);
    }
    fputc('"', out);
}
static void emit(FILE *out, const char *path, size_t line, char *text, size_t n, const options *o, const char *kind, int match) {
    if (o->json) {
        fputs("{\"path\":", out); json_string(out, path, strlen(path));
        fprintf(out, ",\"line\":%zu,\"text\":", line); json_string(out, text, n);
        if (!strcmp(o->cmd, "def")) fprintf(out, ",\"kind\":\"%s\"", kind);
        fputs("}\n", out);
    } else {
        char sep = match ? ':' : '-';
        fprintf(out, "%s%c%zu%c", path, sep, line, sep);
        if (!strcmp(o->cmd, "def")) fprintf(out, "%s\t", kind);
        if (o->color && match) fputs("\033[31m", out);
        fwrite(text, 1, n, out);
        if (o->color && match) fputs("\033[0m", out);
        fputc('\n', out);
    }
}
static int token_hit_cmp(const void *a, const void *b) {
    const rt_hit *x = a, *y = b;
    int cmp = strcmp(files[x->fid].path, files[y->fid].path);
    if (cmp) return cmp;
    return x->offset < y->offset ? -1 : x->offset != y->offset;
}
static int token_source_changed(FILE *source, uint32_t id) {
    struct stat st;
    return fstat(fileno(source), &st) || !same_version(version_of(&st), files[id].version);
}
static void refresh_token_source(uint32_t id) {
    refresh_file(id); generation++; updates++;
}
static int token_query_once(const options *o, FILE *out, FILE *err, double started_query) {
    if (o->regex || o->nor || o->before || o->after) return -1;
    rt_hit *hits = NULL; size_t nhits = 0;
    if (!rt_lookup(o->word, &hits, &nhits)) return -1;
    if (nhits > 1) qsort(hits, nhits, sizeof(*hits), token_hit_cmp);
    size_t count = 0, shown = 0, searched = 0, bytes = 0, filecount = 0;
    uint32_t current = UINT32_MAX, previous_fid = UINT32_MAX, previous_offset = UINT32_MAX;
    FILE *source = NULL; char *line = NULL; size_t capacity = 0;
    int errors = 0, stale = 0;
    for (size_t i = 0; i < nhits; i++) {
        rt_hit *h = hits + i;
        if (h->fid >= nf) { errors++; continue; }
        file_t *f = files + h->fid;
        if (!f->alive || !f->text || !path_ok(f->path, o)) continue;
        if (h->fid == previous_fid && h->offset == previous_offset) continue;
        previous_fid = h->fid; previous_offset = h->offset;
        if (current != h->fid) {
            if (source) {
                int changed = token_source_changed(source, current);
                fclose(source); source = NULL;
                if (changed) { refresh_token_source(current); stale = 1; }
            }
            if (current != UINT32_MAX && o->byfile && filecount) fprintf(out, "%zu %s\n", filecount, files[current].path);
            current = h->fid; filecount = 0;
            char path[PATH_MAX];
            if (!fullpath(path, f->path)) { errors++; continue; }
            int fd = open(path, O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC);
            if (fd < 0) {
                if (errno != ENOENT && errno != ELOOP) errors++;
                else { refresh_token_source(current); stale = 1; }
                continue;
            }
            struct stat st;
            if (fstat(fd, &st)) { close(fd); errors++; continue; }
            if (!S_ISREG(st.st_mode) || !same_version(version_of(&st), f->version)) {
                close(fd); refresh_token_source(current); stale = 1; continue;
            }
            source = fdopen(fd, "r");
            if (!source) { close(fd); errors++; continue; }
            searched++;
        }
        if (!source) continue;
        if (fseeko(source, (off_t)h->offset, SEEK_SET)) { errors++; continue; }
        ssize_t length = getline(&line, &capacity, source);
        if (length < 0) { if (ferror(source)) errors++; clearerr(source); continue; }
        bytes += (size_t)length;
        size_t len = (size_t)length;
        if (memchr(line, 0, len)) continue;
        if (len && line[len - 1] == '\n') len--;
        line[len] = 0;
        const char *kind = "func";
        if (!line_match(line, len, o, &kind)) continue;
        count++; filecount++;
        if (o->justfiles && !o->byfile) {
            if (filecount > 1 || (o->limit && shown >= o->limit)) continue;
            fprintf(out, "%s\n", f->path); shown++;
        } else if (!o->count && !o->byfile) {
            emit(out, f->path, h->line, line, len, o, kind, 1); shown++;
        }
        if (!o->count && !o->byfile && o->limit && shown >= o->limit) break;
    }
    if (source) {
        int changed = token_source_changed(source, current);
        fclose(source);
        if (changed) { refresh_token_source(current); stale = 1; }
    }
    if (current != UINT32_MAX && o->byfile && filecount) fprintf(out, "%zu %s\n", filecount, files[current].path);
    free(line); free(hits);
    if (stale) return -2;
    if (o->count) fprintf(out, "%zu\n", count);
    if (!o->quiet) fprintf(err, "[memory] 词元行偏移，读取 %zu 文件 / %.3f MB，输出 %zu，查询 %.3fms，代次 %llu%s\n",
        searched, bytes / 1048576.0, shown, (now() - started_query) * 1000, (unsigned long long)generation,
        errors || failures || read_errors || watch_failures ? "，范围不完整" : "");
    if (errors || failures || read_errors || watch_failures) return 2;
    return count ? 0 : 1;
}
static int token_query(const options *o, FILE *out, FILE *err, double started_query) {
    for (int attempt = 0; attempt < 3; attempt++) {
        char *output = NULL, *diagnostic = NULL;
        size_t outlen = 0, errlen = 0;
        FILE *buffer = open_memstream(&output, &outlen);
        FILE *messages = open_memstream(&diagnostic, &errlen);
        if (!buffer || !messages) {
            if (buffer) fclose(buffer);
            if (messages) fclose(messages);
            free(output); free(diagnostic);
            fprintf(err, "rslive: 无法分配查询缓冲\n"); return 2;
        }
        int rc = token_query_once(o, buffer, messages, started_query);
        fclose(buffer); fclose(messages);
        if (rc != -2) {
            fwrite(output, 1, outlen, out); fwrite(diagnostic, 1, errlen, err);
            free(output); free(diagnostic); return rc;
        }
        free(output); free(diagnostic); drain_events();
    }
    fprintf(err, "rslive: 文件持续变化，无法获得稳定行偏移，请重试\n");
    return 2;
}
static int query(int argc, char **argv, FILE *out, FILE *err) {
    double t = now();
    options o;
    int rc = parse(argc, argv, &o, err);
    if (rc) return rc;
    int isfile = !strcmp(o.cmd, "file");
    if (!isfile && !o.regex) {
        int token_rc = token_query(&o, out, err, t);
        if (token_rc >= 0) return token_rc;
    }
    char *folded_word = NULL;
    if (isfile && !o.sensitive) {
        folded_word = duplicate(o.word);
        for (char *p = folded_word; *p; p++) *p = (char)lower((unsigned char)*p);
    }
    uint64_t *candidates = NULL;
    if (!isfile && !o.regex) {
        candidates = term_candidates(o.word);
        for (int i = 0; i < o.nor; i++) {
            uint64_t *v = term_candidates(o.orword[i]);
            for (size_t j = 0; j < words; j++) candidates[j] |= v[j];
            free(v);
        }
        for (int i = 0; i < o.nand; i++) {
            uint64_t *v = term_candidates(o.andword[i]);
            for (size_t j = 0; j < words; j++) candidates[j] &= v[j];
            free(v);
        }
    }
    size_t count = 0, shown = 0, searched = 0, bytes = 0;
    int errors = 0;
    sort_order();
    for (size_t k = 0; k < no; k++) {
        size_t id = order[k]; file_t *f = files + id;
        if (!f->alive || !f->text || !path_ok(f->path, &o)) continue;
        if (isfile) {
            if (strcmp(o.word, ".") && !(o.sensitive ? strstr(f->path, o.word) : strstr(f->folded_path, folded_word))) continue;
            char path[PATH_MAX]; struct stat st;
            if (!fullpath(path, f->path) || lstat(path, &st) || !S_ISREG(st.st_mode)) continue;
            count++;
            if (!o.limit || shown < o.limit) {
                if (!o.count) {
                    if (o.json) { fputs("{\"path\":", out); json_string(out, f->path, strlen(f->path)); fputs("}\n", out); }
                    else fprintf(out, "%s\n", f->path);
                }
                shown++;
            }
            if (!o.count && o.limit && shown >= o.limit) break;
            continue;
        }
        if (!f->text || (candidates && !(candidates[id / 64] & (UINT64_C(1) << (id & 63))))) continue;
        char *data; size_t n;
        if (read_source(f->path, &data, &n, NULL)) { if (errno != ENOENT) errors++; continue; }
        searched++; bytes += n;
        if (memchr(data, 0, n) ||
            (o.sensitive && !o.regex && !o.nor && !memmem(data, n, o.word, strlen(o.word)))) {
            free(data); continue;
        }
        size_t *lines = NULL, nl = 0, lc = 0;
        unsigned char *matched = NULL;
        for (size_t pos = 0; pos < n;) {
            if (nl == lc) {
                lc = lc ? lc * 2 : 128;
                size_t *v = realloc(lines, (lc + 1) * sizeof(*v));
                unsigned char *m = realloc(matched, lc);
                if (!v || !m) { perror("lines"); exit(2); }
                lines = v; matched = m;
            }
            lines[nl] = pos;
            char *end = memchr(data + pos, '\n', n - pos);
            size_t len = end ? (size_t)(end - data - pos) : n - pos;
            char saved = data[pos + len]; data[pos + len] = 0;
            const char *kind = "func";
            matched[nl] = (unsigned char)line_match(data + pos, len, &o, &kind);
            data[pos + len] = saved;
            nl++; pos += len + (end ? 1 : 0);
        }
        if (lines) lines[nl] = n;
        size_t filecount = 0;
        for (size_t j = 0; j < nl; j++) filecount += matched[j] != 0;
        count += filecount;
        if (o.byfile && filecount) fprintf(out, "%zu %s\n", filecount, f->path);
        else if (o.justfiles && filecount && (!o.limit || shown < o.limit)) { fprintf(out, "%s\n", f->path); shown++; }
        else if (!o.count && !o.justfiles && !o.byfile) {
            size_t last = 0; int emitted = 0;
            for (size_t j = 0; j < nl; j++) if (matched[j] && (!o.limit || shown < o.limit)) {
                size_t a = j > (size_t)o.before ? j - o.before : 0;
                size_t b = j + (size_t)o.after + 1; if (b > nl) b = nl;
                if (emitted && a < last) a = last;
                if (emitted && a > last && (o.before || o.after) && !o.json) fputs("--\n", out);
                for (size_t x = a; x < b; x++) {
                    size_t len = lines[x + 1] - lines[x];
                    if (len && data[lines[x] + len - 1] == '\n') len--;
                    const char *kind = "func";
                    if (!strcmp(o.cmd, "def")) line_match(data + lines[x], len, &o, &kind);
                    emit(out, f->path, x + 1, data + lines[x], len, &o, kind, matched[x]);
                }
                last = b; emitted = 1; shown++;
            }
        }
        free(lines); free(matched); free(data);
        if (!o.count && !o.byfile && o.limit && shown >= o.limit) break;
    }
    if (o.count) fprintf(out, "%zu\n", count);
    if (!o.quiet) fprintf(err, "[memory] %s，候选读取 %zu 文件 / %.2f MB，输出 %zu，查询 %.3fms，代次 %llu%s\n",
        o.regex || strlen(o.word) < 3 ? "实时扫描" : "内存候选", searched, bytes / 1048576.0, shown, (now() - t) * 1000,
        (unsigned long long)generation, errors || failures || read_errors || watch_failures ? "，范围不完整" : "");
    free(candidates); free(folded_word);
    if (o.regex) regfree(&o.re);
    if (errors || failures || read_errors || watch_failures) return 2;
    return count ? 0 : 1;
}

static int io_all(int fd, void *data, size_t n, int writing) {
    size_t done = 0;
    while (done < n) {
        ssize_t r = writing ? send(fd, (char *)data + done, n - done, MSG_NOSIGNAL) : recv(fd, (char *)data + done, n - done, 0);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) return -1;
        done += (size_t)r;
    }
    return 0;
}
static int socket_address(struct sockaddr_un *a) {
    memset(a, 0, sizeof(*a)); a->sun_family = AF_UNIX;
    const char *space = getenv("RS_NAMESPACE");
    if (space && *space)
        snprintf(a->sun_path + 1, sizeof(a->sun_path) - 1, "revsearch.%016llx.%016llx",
                 (unsigned long long)hash_path(space), (unsigned long long)hash_path(root));
    else
        snprintf(a->sun_path + 1, sizeof(a->sun_path) - 1, "revsearch.%016llx", (unsigned long long)hash_path(root));
    return (int)(offsetof(struct sockaddr_un, sun_path) + 1 + strlen(a->sun_path + 1));
}
static void on_signal(int sig) { (void)sig; stopping = 1; }
static uid_t read_kernel_uid(void) {
    FILE *stream = fopen("/proc/self/status", "r");
    char line[256];
    uid_t value = (uid_t)-1;
    if (!stream) return value;
    while (fgets(line, sizeof line, stream)) {
        if (!strncmp(line, "Uid:", 4)) {
            unsigned long parsed;
            if (sscanf(line + 4, "%lu", &parsed) == 1) value = (uid_t)parsed;
            break;
        }
    }
    fclose(stream);
    return value;
}
static void handle(int fd) {
    struct ucred peer; socklen_t peerlen = sizeof peer;
    struct stat executable;
    // PRoot -0 rewrites geteuid()/stat() to 0 for peers outside its own tracee tree SO_PEERCRED keeps the real UID.
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &peerlen) ||
        (peer.uid != geteuid() && peer.uid != kernel_uid &&
         (stat("/proc/self/exe", &executable) || peer.uid != executable.st_uid))) return;
    uint32_t sz;
    if (io_all(fd, &sz, 4, 0)) return;
    size_t n = ntohl(sz);
    if (!n || n > 1024 * 1024) return;
    char *packet = allocate(n + 1);
    if (io_all(fd, packet, n, 0) || packet[n - 1]) { free(packet); return; }
    char *argv[256]; int argc = 0;
    for (size_t i = 0; i < n && argc < 256;) { argv[argc++] = packet + i; i += strlen(packet + i) + 1; }
    char *output = NULL, *error = NULL; size_t outlen = 0, errlen = 0;
    FILE *out = open_memstream(&output, &outlen), *err = open_memstream(&error, &errlen);
    if (!out || !err) { free(packet); return; }
    drain_events();
    int rc = 0;
    if (argc == 1 && !strcmp(argv[0], "status")) {
        size_t mem = (size_t)NGRAM * words * 8 + fcap * sizeof(*files) + path_capacity * sizeof(*path_slots) + no * sizeof(*order) + nw * sizeof(*watchpaths) + rt_bytes();
        for (size_t i = 0; i < nf; i++) mem += (files[i].grams ? GBYTES : 0) + 2 * (strlen(files[i].path) + 1);
        for (size_t i = 0; i < nw; i++) if (watchpaths[i]) mem += strlen(watchpaths[i]) + 1;
        fprintf(out, "rslive %s ready pid=%ld files=%zu memory=%.2fMB generation=%llu updates=%llu errors=%d watches_failed=%d cold=%.3fs uptime=%.3fs tokens=%s root=%s\n", VERSION,
            (long)getpid(), no, mem / 1048576.0, (unsigned long long)generation, (unsigned long long)updates, failures + read_errors, watch_failures, cold_seconds, now() - started, rt_enabled() ? "on" : "fallback", root);
        rc = failures || read_errors || watch_failures ? 2 : 0;
    } else if (argc == 1 && !strcmp(argv[0], "stop")) { stopping = 1; fputs("rslive stopped\n", out); }
    else if (argc > 0 && (!strcmp(argv[0], "find") || !strcmp(argv[0], "def") || !strcmp(argv[0], "file"))) rc = query(argc, argv, out, err);
    else { fprintf(err, "rslive: 未知命令\n"); rc = 2; }
    fclose(out); fclose(err);
    if (outlen + errlen > MAX_PACKET) {
        free(output); output = duplicate(""); outlen = 0;
        free(error); error = duplicate("rslive: 输出超过64MB，请缩小范围或limit\n"); errlen = strlen(error); rc = 2;
    }
    uint32_t header[3] = {htonl((uint32_t)rc), htonl((uint32_t)outlen), htonl((uint32_t)errlen)};
    if (!io_all(fd, header, sizeof header, 1) && !io_all(fd, output, outlen, 1)) io_all(fd, error, errlen, 1);
    free(output); free(error); free(packet);
}
static int serve(void) {
    kernel_uid = read_kernel_uid();
    struct sockaddr_un a; int len = socket_address(&a);
    listenfd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (listenfd < 0 || bind(listenfd, (struct sockaddr *)&a, (socklen_t)len) || listen(listenfd, 16)) {
        perror("rslive listen (已有服务时不要重复启动)"); return 2;
    }
    signal(SIGTERM, on_signal); signal(SIGINT, on_signal); signal(SIGPIPE, SIG_IGN);
    if (startup_fd >= 0) {
        pid_t pid = getpid();
        ssize_t sent;
        do { sent = write(startup_fd, &pid, sizeof pid); } while (sent < 0 && errno == EINTR);
        close(startup_fd); startup_fd = -1;
        if (sent != sizeof pid) return 2;
    }
    started = now();
    rebuild(); drain_events();
    cold_seconds = now() - started;
    fprintf(stderr, "rslive %s ready files=%zu cold=%.3fs errors=%d watches_failed=%d\n", VERSION, no, cold_seconds, failures + read_errors, watch_failures);
    fflush(stderr);
    while (!stopping) {
        struct pollfd p[2] = {{listenfd, POLLIN, 0}, {ifd, POLLIN, 0}};
        int rc = poll(p, 2, 1000);
        if (rc < 0) { if (errno == EINTR) continue; perror("poll"); break; }
        if (p[1].revents & POLLIN) drain_events();
        if (p[0].revents & POLLIN) {
            int fd = accept4(listenfd, NULL, NULL, SOCK_CLOEXEC);
            if (fd >= 0) {
                struct timeval timeout = {30, 0};
                setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof timeout);
                setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof timeout);
                handle(fd); close(fd);
            }
        }
    }
    close(listenfd); close(ifd); return 0;
}
static int start_service(void) {
    int ready[2];
    if (pipe2(ready, O_CLOEXEC)) { perror("rslive startup pipe"); return 2; }
    fflush(NULL);
    pid_t child = fork();
    if (child < 0) { perror("rslive fork"); close(ready[0]); close(ready[1]); return 2; }
    if (!child) {
        close(ready[0]);
        if (setsid() < 0) _exit(2);
        int fd = open("/dev/null", O_RDWR);
        if (fd < 0) _exit(2);
        for (int stream = 0; stream < 3; stream++) if (dup2(fd, stream) < 0) _exit(2);
        if (fd > 2) close(fd);
        if (ready[1] > 3 && close_range(3, (unsigned)ready[1] - 1, 0)) _exit(2);
        if (close_range((unsigned)ready[1] + 1, ~0u, 0)) _exit(2);
        startup_fd = ready[1];
        _exit(serve());
    }
    close(ready[1]);
    pid_t running = 0;
    ssize_t got;
    do { got = read(ready[0], &running, sizeof running); } while (got < 0 && errno == EINTR);
    close(ready[0]);
    if (got != sizeof running || running != child) {
        while (waitpid(child, NULL, 0) < 0 && errno == EINTR) { }
        fprintf(stderr, "rslive: 常驻服务启动失败，请检查是否已有服务并运行 status\n");
        return 2;
    }
    printf("rslive starting pid=%ld root=%s；冷启动完成后 status 才会返回 ready\n", (long)running, root);
    return 0;
}
static int client(int argc, char **argv) {
    struct sockaddr_un a; int len = socket_address(&a);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0 || connect(fd, (struct sockaddr *)&a, (socklen_t)len)) {
        fprintf(stderr, "rslive: 内存服务未运行；运行 rs start（RS_ROOT=%s）\n", root);
        if (fd >= 0) close(fd);
        return 2;
    }
    struct timeval timeout = {180, 0};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof timeout);
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof timeout);
    size_t n = 0;
    for (int i = 0; i < argc; i++) n += strlen(argv[i]) + 1;
    if (n > 1024 * 1024) { close(fd); return 2; }
    char *data = allocate(n), *p = data;
    for (int i = 0; i < argc; i++) { size_t k = strlen(argv[i]) + 1; memcpy(p, argv[i], k); p += k; }
    uint32_t sz = htonl((uint32_t)n), header[3];
    int rc = 2;
    if (!io_all(fd, &sz, 4, 1) && !io_all(fd, data, n, 1) && !io_all(fd, header, sizeof header, 0)) {
        size_t outlen = ntohl(header[1]), errlen = ntohl(header[2]);
        if (outlen <= MAX_PACKET && errlen <= MAX_PACKET && outlen + errlen <= MAX_PACKET) {
            char *reply = allocate(outlen + errlen);
            if (!io_all(fd, reply, outlen + errlen, 0)) {
                fwrite(reply, 1, outlen, stdout); fwrite(reply + outlen, 1, errlen, stderr); rc = (int)ntohl(header[0]);
            }
            free(reply);
        }
    }
    free(data); close(fd); return rc;
}
int main(int argc, char **argv) {
    if (argc == 2 && (!strcmp(argv[1], "version") || !strcmp(argv[1], "--version"))) { printf("rslive %s (RAM only, no index files)\n", VERSION); return 0; }
    if (argc < 2 || !strcmp(argv[1], "--help") || !strcmp(argv[1], "help")) {
        puts("rslive start | serve | status | stop | find|def|file <词> [路径] [-n N] [-s] [-e] [--and 词] [--or 词] [--exclude 路径] [-C N] [-c] [-l] [--count-by-file] [--json]\nRS_ROOT 指定工作区，RS_NAMESPACE 隔离同一根目录的服务（空值兼容默认服务）。file 的空词枚举全部可搜索路径，find/def 的查询词须非空。start启动独立常驻服务，serve在前台冷启动，查询只使用内存候选与当前源文件。");
        return argc < 2 ? 2 : 0;
    }
    const char *r = getenv("RS_ROOT");
    if (!realpath(r && *r ? r : "/root/workspace", root)) { perror("rslive RS_ROOT"); return 2; }
    struct stat st;
    if (stat(root, &st) || !S_ISDIR(st.st_mode)) { fprintf(stderr, "rslive: RS_ROOT须为目录\n"); return 2; }
    if (!strcmp(argv[1], "serve")) return serve();
    if (!strcmp(argv[1], "start")) return start_service();
    return client(argc - 1, argv + 1);
}
