#pragma once
// Threads that call the GPU driver's shader compiler (vkCreateShaderModule / vkCreate*Pipelines) or translate shaders:
// 8 MiB of stack, like a process's main thread, instead of bionic's default of about 1 MiB. A compiler recursing over a
// long chain of instructions can overflow 1 MiB (Polar, hidayat077/Polar: Qualcomm's compiler, SEGV in the guard page
// under a pipeline thread's stack). Only the pages the stack really reaches are used. If the system refuses that size,
// the thread starts with the default stack as before.

#include <pthread.h>

#include <cstdio>
#include <functional>
#include <thread>
#include <utility>

namespace nvn {

inline void start_big_stack_thread(std::function<void()> fn) {
    constexpr size_t kStack = 8u << 20;
    auto* job = new std::function<void()>(std::move(fn));
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    pthread_t t;
    const bool big = pthread_attr_setstacksize(&attr, kStack) == 0 &&
                     pthread_create(&t, &attr, [](void* p) -> void* {
                         auto* f = static_cast<std::function<void()>*>(p);
                         (*f)();
                         delete f;
                         return nullptr;
                     }, job) == 0;
    pthread_attr_destroy(&attr);
    if (big) return;
    printf("[nvn] a compiler thread with 8 MiB of stack could not be made: default stack\n");
    std::thread([job] {
        (*job)();
        delete job;
    }).detach();
}

}  // namespace nvn
