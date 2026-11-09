#pragma once
/**
 * 标量 volk 桩。
 *
 * SDR++ 的 dsp 头文件依赖 VOLK 的 SIMD 内核。Android 上不想再引一条交叉编译链
 * （volk 还要拉 cpu_features 子模块），所以这里只实现被 dsp 用到的内核，
 * 用最朴素的标量循环——数学结果一致，只是没有 SIMD 加速。
 *
 * 1024–4096 点的运算量对现代手机 CPU 可以忽略，换来的是依赖只剩 libusb + libhackrf。
 *
 * 注意：lv_32fc_t 必须是 {float,float} 的内存布局，dsp 侧会把 dsp::complex_t*
 * 直接强转成 lv_32fc_t*。
 */
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>

typedef struct {
    float re;
    float im;
} lv_32fc_t;

static inline lv_32fc_t lv_cmake(float re, float im) {
    lv_32fc_t v;
    v.re = re;
    v.im = im;
    return v;
}

static inline void* volk_malloc(size_t size, size_t alignment) {
    (void)alignment;
    return malloc(size);
}

static inline void volk_free(void* ptr) { free(ptr); }

static inline size_t volk_get_alignment(void) { return 16; }

static inline void volk_32f_x2_dot_prod_32f(float* result, const float* input, const float* taps, unsigned int n) {
    float acc = 0.0f;
    for (unsigned int i = 0; i < n; i++) { acc += input[i] * taps[i]; }
    *result = acc;
}

static inline void volk_32f_accumulator_s32f(float* result, const float* input, unsigned int n) {
    float acc = 0.0f;
    for (unsigned int i = 0; i < n; i++) { acc += input[i]; }
    *result = acc;
}

static inline void volk_32fc_magnitude_32f(float* mag, const lv_32fc_t* in, unsigned int n) {
    for (unsigned int i = 0; i < n; i++) { mag[i] = sqrtf(in[i].re * in[i].re + in[i].im * in[i].im); }
}

static inline void volk_32fc_32f_dot_prod_32fc(lv_32fc_t* result, const lv_32fc_t* input, const float* taps, unsigned int n) {
    float re = 0.0f, im = 0.0f;
    for (unsigned int i = 0; i < n; i++) {
        re += input[i].re * taps[i];
        im += input[i].im * taps[i];
    }
    result->re = re;
    result->im = im;
}

static inline void volk_32fc_x2_dot_prod_32fc(lv_32fc_t* result, const lv_32fc_t* a, const lv_32fc_t* b, unsigned int n) {
    float re = 0.0f, im = 0.0f;
    for (unsigned int i = 0; i < n; i++) {
        // conj(a) * b 是 VOLK 的约定
        re += a[i].re * b[i].re + a[i].im * b[i].im;
        im += a[i].re * b[i].im - a[i].im * b[i].re;
    }
    result->re = re;
    result->im = im;
}

static inline void volk_32f_x2_interleave_32fc(lv_32fc_t* out, const float* iBuf, const float* qBuf, unsigned int n) {
    for (unsigned int i = 0; i < n; i++) {
        out[i].re = iBuf[i];
        out[i].im = qBuf[i];
    }
}

static inline void volk_32fc_deinterleave_real_32f(float* out, const lv_32fc_t* in, unsigned int n) {
    for (unsigned int i = 0; i < n; i++) { out[i] = in[i].re; }
}

static inline void volk_32fc_x2_multiply_32fc(lv_32fc_t* c, const lv_32fc_t* a, const lv_32fc_t* b, unsigned int n) {
    for (unsigned int i = 0; i < n; i++) {
        float re = a[i].re * b[i].re - a[i].im * b[i].im;
        float im = a[i].re * b[i].im + a[i].im * b[i].re;
        c[i].re = re;
        c[i].im = im;
    }
}

static inline void volk_32fc_conjugate_32fc(lv_32fc_t* c, const lv_32fc_t* a, unsigned int n) {
    for (unsigned int i = 0; i < n; i++) {
        c[i].re = a[i].re;
        c[i].im = -a[i].im;
    }
}

static inline void volk_32fc_32f_multiply_32fc(lv_32fc_t* c, const lv_32fc_t* a, const float* b, unsigned int n) {
    for (unsigned int i = 0; i < n; i++) {
        c[i].re = a[i].re * b[i];
        c[i].im = a[i].im * b[i];
    }
}

