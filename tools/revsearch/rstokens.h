#ifndef REVSEARCH_RSTOKENS_H
#define REVSEARCH_RSTOKENS_H

#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#if !defined(_GNU_SOURCE) && !defined(__USE_GNU)
extern void *memmem(const void *, size_t, const void *, size_t);
#endif

/* Hits belong to the caller (free); line is 1-based and offset is a byte offset.
 * All APIs serialize internally. Lookup 0 requires the caller's scan fallback;
 * 1 includes zero hits. If a write cannot fit, discard the entire optional index
 * until rt_reset. A failed lookup allocation only affects that query.
 * 2026-12-12 ARM64: the previous 8B/post layout hit 768 MiB halfway through
 * 109069 files (67.3M posts, 538MB posting pool). Blocks store varint row deltas;
 * one/two-row lists are inline, so compression does not penalize rare tokens.
 * 2026-12-12 native ARM64, 1,000,001 rows: row pool pages 4,063,232 ->
 * 1,179,648 B (3.44x smaller); 10,310 offset reads median 0.041 -> 0.762 ms.
 * Row anchors every 64 lines bound decoding to 63 modulo-uint32 deltas. */
typedef struct { uint32_t fid, offset, line; } rt_hit;
typedef struct { unsigned char **pages; size_t count, capacity; } rtk_pool;
typedef struct { uint32_t word, head, row; uint16_t length, count; } rtk_term;
typedef struct { uint32_t fid, begin, end, alive; uint64_t posts; } rtk_file;
typedef struct { uint32_t offset, byte; } rtk_anchor;

#define RTK_PAGE 65536u
#ifndef RTK_LIMIT_BYTES
#define RTK_LIMIT_BYTES ((size_t)768 * 1024 * 1024)
#endif
#define RTK_NONE UINT32_MAX
#define RTK_TERM(i) ((rtk_term *)(rtk_terms.pages[(size_t)(i) / (RTK_PAGE / sizeof(rtk_term))]) + (i) % (RTK_PAGE / sizeof(rtk_term)))
#define RTK_ROW_STRIDE 64u
#define RTK_ROW(i) rtk_row_offset((uint32_t)(i))
#define RTK_ANCHOR(p, i) ((rtk_anchor *)(p)->pages[(size_t)(i) / (RTK_PAGE / sizeof(rtk_anchor))] + (i) % (RTK_PAGE / sizeof(rtk_anchor)))
#define RTK_WORD(i) ((char *)rtk_words.pages[(size_t)(i) / RTK_PAGE] + (i) % RTK_PAGE)
#define RTK_FILTER(i) (rtk_filters.pages[(i) / 16] + ((i) % 16) * 4096)
#define RTK_BCLASS(h) ((unsigned)(h) >> 30)
#define RTK_BINDEX(h) ((h) & UINT32_C(0x3fffffff))

static pthread_mutex_t rtk_mutex = PTHREAD_MUTEX_INITIALIZER;
static rtk_pool rtk_terms, rtk_posts[3], rtk_rows, rtk_anchors, rtk_words, rtk_filters;
static const size_t rtk_blocksize[3] = {32, 128, 512};
static uint32_t rtk_nblocks[3], rtk_freeblocks[3] = {RTK_NONE, RTK_NONE, RTK_NONE};
static uint32_t rtk_nterms, rtk_nrows;
static uint64_t rtk_nposts;
static size_t rtk_word_end, rtk_row_end, rtk_memory;
static uint32_t rtk_row_last;
static uint32_t *rtk_slots, *rtk_fslots;
static size_t rtk_slotcap, rtk_fslotcap, rtk_fkeys;
static rtk_file *rtk_files;
static size_t rtk_nfiles, rtk_filecap, rtk_deadfiles;
static uint64_t rtk_deadposts, rtk_deadrows;
static int rtk_disabled;

