// SPDX-License-Identifier: AGPL-3.0-only
#include <string.h>

void *memcpy(void *to, const void *from, size_t n) {
    unsigned char *d = to;
    const unsigned char *s = from;
    while (n--) *d++ = *s++;
    return to;
}
void *memset(void *to, int c, size_t n) {
    unsigned char *d = to;
    while (n--) *d++ = c;
    return to;
}
size_t strlen(const char *s) {
    size_t n = 0;
    while (s[n]) n++;
    return n;
}
int memcmp(const void *a, const void *b, size_t n) {
    const unsigned char *x=a, *y=b;
    while (n--) {
        int diff = *x++ - *y++;
        if (diff) return diff;
    }
    return 0;
}
void __aeabi_memcpy(void *d, const void *s, size_t n) { memcpy(d,s,n); }
void __aeabi_memcpy4(void *d, const void *s, size_t n) { memcpy(d,s,n); }
void __aeabi_memclr(void *d, size_t n) { memset(d,0,n); }
void __aeabi_memclr4(void *d, size_t n) { memset(d,0,n); }
