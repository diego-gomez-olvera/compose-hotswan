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
// Compact IR encoding for the native dispatch loop.
//
// The Kotlin decoder (NativeBridge.kt) walks the ASM tree once per MethodNode and emits three parallel
// arrays:
//
//   opcodes[i]         JVMS opcode for instruction i (-1 for pseudo nodes:
//                      LabelNode/FrameNode/LineNumberNode)
//   operands[i]        single packed int operand for instruction i (variable index, branch-target pc,
//                      constant value for small ICONST/BIPUSH, etc.)
//   operandOffsets[i]  reserved for wide-operand pool indices (LDC of a String, multi-operand
//                      instructions); currently 0 everywhere, since every supported opcode fits in a
//                      single inline operand.
//
// Lookups by pc are O(1) over flat arrays. Branch targets are resolved at decode time from ASM LabelNode
// references to final pcs in the same arrays, so a taken branch is `pc = operands[pc]`.

#pragma once

#include <cstdint>
#include <cstddef>
#include <vector>

namespace hotswan {

// ─── Native method record ────────────────────────────────────────────────────
//
// Owned by the C++ side; the Kotlin side holds an opaque jlong handle (cast to NativeMethod*), and
// `freeMethod` deletes the record. One `new NativeMethod`; the vectors manage their own storage.

struct NativeMethod {
    // Verifier-trusted frame dimensions, used to size the bump-arena frame.
    int32_t max_locals;
    int32_t max_stack;

    // Instruction-count = opcodes.size() == operands.size() == operandOffsets.size().
    std::vector<int32_t> opcodes;
    std::vector<int32_t> operands;
    std::vector<int32_t> operand_offsets;  // reserved: wide-operand pool indices

    // Builder convenience.
    void reserve(size_t n) {
        opcodes.reserve(n);
        operands.reserve(n);
        operand_offsets.reserve(n);
    }
};

// ─── Sentinel opcodes ────────────────────────────────────────────────────────
//
// JVMS opcodes use 0..201. We use the negative space for sentinels.

constexpr int32_t OP_NOP_SENTINEL = -1;  // matches ASM's pseudo-node opcode

// ─── Run result ──────────────────────────────────────────────────────────────
//
// The dispatch loop returns one of:
//   - OK: normal completion
//   - UNSUPPORTED_OPCODE: the caller falls back to the Kotlin interpreter
//   - DECODE_INVALID: the method ended without a return
// Exceptions are raised separately through JNI Throw.

enum class RunResult : int32_t {
    OK = 0,
    UNSUPPORTED_OPCODE = 1,    // not covered natively; signals a fallback
    DECODE_INVALID = 2,
};

}  // namespace hotswan