static void rtk_fail(const char *reason) {
    fprintf(stderr, "rstokens: %s; reduce the workspace scope or available-memory pressure\n", reason);
    exit(2);
}
static void *rtk_resize(void *p, size_t old_size, size_t new_size) {
    if (!new_size) { free(p); rtk_memory -= old_size; return NULL; }
    if (new_size > RTK_LIMIT_BYTES - (rtk_memory - old_size)) return NULL;
    void *q = realloc(p, new_size);
    if (!q) return NULL;
    rtk_memory = rtk_memory - old_size + new_size;
    return q;
}
static void rtk_lock(void) { if (pthread_mutex_lock(&rtk_mutex)) rtk_fail("mutex lock failed"); }
static void rtk_unlock(void) { if (pthread_mutex_unlock(&rtk_mutex)) rtk_fail("mutex unlock failed"); }
static int rtk_reserve(rtk_pool *p, size_t bytes) {
    size_t pages = bytes / RTK_PAGE + (bytes % RTK_PAGE != 0);
    if (pages > p->capacity) {
        size_t cap = p->capacity ? p->capacity : 8;
        while (cap < pages) {
            if (cap > SIZE_MAX / 2) rtk_fail("pool capacity overflow");
            cap *= 2;
        }
        if (cap > SIZE_MAX / sizeof(*p->pages)) rtk_fail("pool size overflow");
        unsigned char **v = rtk_resize(p->pages, p->capacity * sizeof(*v), cap * sizeof(*v));
        if (!v) return 0;
        p->pages = v; p->capacity = cap;
    }
    while (p->count < pages) {
        unsigned char *page = rtk_resize(NULL, 0, RTK_PAGE);
        if (!page) return 0;
        p->pages[p->count++] = page;
    }
    return 1;
}
static void rtk_trim(rtk_pool *p, size_t bytes) {
    size_t pages = bytes / RTK_PAGE + (bytes % RTK_PAGE != 0);
    while (p->count > pages) rtk_resize(p->pages[--p->count], RTK_PAGE, 0);
    if (p->capacity > pages * 2) {
        unsigned char **v = rtk_resize(p->pages, p->capacity * sizeof(*v), pages * sizeof(*v));
        if (!pages || v) { p->pages = v; p->capacity = pages; }
    }
}
static unsigned char rtk_lower(unsigned char c) { return c >= 'A' && c <= 'Z' ? (unsigned char)(c + 32) : c; }
static int rtk_ident(unsigned char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
           (c >= '0' && c <= '9') || c == '_' || c == '$';
}
static uint32_t rtk_hash(const char *word, size_t length) {
    uint32_t h = UINT32_C(2166136261);
    for (size_t i = 0; i < length; i++) { h ^= (unsigned char)word[i]; h *= UINT32_C(16777619); }
    return h;
}
static unsigned rtk_gram(const char *s) {
    uint32_t h = (uint32_t)(unsigned char)s[0] * UINT32_C(0x1e35a7bd);
    h ^= (uint32_t)(unsigned char)s[1] * UINT32_C(0x9e3779b1);
    h ^= (uint32_t)(unsigned char)s[2] * UINT32_C(0x85ebca6b);
    return (h ^ (h >> 16)) & 32767u;
}
static void rtk_filter_word(uint32_t start, const char *s, size_t n) {
    unsigned char *bits = RTK_FILTER((size_t)start / RTK_PAGE);
    for (size_t i = 0; i + 2 < n; i++) {
        unsigned g = rtk_gram(s + i); bits[g / 8] |= (unsigned char)(1u << (g & 7));
    }
}
static uint32_t rtk_fhash(uint32_t fid) {
    fid ^= fid >> 16; fid *= UINT32_C(0x7feb352d);
    fid ^= fid >> 15; fid *= UINT32_C(0x846ca68b);
    return fid ^ (fid >> 16);
}
static int rtk_rehash(size_t cap) {
    uint32_t *slots = rtk_resize(NULL, 0, cap * sizeof(*slots));
    if (!slots) return 0;
    memset(slots, 0, cap * sizeof(*slots));
    for (uint32_t i = 0; i < rtk_nterms; i++) {
        rtk_term *t = RTK_TERM(i);
        size_t at = rtk_hash(RTK_WORD(t->word), t->length) & (cap - 1);
        while (slots[at]) at = (at + 1) & (cap - 1);
        slots[at] = i + 1;
    }
    rtk_resize(rtk_slots, rtk_slotcap * sizeof(*rtk_slots), 0);
    rtk_slots = slots; rtk_slotcap = cap; return 1;
}
static int rtk_frehash(size_t cap) {
    uint32_t *slots = rtk_resize(NULL, 0, cap * sizeof(*slots));
    if (!slots) return 0;
    memset(slots, 0, cap * sizeof(*slots));
    size_t keys = 0;
    for (size_t i = 0; i < rtk_nfiles; i++) if (rtk_files[i].alive) {
        size_t at = rtk_fhash(rtk_files[i].fid) & (cap - 1);
        while (slots[at]) at = (at + 1) & (cap - 1);
        slots[at] = (uint32_t)i + 1; keys++;
    }
    rtk_resize(rtk_fslots, rtk_fslotcap * sizeof(*rtk_fslots), 0);
    rtk_fslots = slots; rtk_fslotcap = cap; rtk_fkeys = keys; return 1;
}
static size_t rtk_file_slot(uint32_t fid) {
    size_t at = rtk_fhash(fid) & (rtk_fslotcap - 1);
    while (rtk_fslots[at] && rtk_files[rtk_fslots[at] - 1].fid != fid) at = (at + 1) & (rtk_fslotcap - 1);
    return at;
}
static size_t rtk_owner(uint32_t row) {
    size_t lo = 0, hi = rtk_nfiles;
    while (lo < hi) {
        size_t mid = lo + (hi - lo) / 2;
        if (row < rtk_files[mid].end) hi = mid; else lo = mid + 1;
    }
    if (lo == rtk_nfiles || row < rtk_files[lo].begin) rtk_fail("corrupt row owner");
    return lo;
}
static uint32_t rtk_intern(const char *word, size_t length) {
    if (!rtk_slotcap && !rtk_rehash(4096)) return RTK_NONE;
    if ((size_t)rtk_nterms + 1 >= rtk_slotcap - rtk_slotcap / 8 && !rtk_rehash(rtk_slotcap * 2)) return RTK_NONE;
    size_t at = rtk_hash(word, length) & (rtk_slotcap - 1);
    while (rtk_slots[at]) {
        uint32_t id = rtk_slots[at] - 1; rtk_term *t = RTK_TERM(id);
        if (t->length == length && !memcmp(RTK_WORD(t->word), word, length)) return id;
        at = (at + 1) & (rtk_slotcap - 1);
    }
    if (rtk_nterms == RTK_NONE) rtk_fail("too many distinct tokens");
    size_t start = rtk_word_end;
    if (start % RTK_PAGE + length + 1 > RTK_PAGE) start += RTK_PAGE - start % RTK_PAGE;
    if (start > UINT32_MAX - length - 1) rtk_fail("token dictionary exceeds 32-bit storage");
    size_t previous_pages = rtk_words.count;
    if (!rtk_reserve(&rtk_words, start + length + 1) ||
        !rtk_reserve(&rtk_filters, rtk_words.count * 4096)) return RTK_NONE;
    if (rtk_words.count != previous_pages) memset(RTK_FILTER(start / RTK_PAGE), 0, 4096);
    memcpy(RTK_WORD(start), word, length + 1); rtk_filter_word((uint32_t)start, word, length);
    rtk_word_end = start + length + 1;
    uint32_t id = rtk_nterms++;
    if (!rtk_reserve(&rtk_terms, (size_t)rtk_nterms * sizeof(rtk_term))) return RTK_NONE;
    *RTK_TERM(id) = (rtk_term){(uint32_t)start, RTK_NONE, RTK_NONE, (uint16_t)length, 0};
    rtk_slots[at] = id + 1; return id;
}
static unsigned char *rtk_block(uint32_t handle) {
    unsigned c = RTK_BCLASS(handle); size_t at = (size_t)RTK_BINDEX(handle) * rtk_blocksize[c];
    return rtk_posts[c].pages[at / RTK_PAGE] + at % RTK_PAGE;
}
static uint32_t rtk_next(const unsigned char *b) { uint32_t v; memcpy(&v, b, 4); return v; }
static void rtk_set_next(unsigned char *b, uint32_t v) { memcpy(b, &v, 4); }
static uint16_t rtk_used(const unsigned char *b) { uint16_t v; memcpy(&v, b + 4, 2); return v; }
static void rtk_set_used(unsigned char *b, uint16_t v) { memcpy(b + 4, &v, 2); }
static uint32_t rtk_last(const unsigned char *b) { uint32_t v; memcpy(&v, b + 6, 4); return v; }
static void rtk_set_last(unsigned char *b, uint32_t v) { memcpy(b + 6, &v, 4); }
static size_t rtk_put(unsigned char *p, uint32_t v) {
    size_t n = 0;
    do { p[n++] = (unsigned char)((v & 127u) | (v > 127u ? 128u : 0u)); v >>= 7; } while (v);
    return n;
}
static uint32_t rtk_get(const unsigned char *p, size_t *at) {
    uint32_t value = 0; unsigned shift = 0;
    for (;;) {
        unsigned char c = p[(*at)++]; value |= (uint32_t)(c & 127u) << shift;
        if (!(c & 128u)) return value;
        shift += 7;
    }
}
static uint32_t rtk_row_decode(const rtk_pool *pool, size_t *at) {
    uint32_t value = 0; unsigned shift = 0;
    for (;;) {
        unsigned char c = pool->pages[*at / RTK_PAGE][*at % RTK_PAGE]; (*at)++;
        value |= (uint32_t)(c & 127u) << shift;
        if (!(c & 128u)) return value;
        shift += 7;
    }
}
static uint32_t rtk_row_offset(uint32_t row) {
    rtk_anchor a = *RTK_ANCHOR(&rtk_anchors, row / RTK_ROW_STRIDE);
    size_t at = a.byte;
    for (unsigned i = 0; i < row % RTK_ROW_STRIDE; i++) a.offset += rtk_row_decode(&rtk_rows, &at);
    return a.offset;
}
static int rtk_row_append(uint32_t offset) {
    if (rtk_nrows == RTK_NONE) rtk_fail("too many lines");
    if (!(rtk_nrows % RTK_ROW_STRIDE)) {
        size_t id = rtk_nrows / RTK_ROW_STRIDE;
        if (!rtk_reserve(&rtk_anchors, (id + 1) * sizeof(rtk_anchor))) return 0;
        *RTK_ANCHOR(&rtk_anchors, id) = (rtk_anchor){offset, (uint32_t)rtk_row_end};
    } else {
        unsigned char encoded[5]; size_t n = rtk_put(encoded, offset - rtk_row_last);
        if (rtk_row_end > UINT32_MAX - n) rtk_fail("line offsets exceed 32-bit storage");
        if (!rtk_reserve(&rtk_rows, rtk_row_end + n)) return 0;
        for (size_t i = 0; i < n; i++) {
            rtk_rows.pages[rtk_row_end / RTK_PAGE][rtk_row_end % RTK_PAGE] = encoded[i]; rtk_row_end++;
        }
    }
    rtk_row_last = offset; rtk_nrows++; return 1;
}
static int rtk_collect_rows(void) {
    int complete = 1;
    rtk_pool old_rows = rtk_rows, old_anchors = rtk_anchors;
    rtk_rows = (rtk_pool){0}; rtk_anchors = (rtk_pool){0};
    uint32_t old_count = rtk_nrows, offset = 0; size_t at = 0, owner = 0, freed_rows = 0, freed_anchors = 0;
    rtk_nrows = 0; rtk_row_end = 0; rtk_row_last = 0;
    for (uint32_t row = 0; row < old_count; row++) {
        if (!(row % RTK_ROW_STRIDE)) {
            rtk_anchor a = *RTK_ANCHOR(&old_anchors, row / RTK_ROW_STRIDE);
            offset = a.offset; at = a.byte;
        } else offset += rtk_row_decode(&old_rows, &at);
        while (row >= rtk_files[owner].end) owner++;
        if (rtk_files[owner].alive && !rtk_row_append(offset)) { complete = 0; break; }
        while (freed_rows < at / RTK_PAGE) {
            rtk_resize(old_rows.pages[freed_rows], RTK_PAGE, 0); old_rows.pages[freed_rows++] = NULL;
        }
        size_t consumed = ((size_t)row / RTK_ROW_STRIDE + 1) * sizeof(rtk_anchor);
        while (freed_anchors < consumed / RTK_PAGE) {
            rtk_resize(old_anchors.pages[freed_anchors], RTK_PAGE, 0); old_anchors.pages[freed_anchors++] = NULL;
        }
    }
    for (size_t i = freed_rows; i < old_rows.count; i++) rtk_resize(old_rows.pages[i], RTK_PAGE, 0);
    for (size_t i = freed_anchors; i < old_anchors.count; i++) rtk_resize(old_anchors.pages[i], RTK_PAGE, 0);
    rtk_resize(old_rows.pages, old_rows.capacity * sizeof(*old_rows.pages), 0);
    rtk_resize(old_anchors.pages, old_anchors.capacity * sizeof(*old_anchors.pages), 0);
    return complete;
}
static uint32_t rtk_new_block(unsigned c, uint32_t next) {
    uint32_t id;
    if (rtk_freeblocks[c] != RTK_NONE) {
        id = rtk_freeblocks[c]; rtk_freeblocks[c] = rtk_next(rtk_block((c << 30) | id));
    } else {
        id = rtk_nblocks[c]++;
        if (id >= UINT32_C(0x3fffffff)) rtk_fail("too many posting blocks");
        if (!rtk_reserve(rtk_posts + c, ((size_t)id + 1) * rtk_blocksize[c])) return RTK_NONE;
    }
    uint32_t handle = (c << 30) | id;
    unsigned char *b = rtk_block(handle);
    rtk_set_next(b, next); rtk_set_used(b, 0); rtk_set_last(b, RTK_NONE);
    return handle;
}
static void rtk_free_block(uint32_t handle) {
    unsigned c = RTK_BCLASS(handle); unsigned char *b = rtk_block(handle);
    rtk_set_used(b, 0); rtk_set_next(b, rtk_freeblocks[c]); rtk_freeblocks[c] = RTK_BINDEX(handle);
}
static void rtk_append_block(uint32_t handle, uint32_t row) {
    unsigned char *b = rtk_block(handle); uint16_t used = rtk_used(b);
    size_t n = rtk_put(b + 10 + used, used ? row - rtk_last(b) : row);
    rtk_set_used(b, (uint16_t)(used + n)); rtk_set_last(b, row);
}
static int rtk_post_row(rtk_term *t, uint32_t row) {
    if (t->count && t->row == row) return 0;
    if (!t->count) { t->head = t->row = row; t->count = 1; }
    else if (t->count == 1) { t->row = row; t->count = 2; }
    else if (t->count == 2) {
        uint32_t h = rtk_new_block(0, RTK_NONE);
        if (h == RTK_NONE) return -1;
        rtk_append_block(h, t->head); rtk_append_block(h, t->row); rtk_append_block(h, row);
        t->head = h; t->row = row; t->count = 3;
    } else {
        unsigned char encoded[5]; size_t n = rtk_put(encoded, row - t->row);
        if ((size_t)rtk_used(rtk_block(t->head)) + n > rtk_blocksize[RTK_BCLASS(t->head)] - 10) {
            unsigned c = RTK_BCLASS(t->head); if (c < 2) c++;
            t->head = rtk_new_block(c, t->head);
            if (t->head == RTK_NONE) return -1;
        }
        rtk_append_block(t->head, row); t->row = row;
    }
    rtk_nposts++; return 1;
}
static void rtk_remove_locked(uint32_t fid) {
    if (!rtk_fslotcap) return;
    size_t slot = rtk_file_slot(fid);
    if (!rtk_fslots[slot]) return;
    rtk_file *f = rtk_files + rtk_fslots[slot] - 1;
    if (!f->alive) return;
    f->alive = 0; rtk_deadfiles++; rtk_deadposts += f->posts; rtk_deadrows += f->end - f->begin;
}
static int rtk_remap_row(uint32_t *row, const uint32_t *starts) {
    size_t owner = rtk_owner(*row); const rtk_file *f = rtk_files + owner;
    if (!f->alive) return 0;
    *row = *row - f->begin + starts[owner]; return 1;
}
static int rtk_compact_blocks(void) {
    for (unsigned c = 0; c < 3; c++) {
        uint32_t count = 0, old = rtk_nblocks[c];
        uint32_t *map = rtk_resize(NULL, 0, (size_t)old * sizeof(*map));
        if (old && !map) return 0;
        for (uint32_t i = 0; i < old; i++) map[i] = rtk_used(rtk_block((c << 30) | i)) ? count++ : RTK_NONE;
        for (uint32_t i = 0; i < rtk_nterms; i++) {
            rtk_term *t = RTK_TERM(i);
            if (t->count == 3 && RTK_BCLASS(t->head) == c) t->head = (c << 30) | map[RTK_BINDEX(t->head)];
        }
        for (unsigned k = 0; k < 3; k++) for (uint32_t i = 0; i < rtk_nblocks[k]; i++) {
            unsigned char *b = rtk_block((k << 30) | i);
            if (!rtk_used(b)) continue;
            uint32_t next = rtk_next(b);
            if (next != RTK_NONE && RTK_BCLASS(next) == c) rtk_set_next(b, (c << 30) | map[RTK_BINDEX(next)]);
        }
        for (uint32_t i = 0; i < old; i++) if (map[i] != RTK_NONE && map[i] != i)
            memcpy(rtk_block((c << 30) | map[i]), rtk_block((c << 30) | i), rtk_blocksize[c]);
        rtk_resize(map, (size_t)old * sizeof(*map), 0);
        rtk_nblocks[c] = count; rtk_freeblocks[c] = RTK_NONE;
        rtk_trim(rtk_posts + c, (size_t)count * rtk_blocksize[c]);
    }
    return 1;
}
static int rtk_collect(void) {
    uint32_t *starts = rtk_resize(NULL, 0, rtk_nfiles * sizeof(*starts));
    if (!starts) return 0;
    uint32_t row_count = 0;
    for (size_t i = 0; i < rtk_nfiles; i++) {
        rtk_file *f = rtk_files + i; starts[i] = row_count;
        if (!f->alive) continue;
        row_count += f->end - f->begin;
    }
    uint64_t posts = 0;
    for (uint32_t i = 0; i < rtk_nterms; i++) {
        rtk_term *t = RTK_TERM(i);
        if (t->count < 3) {
            uint32_t rows[2], n = 0;
            if (t->count) { uint32_t r = t->head; if (rtk_remap_row(&r, starts)) rows[n++] = r; }
            if (t->count == 2) { uint32_t r = t->row; if (rtk_remap_row(&r, starts)) rows[n++] = r; }
            t->count = (uint16_t)n; t->head = n ? rows[0] : RTK_NONE; t->row = n ? rows[n - 1] : RTK_NONE;
            posts += n; continue;
        }
        uint32_t head = RTK_NONE, tail = RTK_NONE, count = 0, last = 0, first_two[2] = {0, 0};
        for (uint32_t h = t->head; h != RTK_NONE;) {
            unsigned char *b = rtk_block(h); uint32_t next = rtk_next(b), row = 0, previous = 0;
            size_t read = 0, written = 0, end = rtk_used(b);
            while (read < end) {
                row += rtk_get(b + 10, &read); uint32_t r = row;
                if (!rtk_remap_row(&r, starts)) continue;
                written += rtk_put(b + 10 + written, written ? r - previous : r); previous = r;
                if (count < 2) first_two[count] = r;
                count++; if (r > last) last = r;
            }
            if (written) {
                rtk_set_used(b, (uint16_t)written); rtk_set_last(b, previous);
                if (tail == RTK_NONE) head = h; else rtk_set_next(rtk_block(tail), h);
                tail = h;
            } else rtk_free_block(h);
            h = next;
        }
        if (tail != RTK_NONE) rtk_set_next(rtk_block(tail), RTK_NONE);
        posts += count;
        if (count < 3) {
            for (uint32_t h = head; h != RTK_NONE;) { uint32_t next = rtk_next(rtk_block(h)); rtk_free_block(h); h = next; }
            if (count == 2 && first_two[0] > first_two[1]) { uint32_t r = first_two[0]; first_two[0] = first_two[1]; first_two[1] = r; }
            t->count = (uint16_t)count; t->head = count ? first_two[0] : RTK_NONE; t->row = count ? last : RTK_NONE;
        } else { t->head = head; t->row = last; }
    }
    if (!rtk_compact_blocks() || !rtk_collect_rows()) {
        rtk_resize(starts, rtk_nfiles * sizeof(*starts), 0);
        return 0;
    }
    uint32_t term_count = 0; size_t word_end = 0;
    for (uint32_t i = 0; i < rtk_nterms; i++) {
        rtk_term t = *RTK_TERM(i); if (!t.count) continue;
        char word[257]; memcpy(word, RTK_WORD(t.word), (size_t)t.length + 1);
        if (word_end % RTK_PAGE + t.length + 1 > RTK_PAGE) word_end += RTK_PAGE - word_end % RTK_PAGE;
        memcpy(RTK_WORD(word_end), word, (size_t)t.length + 1); t.word = (uint32_t)word_end; word_end += (size_t)t.length + 1;
        *RTK_TERM(term_count) = t; term_count++;
    }
    size_t file_count = 0;
    for (size_t i = 0; i < rtk_nfiles; i++) if (rtk_files[i].alive) {
        rtk_file f = rtk_files[i]; f.end = starts[i] + f.end - f.begin; f.begin = starts[i]; rtk_files[file_count++] = f;
    }
    rtk_resize(starts, rtk_nfiles * sizeof(*starts), 0);
    rtk_nfiles = file_count; rtk_nterms = term_count; rtk_nposts = posts; rtk_nrows = row_count; rtk_word_end = word_end;
    rtk_deadfiles = 0; rtk_deadposts = rtk_deadrows = 0;
    rtk_trim(&rtk_terms, (size_t)term_count * sizeof(rtk_term));
    rtk_trim(&rtk_words, word_end); rtk_trim(&rtk_filters, rtk_words.count * 4096);
    for (size_t i = 0; i < rtk_filters.count; i++) memset(rtk_filters.pages[i], 0, RTK_PAGE);
    for (uint32_t i = 0; i < term_count; i++) { rtk_term *t = RTK_TERM(i); rtk_filter_word(t->word, RTK_WORD(t->word), t->length); }
    size_t cap = 4096; while ((size_t)term_count >= cap - cap / 8) cap *= 2;
    if (!rtk_rehash(cap)) return 0;
    cap = 4096; while (file_count >= cap * 3 / 4) cap *= 2;
    if (!rtk_frehash(cap)) return 0;
    if (rtk_filecap > file_count * 2) {
        rtk_file *v = rtk_resize(rtk_files, rtk_filecap * sizeof(*v), file_count * sizeof(*v));
        if (!file_count || v) { rtk_files = v; rtk_filecap = file_count; }
    }
    return 1;
}
static int rtk_maybe_collect(void) {
    if ((rtk_deadposts >= 65536 && rtk_deadposts >= rtk_nposts / 4) ||
        (rtk_deadrows >= 65536 && rtk_deadrows >= rtk_nrows / 4) ||
        (rtk_deadfiles >= 4096 && rtk_deadfiles >= rtk_nfiles / 4)) return rtk_collect();
    return 1;
}
static int rtk_add_locked(uint32_t fid, const char *data, size_t n) {
    rtk_remove_locked(fid);
    if (!rtk_maybe_collect()) return 0;
    if (!rtk_fslotcap && !rtk_frehash(4096)) return 0;
    if (rtk_fkeys + 1 >= rtk_fslotcap * 3 / 4 && !rtk_frehash(rtk_fslotcap * 2)) return 0;
    if (rtk_nfiles == UINT32_MAX) rtk_fail("too many file versions");
    if (rtk_nfiles == rtk_filecap) {
        size_t cap = rtk_filecap ? rtk_filecap + rtk_filecap / 2 + 1 : 1024;
        rtk_file *v = rtk_resize(rtk_files, rtk_filecap * sizeof(*v), cap * sizeof(*v));
        if (!v) return 0;
        rtk_files = v; rtk_filecap = cap;
    }
    if (rtk_nrows == RTK_NONE) rtk_fail("too many lines");
    uint32_t owner = (uint32_t)rtk_nfiles++, begin = rtk_nrows;
    rtk_files[owner] = (rtk_file){fid, begin, begin, 1, 0};
    size_t slot = rtk_file_slot(fid); if (!rtk_fslots[slot]) rtk_fkeys++; rtk_fslots[slot] = owner + 1;
    if (!rtk_row_append(0)) return 0;
    for (size_t pos = 0; pos < n;) {
        unsigned char c = (unsigned char)data[pos];
        if (c == '\n') {
            if (rtk_nrows == RTK_NONE) rtk_fail("too many lines");
            if (!rtk_row_append((uint32_t)(++pos))) return 0;
            continue;
        }
        if (!rtk_ident(c)) { pos++; continue; }
        size_t start = pos++; while (pos < n && rtk_ident((unsigned char)data[pos])) pos++;
        if (pos - start < 3) continue;
        for (size_t part = start;; part += 128) {
            size_t length = pos - part; if (length > 256) length = 256;
            char word[257]; for (size_t i = 0; i < length; i++) word[i] = (char)rtk_lower((unsigned char)data[part + i]); word[length] = 0;
            uint32_t term = rtk_intern(word, length);
            if (term == RTK_NONE) return 0;
            int added = rtk_post_row(RTK_TERM(term), rtk_nrows - 1);
            if (added < 0) return 0;
            if (added) rtk_files[owner].posts++;
            if (part + length == pos) break;
        }
    }
    rtk_files[owner].end = rtk_nrows; return 1;
}
static int rtk_hit_cmp(const void *a, const void *b) {
    const rt_hit *x = a, *y = b;
    if (x->fid != y->fid) return x->fid < y->fid ? -1 : 1;
    return x->offset < y->offset ? -1 : x->offset != y->offset;
}
static int rtk_push_hit(uint32_t row, rt_hit **hits, size_t *used, size_t *capacity) {
    const rtk_file *f = rtk_files + rtk_owner(row); if (!f->alive) return 1;
    if (*used == *capacity) {
        size_t cap = *capacity ? *capacity + *capacity / 2 + 1 : 64;
        if (cap > SIZE_MAX / sizeof(**hits)) return 0;
        if (cap > (RTK_LIMIT_BYTES - rtk_memory) / (2 * sizeof(**hits))) return 0;
        rt_hit *v = realloc(*hits, cap * sizeof(**hits)); if (!v) return 0;
        *hits = v; *capacity = cap;
    }
    (*hits)[(*used)++] = (rt_hit){f->fid, RTK_ROW(row), row - f->begin + 1};
    return 1;
}
static inline int rt_lookup(const char *needle, rt_hit **out, size_t *n) {
    if (!out || !n) rtk_fail("lookup requires output pointers");
    *out = NULL; *n = 0; if (!needle) return 0;
    char word[129]; size_t length = 0;
    while (needle[length]) {
        if (length == 128 || !rtk_ident((unsigned char)needle[length])) return 0;
        word[length] = (char)rtk_lower((unsigned char)needle[length]); length++;
    }
    if (length < 3) return 0;
    word[length] = 0; unsigned grams[126]; for (size_t i = 0; i + 2 < length; i++) grams[i] = rtk_gram(word + i);
    rtk_lock();
    if (rtk_disabled) { rtk_unlock(); return 0; }
    rt_hit *hits = NULL; size_t used = 0, capacity = 0;
    for (size_t page = 0; page < rtk_words.count; page++) {
        const unsigned char *bits = RTK_FILTER(page); size_t checked = 0;
        while (checked + 2 < length && (bits[grams[checked] / 8] & (1u << (grams[checked] & 7)))) checked++;
        if (checked + 2 < length) continue;
        const unsigned char *data = rtk_words.pages[page]; size_t base = page * RTK_PAGE, end = rtk_word_end - base;
        if (end > RTK_PAGE) end = RTK_PAGE;
        for (size_t pos = 0; pos + length <= end;) {
            const unsigned char *found = memmem(data + pos, end - pos, word, length); if (!found) break;
            pos = (size_t)(found - data); size_t match = base + pos; uint32_t lo = 0, hi = rtk_nterms;
            while (lo < hi) { uint32_t mid = lo + (hi - lo) / 2; if (RTK_TERM(mid)->word <= match) lo = mid + 1; else hi = mid; }
            if (!lo) { pos += length; continue; }
            const rtk_term *t = RTK_TERM(lo - 1);
            if (match + length > (size_t)t->word + t->length) { pos += length; continue; }
            pos = (size_t)t->word + t->length + 1 - base;
            if (t->count < 3) {
                if (t->count && !rtk_push_hit(t->head, &hits, &used, &capacity)) goto fallback;
                if (t->count == 2 && !rtk_push_hit(t->row, &hits, &used, &capacity)) goto fallback;
            } else for (uint32_t h = t->head; h != RTK_NONE; h = rtk_next(rtk_block(h))) {
                const unsigned char *b = rtk_block(h); size_t at = 0, limit = rtk_used(b); uint32_t row = 0;
                while (at < limit) {
                    row += rtk_get(b + 10, &at);
                    if (!rtk_push_hit(row, &hits, &used, &capacity)) goto fallback;
                }
            }
        }
    }
    if (used > 1) qsort(hits, used, sizeof(*hits), rtk_hit_cmp);
    size_t count = 0;
    for (size_t i = 0; i < used; i++)
        if (!count || hits[i].fid != hits[count - 1].fid || hits[i].offset != hits[count - 1].offset) hits[count++] = hits[i];
    *out = hits; *n = count; rtk_unlock(); return 1;
fallback:
    free(hits); rtk_unlock(); return 0;
}
static inline int rt_query(const char *needle, rt_hit **out, size_t *n) { return rt_lookup(needle, out, n); }
static inline size_t rt_bytes(void) { rtk_lock(); size_t n = rtk_memory; rtk_unlock(); return n; }
static void rtk_clear_locked(void) {
    rtk_trim(&rtk_terms, 0); rtk_trim(&rtk_rows, 0); rtk_trim(&rtk_anchors, 0); rtk_trim(&rtk_words, 0); rtk_trim(&rtk_filters, 0);
    for (unsigned c = 0; c < 3; c++) { rtk_trim(rtk_posts + c, 0); rtk_nblocks[c] = 0; rtk_freeblocks[c] = RTK_NONE; }
    rtk_slots = rtk_resize(rtk_slots, rtk_slotcap * sizeof(*rtk_slots), 0);
    rtk_fslots = rtk_resize(rtk_fslots, rtk_fslotcap * sizeof(*rtk_fslots), 0);
    rtk_files = rtk_resize(rtk_files, rtk_filecap * sizeof(*rtk_files), 0);
    rtk_nterms = rtk_nrows = rtk_row_last = 0; rtk_nposts = 0; rtk_row_end = 0;
    rtk_word_end = rtk_slotcap = rtk_fslotcap = rtk_fkeys = rtk_nfiles = rtk_filecap = rtk_deadfiles = 0;
    rtk_deadposts = rtk_deadrows = 0;
}
static void rtk_disable_locked(void) {
    /* Readers must never interpret a partially indexed workspace as zero hits. */
    rtk_clear_locked();
    rtk_disabled = 1;
    fprintf(stderr, "rstokens: token memory limit or allocation failure; using file candidates\n");
}
static inline void rt_remove(uint32_t fid) {
    rtk_lock();
    if (!rtk_disabled) {
        rtk_remove_locked(fid);
        if (!rtk_maybe_collect()) rtk_disable_locked();
    }
    rtk_unlock();
}
static inline void rt_add(uint32_t fid, const char *data, size_t n) {
    if (n > UINT32_MAX || (!data && n)) rtk_fail("invalid or oversized file buffer");
    rtk_lock();
    if (!rtk_disabled && !rtk_add_locked(fid, data, n)) rtk_disable_locked();
    rtk_unlock();
}
static inline int rt_enabled(void) { rtk_lock(); int enabled = !rtk_disabled; rtk_unlock(); return enabled; }
static inline void rt_reset(void) {
    rtk_lock(); rtk_clear_locked(); rtk_disabled = 0; rtk_unlock();
}

#endif