/**
 * 相位累加旋转器。两个名字在源码里都出现（rotator 传值、rotator2 传地址），
 * 语义相同：逐样本乘上当前相位，然后相位按增量推进。
 *
 * **必须周期性归一化相位模长**：每次复数乘都有 float 舍入误差，|phase| 会缓慢
 * 偏离 1，而且误差是**乘性累积**的。实测 8 MS/s 下相位模长每 12 秒涨约 3 dB：
 * 静噪电平从 114 dB 一路涨到 156 dB（远超门限上限 0 dB，于是"拉满也无法静噪"）。
 * 每 1024 个样本归一化一次，8 MS/s 也只有 ~8k 次 sqrt/秒，代价可忽略。
 */
static inline void volk_32fc_s32fc_x2_rotator2_32fc(lv_32fc_t* out, const lv_32fc_t* in,
                                                    const lv_32fc_t* phaseInc, lv_32fc_t* phase,
                                                    unsigned int n) {
    float pr = phase->re, pi = phase->im;
    const float dr = phaseInc->re, di = phaseInc->im;

    // 进块先拉回单位圆：上一块留下的漂移在这里被清掉
    {
        const float m = sqrtf(pr * pr + pi * pi);
        if (m > 1e-6f) { pr /= m; pi /= m; }
    }

    for (unsigned int i = 0; i < n; i++) {
        float re = in[i].re * pr - in[i].im * pi;
        float im = in[i].re * pi + in[i].im * pr;
        out[i].re = re;
        out[i].im = im;
        float nr = pr * dr - pi * di;
        pi = pr * di + pi * dr;
        pr = nr;
        if ((i & 1023) == 1023) {
            const float m = sqrtf(pr * pr + pi * pi);
            if (m > 1e-6f) { pr /= m; pi /= m; }
        }
    }
    phase->re = pr;
    phase->im = pi;
}

static inline void volk_32fc_s32fc_x2_rotator_32fc(lv_32fc_t* out, const lv_32fc_t* in,
                                                   lv_32fc_t phaseInc, lv_32fc_t* phase,
                                                   unsigned int n) {
    volk_32fc_s32fc_x2_rotator2_32fc(out, in, &phaseInc, phase, n);
}

static inline void volk_32f_x2_multiply_32f(float* c, const float* a, const float* b, unsigned int n) {
    for (unsigned int i = 0; i < n; i++) { c[i] = a[i] * b[i]; }
}

static inline void volk_32f_x2_add_32f(float* c, const float* a, const float* b, unsigned int n) {
    for (unsigned int i = 0; i < n; i++) { c[i] = a[i] + b[i]; }
}

static inline void volk_32f_x2_subtract_32f(float* c, const float* a, const float* b, unsigned int n) {
    for (unsigned int i = 0; i < n; i++) { c[i] = a[i] - b[i]; }
}

static inline void volk_32f_s32f_multiply_32f(float* c, const float* a, float scalar, unsigned int n) {
    for (unsigned int i = 0; i < n; i++) { c[i] = a[i] * scalar; }
}

static inline void volk_32f_index_max_32u(uint32_t* target, const float* src, uint32_t n) {
    if (!n) { *target = 0; return; }
    uint32_t idx = 0;
    float best = src[0];
    for (uint32_t i = 1; i < n; i++) {
        if (src[i] > best) { best = src[i]; idx = i; }
    }
    *target = idx;
}

static inline void volk_32f_s32f_convert_16i(int16_t* out, const float* in, float scalar, unsigned int n) {
    for (unsigned int i = 0; i < n; i++) {
        float v = in[i] * scalar;
        if (v > 32767.0f) { v = 32767.0f; }
        if (v < -32768.0f) { v = -32768.0f; }
        out[i] = (int16_t)lrintf(v);
    }
}

static inline void volk_32f_s32f_convert_8i(int8_t* out, const float* in, float scalar, unsigned int n) {
    for (unsigned int i = 0; i < n; i++) {
        float v = in[i] * scalar;
        if (v > 127.0f) { v = 127.0f; }
        if (v < -128.0f) { v = -128.0f; }
        out[i] = (int8_t)lrintf(v);
    }
}

static inline void volk_16i_s32f_convert_32f(float* out, const int16_t* in, float scalar, unsigned int n) {
    for (unsigned int i = 0; i < n; i++) { out[i] = (float)in[i] / scalar; }
}

static inline void volk_8i_s32f_convert_32f(float* out, const int8_t* in, float scalar, unsigned int n) {
    for (unsigned int i = 0; i < n; i++) { out[i] = (float)in[i] / scalar; }
}
