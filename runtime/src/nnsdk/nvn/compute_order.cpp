#include "nnsdk/nvn/compute_order.h"

#include <atomic>
#include <cstdio>
#include <cstring>
#include <string>

#include "nnsdk/ini.h"
#include "nnsdk/nvn/nvn.h"

namespace nvn::corder {
namespace {

// A command buffer in a compute-only stretch has a slot; owed: a dispatch since its last barrier. The slot's fields are
// only touched by the thread recording that command buffer (Vulkan wants one at a time); other threads only compare
// the handle with theirs. No free slot: that command buffer just keeps full barriers.
struct Slot {
    std::atomic<VkCommandBuffer> cb{VK_NULL_HANDLE};
    bool owed = false;
};
constexpr int kSlots = 16;
Slot g_slots[kSlots];
std::atomic<int> g_live{0};  // slots in use: with none, a wrapper only reads this

bool g_installed = false, g_disabled = false;
std::atomic<bool> g_used{false};
std::string g_driver;
std::atomic<uint64_t> g_settled{0}, g_compute{0}, g_saved{0};

PFN_vkCmdPipelineBarrier o_barrier = nullptr;
PFN_vkCmdDispatch o_dispatch = nullptr;
PFN_vkCmdDispatchIndirect o_dispatch_indirect = nullptr;

Slot* find(VkCommandBuffer cb) {
    if (!cb || g_live.load(std::memory_order_relaxed) == 0) return nullptr;
    for (Slot& s : g_slots)
        if (s.cb.load(std::memory_order_relaxed) == cb) return &s;
    return nullptr;
}

Slot* claim(VkCommandBuffer cb) {
    if (Slot* s = find(cb)) return s;
    for (Slot& s : g_slots) {
        VkCommandBuffer none = VK_NULL_HANDLE;
        if (s.cb.compare_exchange_strong(none, cb, std::memory_order_relaxed)) {
            s.owed = false;
            g_live.fetch_add(1, std::memory_order_relaxed);
            return &s;
        }
    }
    static std::atomic<bool> logged{false};
    if (!logged.exchange(true)) NVN_LOG("lighter compute barriers: no free slot (%d command buffers at once)\n", kSlots);
    return nullptr;
}

void release(Slot* s) {
    s->owed = false;
    s->cb.store(VK_NULL_HANDLE, std::memory_order_relaxed);
    g_live.fetch_sub(1, std::memory_order_relaxed);
}

void record(VkCommandBuffer cb, VkPipelineStageFlags dst_stages, VkAccessFlags dst_access) {
    VkMemoryBarrier b{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
    b.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
    b.dstAccessMask = dst_access;
    o_barrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, dst_stages, 0, 1, &b, 0, nullptr, 0, nullptr);
}

// Other GPU work is about to be recorded into cb: what is owed becomes compute → everything, and the stretch ends.
void work(VkCommandBuffer cb) {
    Slot* s = find(cb);
    if (!s) return;
    if (s->owed) {
        record(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
        g_settled.fetch_add(1, std::memory_order_relaxed);
    }
    release(s);
}

// Begun again, reset or freed: whatever it had is gone, nothing to record.
void forget(VkCommandBuffer cb) {
    if (Slot* s = find(cb)) release(s);
}

// One wrapper per recording function: settle cb's owed barrier, then the driver's function.
template <int I, typename P>
struct Hook;
template <int I, typename R, typename... A>
struct Hook<I, R(VKAPI_PTR*)(VkCommandBuffer, A...)> {
    using Fn = R(VKAPI_PTR*)(VkCommandBuffer, A...);
    static inline Fn orig = nullptr;
    static R VKAPI_CALL call(VkCommandBuffer cb, A... a) {
        work(cb);
        return orig(cb, a...);
    }
    static R VKAPI_CALL call_forget(VkCommandBuffer cb, A... a) {
        forget(cb);
        return orig(cb, a...);
    }
};

template <int I, typename P>
bool hook(P& fn, bool forgets = false) {
    if (!fn) return false;
    Hook<I, P>::orig = fn;
    fn = forgets ? &Hook<I, P>::call_forget : &Hook<I, P>::call;
    return true;
}

void VKAPI_CALL free_buffers(VkDevice device, VkCommandPool pool, uint32_t n, const VkCommandBuffer* cbs);
PFN_vkFreeCommandBuffers o_free = nullptr;
void VKAPI_CALL free_buffers(VkDevice device, VkCommandPool pool, uint32_t n, const VkCommandBuffer* cbs) {
    for (uint32_t i = 0; i < n; i++) forget(cbs[i]);
    o_free(device, pool, n, cbs);
}

std::string off_path() { return ::nnsdk::ini::data_dir() + "/barreras_compute_off.txt"; }

}  // namespace

void install(const VkContext& c) {
    char id[320];
    snprintf(id, sizeof id, "%s driver %u.%u.%u (0x%08x)", c.props.deviceName, VK_VERSION_MAJOR(c.props.driverVersion),
             VK_VERSION_MINOR(c.props.driverVersion), VK_VERSION_PATCH(c.props.driverVersion), c.props.driverVersion);
    g_driver = id;
    if (FILE* f = fopen(off_path().c_str(), "r")) {
        char line[384] = {};
        const bool got = fgets(line, sizeof line, f) != nullptr;
        fclose(f);
        line[strcspn(line, "\r\n")] = 0;
        if (got && g_driver == line) {
            g_disabled = true;
            NVN_LOG("lighter compute barriers: off for %s (the GPU was lost with them on: barreras_compute_off.txt)\n",
                    id);
            return;
        }
    }
    // The ones every Vulkan 1.0 driver has must all be there; vkCmdBeginRenderPass2 (1.2) only if it is.
    o_barrier = vkCmdPipelineBarrier;
    o_dispatch = vkCmdDispatch;
    o_dispatch_indirect = vkCmdDispatchIndirect;
    o_free = vkFreeCommandBuffers;
    const bool have = o_barrier && o_dispatch && o_dispatch_indirect && o_free && vkCmdCopyBuffer && vkCmdCopyImage &&
                      vkCmdBlitImage && vkCmdCopyBufferToImage && vkCmdCopyImageToBuffer && vkCmdUpdateBuffer &&
                      vkCmdFillBuffer && vkCmdClearColorImage && vkCmdClearDepthStencilImage && vkCmdResolveImage &&
                      vkCmdBeginRenderPass && vkCmdWriteTimestamp && vkCmdCopyQueryPoolResults && vkCmdResetQueryPool &&
                      vkCmdBeginQuery && vkCmdExecuteCommands && vkCmdSetEvent && vkCmdResetEvent && vkCmdWaitEvents &&
                      vkBeginCommandBuffer && vkEndCommandBuffer && vkResetCommandBuffer;
    if (!have) {
        NVN_LOG("lighter compute barriers: off (the driver lacks a recording function)\n");
        return;
    }
    hook<0>(vkCmdPipelineBarrier);
    hook<1>(vkCmdDispatch);  // the host's own dispatches (decoders, copies): the game's go through cmd_dispatch
    hook<2>(vkCmdDispatchIndirect);
    hook<3>(vkCmdCopyBuffer);
    hook<4>(vkCmdCopyImage);
    hook<5>(vkCmdBlitImage);
    hook<6>(vkCmdCopyBufferToImage);
    hook<7>(vkCmdCopyImageToBuffer);
    hook<8>(vkCmdUpdateBuffer);
    hook<9>(vkCmdFillBuffer);
    hook<10>(vkCmdClearColorImage);
    hook<11>(vkCmdClearDepthStencilImage);
    hook<12>(vkCmdResolveImage);
    hook<13>(vkCmdBeginRenderPass);
    hook<14>(vkCmdBeginRenderPass2);       // optional
    hook<15>(vkCmdBeginRenderPass2KHR);    // optional
    hook<16>(vkCmdWriteTimestamp);
    hook<17>(vkCmdCopyQueryPoolResults);
    hook<18>(vkCmdResetQueryPool);
    hook<19>(vkCmdBeginQuery);
    hook<20>(vkCmdExecuteCommands);
    hook<21>(vkCmdSetEvent);
    hook<22>(vkCmdResetEvent);
    hook<23>(vkCmdWaitEvents);
    hook<24>(vkEndCommandBuffer);  // the end of a command buffer: nothing after it is ordered with what it owes
    hook<25>(vkBeginCommandBuffer, true);
    hook<26>(vkResetCommandBuffer, true);
    vkFreeCommandBuffers = free_buffers;
    g_installed = true;
    NVN_LOG("lighter compute barriers: ready (%s)\n", id);
}

bool available() { return g_installed && !g_disabled; }

bool compute_only(VkCommandBuffer cb) { return find(cb) != nullptr; }

void full_barrier_recorded(VkCommandBuffer cb) {
    if (!available()) return;
    if (Slot* s = claim(cb)) s->owed = false;
}

void covered(VkCommandBuffer cb) {
    if (Slot* s = find(cb)) s->owed = false;
}

bool before_dispatch(VkCommandBuffer cb) {
    Slot* s = find(cb);
    if (!s || !s->owed) return false;
    record(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
           VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_UNIFORM_READ_BIT |
               VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
    s->owed = false;
    g_compute.fetch_add(1, std::memory_order_relaxed);
    return true;
}

void dispatched(VkCommandBuffer cb) {
    if (Slot* s = find(cb)) {
        s->owed = true;
        g_used.store(true, std::memory_order_relaxed);
    }
}

void cmd_dispatch(VkCommandBuffer cb, uint32_t x, uint32_t y, uint32_t z) {
    (o_dispatch ? o_dispatch : vkCmdDispatch)(cb, x, y, z);
}

void cmd_dispatch_indirect(VkCommandBuffer cb, VkBuffer buffer, VkDeviceSize offset) {
    (o_dispatch_indirect ? o_dispatch_indirect : vkCmdDispatchIndirect)(cb, buffer, offset);
}

void gpu_lost() {
    if (!g_used.load(std::memory_order_relaxed) || g_driver.empty()) return;
    if (FILE* f = fopen(off_path().c_str(), "w")) {
        fprintf(f, "%s\n", g_driver.c_str());
        fclose(f);
    }
    NVN_LOG("lighter compute barriers: the GPU was lost with them on; off for this driver from the next start "
            "(barreras_compute_off.txt; delete it to try again)\n");
}

Stats take_stats() {
    Stats s;
    s.settled = g_settled.exchange(0, std::memory_order_relaxed);
    s.compute = g_compute.exchange(0, std::memory_order_relaxed);
    s.saved = g_saved.exchange(0, std::memory_order_relaxed);
    return s;
}

void note_saved(uint64_t n) { g_saved.fetch_add(n, std::memory_order_relaxed); }

}  // namespace nvn::corder
