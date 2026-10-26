#pragma once
/**
 * SDR++ 的 `utils/flog.h` 桩。
 *
 * rds.cpp 保留了上游的 `#include <utils/flog.h>`（源码不改，方便日后跟上游对齐），
 * 但 RDS 解码器里并没有实际的日志调用。这里给一个空实现，
 * 真要用时按 Android log 输出。
 */
#ifdef __ANDROID__
#include <android/log.h>
#define FLOG_TAG "sdr-rds"
namespace flog {
    template <typename... A> inline void info(const char* f, A... a) { __android_log_print(ANDROID_LOG_INFO, FLOG_TAG, f, a...); }
    template <typename... A> inline void warn(const char* f, A... a) { __android_log_print(ANDROID_LOG_WARN, FLOG_TAG, f, a...); }
    template <typename... A> inline void error(const char* f, A... a) { __android_log_print(ANDROID_LOG_ERROR, FLOG_TAG, f, a...); }
    template <typename... A> inline void debug(const char* f, A... a) { __android_log_print(ANDROID_LOG_DEBUG, FLOG_TAG, f, a...); }
}
#else
namespace flog {
    template <typename... A> inline void info(const char*, A...) {}
    template <typename... A> inline void warn(const char*, A...) {}
    template <typename... A> inline void error(const char*, A...) {}
    template <typename... A> inline void debug(const char*, A...) {}
}
#endif
