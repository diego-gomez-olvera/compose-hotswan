// Designed and developed by 2026 skydoves (Jaewoong Eum)
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
//
// FrameArena implementation.

#include "frame_arena.h"

#include <cstdlib>
#include <cstring>
#include <new>

namespace hotswan {

FrameArena::~FrameArena() {
    Segment* seg = root_;
    while (seg != nullptr) {
        Segment* next = seg->next;
        std::free(seg);
        seg = next;
    }
}

void* FrameArena::alloc(size_t size, size_t align) {
    if (size == 0) return nullptr;

    if (head_ == nullptr) {
        head_ = grow();
        if (head_ == nullptr) return nullptr;  // OOM
    }

    // Try the current head; if the allocation does not fit, walk forward or grow.
    while (true) {
        const size_t aligned = align_up(head_->cursor, align);
        if (aligned + size <= head_->capacity) {
            head_->cursor = aligned + size;
            return reinterpret_cast<uint8_t*>(head_ + 1) + aligned;
        }
        // Does not fit: advance to the next segment if there is one, else grow.
        if (head_->next != nullptr) {
            head_ = head_->next;
            head_->cursor = 0;  // reset reused segment
            continue;
        }
        head_ = grow();
        if (head_ == nullptr) return nullptr;
    }
}

FrameArena::Mark FrameArena::push_mark() noexcept {
    return Mark{ head_, head_ ? head_->cursor : 0 };
}

void FrameArena::pop_to_mark(Mark mark) noexcept {
    // Rewind to the marked segment and cursor. Segments after it need no explicit reset: the next alloc
    // that overflows head_ resets each one on entry (`head_->cursor = 0`).
    head_ = static_cast<Segment*>(mark.segment);
    if (head_ == nullptr) return;
    head_->cursor = mark.cursor;
}

FrameArena::Segment* FrameArena::grow() {
    const size_t total = sizeof(Segment) + kSegmentSize;
    void* mem = std::malloc(total);
    if (mem == nullptr) return nullptr;
    auto* seg = new (mem) Segment{};
    seg->next = nullptr;
    seg->capacity = kSegmentSize;
    seg->cursor = 0;
    if (root_ == nullptr) {
        root_ = seg;
    } else {
        // Append at the end of the chain so mark/restore semantics stay stable (segments are never
        // reordered).
        Segment* tail = root_;
        while (tail->next != nullptr) tail = tail->next;
        tail->next = seg;
    }
    ++num_segments_;
    return seg;
}

// Thread-local instance: one arena per OS thread.
namespace {
thread_local FrameArena g_thread_arena;
}  // namespace

FrameArena& FrameArena::thread_local_instance() noexcept {
    return g_thread_arena;
}

}  // namespace hotswan
