// Force-included into every AMD FidelityFX SDK 1.1.4 source compiled for the Linux FSR 3.1 library
// (libnhupscale_fsr3.so). The SDK is written for MSVC; these are the few MSVC-only names it uses.
// Our own file (MIT, like the SDK). The SDK sources themselves are compiled unmodified from the local checkout.
#pragma once
#ifdef __cplusplus
#include <cstddef>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cwchar>
#include <cmath>
#include <codecvt>
#include <locale>
#include <string>
#include <cstdarg>

// FFX_API_ENTRY is __declspec(dllexport): export exactly the ffx* entry points (everything else is hidden).
#define __declspec(x) __attribute__((visibility("default")))

#ifndef _countof
#define _countof(a) (sizeof(a) / sizeof((a)[0]))
#endif

inline int wcscpy_s(wchar_t *dst, size_t n, const wchar_t *src) {
    if (!dst || n == 0) return 22;
    if (!src) src = L"";
    std::wcsncpy(dst, src, n - 1);
    dst[n - 1] = 0;
    return 0;
}
template <size_t N> inline int wcscpy_s(wchar_t (&dst)[N], const wchar_t *src) { return wcscpy_s(dst, N, src); }
inline int strcpy_s(char *dst, size_t n, const char *src) {
    if (!dst || n == 0) return 22;
    if (!src) src = "";
    std::strncpy(dst, src, n - 1);
    dst[n - 1] = 0;
    return 0;
}
template <size_t N> inline int strcpy_s(char (&dst)[N], const char *src) { return strcpy_s(dst, N, src); }
inline int wcscat_s(wchar_t *dst, size_t n, const wchar_t *src) {
    size_t l = std::wcslen(dst);
    return l < n ? wcscpy_s(dst + l, n - l, src) : 22;
}
template <size_t N> inline int wcscat_s(wchar_t (&dst)[N], const wchar_t *src) { return wcscat_s(dst, N, src); }
#define FFX_UNUSED(x)               ((void)(x))
inline int sprintf_s(char *dst, size_t n, const char *fmt, ...) {
    va_list a;
    va_start(a, fmt);
    int r = std::vsnprintf(dst, n, fmt, a);
    va_end(a);
    return r;
}
#endif
