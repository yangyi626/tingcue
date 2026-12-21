// SPDX-License-Identifier: AGPL-3.0-only
#define MBEDTLS_AES_C
#define MBEDTLS_AES_ONLY_128_BIT_KEY_LENGTH
#define MBEDTLS_GCM_C
#define MBEDTLS_BLOCK_CIPHER_C
#define MBEDTLS_PLATFORM_C
#define MBEDTLS_PLATFORM_NO_STD_FUNCTIONS
#define MBEDTLS_PLATFORM_MEMORY
#define MBEDTLS_PLATFORM_CALLOC_MACRO tc_calloc
#define MBEDTLS_PLATFORM_FREE_MACRO tc_free
#include <stddef.h>
void *tc_calloc(size_t, size_t);
void tc_free(void *);
