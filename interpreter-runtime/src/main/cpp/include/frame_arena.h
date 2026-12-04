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
// Per-thread bump-allocator arena for IntFrame storage, replacing the Kotlin Frame's two heap allocations
// per interpret() with a pointer move.
//
// Each `interpret()` pushes a mark, allocates its locals and stack, and pops back to the mark on exit; marks
// nest for recursive calls. Segments are 64 KB, chained on overflow and reused rather than freed.

#pragma once

#include <cstdint>
#include <cstddef>
#include <new>

namespace hotswan {

class FrameArena {
public:
    // 64 KB segments fit about 32 medium-sized frames.
    static constexpr size_t kSegmentSize = 64 * 1024;

    FrameArena() = default;
    ~FrameArena();

    FrameArena(const FrameArena&) = delete;
    FrameArena& operator=(const FrameArena&) = delete;

    // Allocates `size` bytes aligned to `align` (default 16, wide enough for any primitive on ARM/x86).
    // Returns nullptr if a new segment cannot be allocated; the caller falls back.
    void* alloc(size_t size, size_t align = 16);

    // Typed convenience. T must be trivially destructible: the arena does not call destructors on pop.
    template <typename T>
    T* alloc_array(size_t n) {
        return static_cast<T*>(alloc(sizeof(T) * n, alignof(T)));
    }

    // Mark / restore for nested interpret() calls; see the file header.
    struct Mark {
        void* segment;
        size_t cursor;
    };
    Mark push_mark() noexcept;
    void pop_to_mark(Mark mark) noexcept;

    // Test/diagnostic: number of segments currently chained.
    size_t segment_count() const noexcept { return num_segments_; }

    // The calling thread's arena, created on first access. Never null.
    static FrameArena& thread_local_instance() noexcept;

private:
    struct Segment {
        Segment* next;
        size_t   capacity;
        size_t   cursor;
        // Data bytes follow the header inline: placement new for the header, then
        // `reinterpret_cast<uint8_t*>(this + 1)` for the data.
    };

    Segment* head_ = nullptr;     // currently-allocating segment
    Segment* root_ = nullptr;     // first segment (head_ walks forward through chain)
    size_t   num_segments_ = 0;

    // Grows by appending a fresh segment after `head_`. Returns the new head, or nullptr on OOM.
    Segment* grow();

    // Align cursor to the requested boundary inside `seg`.
    static size_t align_up(size_t cursor, size_t align) noexcept {
        return (cursor + align - 1) & ~(align - 1);
    }
};

}  // namespace hotswan
