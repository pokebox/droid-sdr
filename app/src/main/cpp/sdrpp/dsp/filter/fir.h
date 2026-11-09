#pragma once
#include <mutex>
#include "../processor.h"
#include "../taps/tap.h"

namespace dsp::filter {
    template <class D, class T>
    class FIR : public Processor<D, D> {
        using base_type = Processor<D, D>;
    public:
        FIR() {}

        FIR(stream<D>* in, tap<T>& taps) { init(in, taps); }

        ~FIR() {
            if (!base_type::_block_init) { return; }
            base_type::stop();
            buffer::free(buffer);
        }

        virtual void init(stream<D>* in, tap<T>& taps) {
            _taps = taps;

            // Allocate and clear buffer
            buffer = buffer::alloc<D>(STREAM_BUFFER_SIZE + 64000);
            bufStart = &buffer[_taps.size - 1];
            buffer::clear<D>(buffer, _taps.size - 1);

            base_type::init(in);
        }

        virtual void setTaps(tap<T>& taps) {
            assert(base_type::_block_init);
            std::lock_guard<std::recursive_mutex> lck(base_type::ctrlMtx);
            base_type::tempStop();

            // 与 process() 互斥再改抽头/缓冲。本块的线程通常没启动（由 RxVFO
            // 直接调用 process 驱动），tempStop 停不住那条线程，所以必须自己锁。
            {
                std::lock_guard<std::mutex> dlck(_dataMtx);
                int oldTC = _taps.size;
                _taps = taps;

                // Update start of buffer
                bufStart = &buffer[_taps.size - 1];

                // Move existing data to make transition seemless
                if (_taps.size < oldTC) {
                    memmove(buffer, &buffer[oldTC - _taps.size], (_taps.size - 1) * sizeof(D));
                }
                else if (_taps.size > oldTC) {
                    memmove(&buffer[_taps.size - oldTC], buffer, (oldTC - 1) * sizeof(D));
                    buffer::clear<D>(buffer, _taps.size - oldTC);
                }
            }

            base_type::tempStart();
        }

        virtual void reset() {
            assert(base_type::_block_init);
            std::lock_guard<std::recursive_mutex> lck(base_type::ctrlMtx);
            base_type::tempStop();
            {
                std::lock_guard<std::mutex> dlck(_dataMtx);
                buffer::clear<D>(buffer, _taps.size - 1);
            }
            base_type::tempStart();
        }

        inline int process(int count, const D* in, D* out) {
            // 与 setTaps 互斥：RxVFO 线程直接驱动本块（本块自己没有线程），
            // 抽头/缓冲若在卷积途中被替换，会读到已释放的抽头数组或错位的延迟线。
            std::lock_guard<std::mutex> lck(_dataMtx);
            // Copy data to work buffer
            memcpy(bufStart, in, count * sizeof(D));
            
            // Do convolution
            for (int i = 0; i < count; i++) {
                if constexpr (std::is_same_v<D, float> && std::is_same_v<T, float>) {
                    volk_32f_x2_dot_prod_32f(&out[i], &buffer[i], _taps.taps, _taps.size);
                }
                if constexpr ((std::is_same_v<D, complex_t> || std::is_same_v<D, stereo_t>) && std::is_same_v<T, float>) {
                    volk_32fc_32f_dot_prod_32fc((lv_32fc_t*)&out[i], (lv_32fc_t*)&buffer[i], _taps.taps, _taps.size);
                }
                if constexpr ((std::is_same_v<D, complex_t> || std::is_same_v<D, stereo_t>) && std::is_same_v<T, complex_t>) {
                    volk_32fc_x2_dot_prod_32fc((lv_32fc_t*)&out[i], (lv_32fc_t*)&buffer[i], (lv_32fc_t*)_taps.taps, _taps.size);
                }
            }

            // Move unused data
            memmove(buffer, &buffer[count], (_taps.size - 1) * sizeof(D));

            return count;
        }

        virtual int run() {
            int count = base_type::_in->read();
            if (count < 0) { return -1; }

            process(count, base_type::_in->readBuf, base_type::out.writeBuf);

            base_type::_in->flush();
            if (!base_type::out.swap(count)) { return -1; }
            return count;
        }

    protected:
        tap<T> _taps;
        D* buffer;
        D* bufStart;
        /** 保护 _taps / buffer / bufStart，与 process() 互斥（见 setTaps 注释）。 */
        std::mutex _dataMtx;
    };
}