#pragma once
/**
 * 主机侧编译用的 android/log.h 桩。
 *
 * radio_engine.cpp 只用 __android_log_print + 几个优先级常量；这里打到 stderr，
 * 跑 mode_switch_test / dsp_selftest 时能直接看到引擎日志。
 */
#include <stdarg.h>
#include <stdio.h>

enum {
    ANDROID_LOG_INFO = 4,
    ANDROID_LOG_WARN = 5,
    ANDROID_LOG_ERROR = 6,
    ANDROID_LOG_DEBUG = 3
};

static inline int __android_log_print(int prio, const char* tag, const char* fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    fprintf(stderr, "[%s] ", tag);
    vfprintf(stderr, fmt, ap);
    va_end(ap);
    fprintf(stderr, "\n");
    (void)prio;
    return 0;
}
