#pragma once
// Lighter barriers around the game's compute dispatches (Settings → Performance → Lighter compute barriers; the idea is
// Polar's, hidayat077/Polar, "A full barrier after every dispatch" and "A full barrier between the game's compute
// dispatches"; written again here for this executor).
//
// The executor recorded a full barrier (ALL_COMMANDS → ALL_COMMANDS, every write to every read) before and after every
// dispatch of the game. On a phone GPU each one drains the whole GPU and flushes its caches. Now, while everything
// recorded into a command buffer since its last full barrier is the game's dispatches:
//   - the barrier after a dispatch is owed, not recorded;
//   - the next dispatch gets a compute → compute barrier instead of the owed one (and none before it);
//   - the game's own barrier in such a stretch is merged into the owed one;
//   - any other GPU work (a copy, a clear, a fill, a render pass, a timestamp, a query copy, a barrier of the host's,
//     the host's own dispatches, the end of the command buffer) first gets the owed barrier as compute → everything.
// The last step does not depend on the executor knowing who records what: the Vulkan functions that record work are
// wrapped (volk's pointers) and settle the owed barrier of their command buffer first.
//
// Plain Vulkan 1.0 barriers only: nothing a driver has to support beyond what every Vulkan GPU has. Fallbacks:
//   - <datos>/sin_barreras_compute (live, the Settings switch): full barriers as before;
//   - a wrapper that cannot be installed (a function the driver does not give) turns the whole thing off;
//   - a lost GPU (VK_ERROR_DEVICE_LOST) in a session that used it writes <datos>/barreras_compute_off.txt with the
//     driver's name and version: from the next start that driver gets full barriers again (a new driver tries again).

#include <cstdint>

#include "nnsdk/nvn/vk.h"

namespace nvn::corder {

// After vkCreateDevice, before any recording. driver: what gpu.txt names (device name + driver version), for the
// lost-GPU fallback.
void install(const VkContext& c);
// Installed, not disabled after a lost GPU (does not look at the live switch: the executor does).
bool available();

// The executor's side (the thread recording cb).
bool compute_only(VkCommandBuffer cb);       // since its last full barrier only the game's dispatches were recorded
void full_barrier_recorded(VkCommandBuffer cb);  // a full barrier: nothing owed, a compute-only stretch begins
void covered(VkCommandBuffer cb);                // the barrier about to be recorded is full: what is owed is covered
// Before a dispatch in a compute-only stretch: the compute → compute barrier if one is owed. true if it recorded one.
bool before_dispatch(VkCommandBuffer cb);
void dispatched(VkCommandBuffer cb);  // the barrier after it is owed
// The game's dispatch itself, through the driver's own function (the wrapped one would settle what it just owes).
void cmd_dispatch(VkCommandBuffer cb, uint32_t x, uint32_t y, uint32_t z);
void cmd_dispatch_indirect(VkCommandBuffer cb, VkBuffer buffer, VkDeviceSize offset);

// A lost GPU: if the lighter barriers were used this session, remembered for this driver.
void gpu_lost();

// Profile (every thread, relaxed): owed barriers that were settled as compute → everything, compute → compute barriers,
// full barriers not recorded (the executor's before/after a dispatch, the game's merged).
struct Stats {
    uint64_t settled = 0, compute = 0, saved = 0;
};
Stats take_stats();
void note_saved(uint64_t n = 1);

}  // namespace nvn::corder
