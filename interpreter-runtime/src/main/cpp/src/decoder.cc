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
// NativeBridge_decodeMethod implementation.
//
// Converts the three JNI IntArrays (opcodes, operands, operandOffsets) into a packed
// [hotswan::NativeMethod]. The NativeMethod is heap-allocated and its address returned as the opaque jlong
// handle Kotlin passes back on every later run() call.

#include "compact_ir.h"
#include "hotswan_interp.h"

#include <jni.h>

namespace hotswan {

jlong NativeBridge_decodeMethod(
    JNIEnv* env,
    jintArray j_opcodes,
    jintArray j_operands,
    jintArray j_operand_offsets,
    jint max_locals,
    jint max_stack) {
    if (j_opcodes == nullptr || j_operands == nullptr || j_operand_offsets == nullptr) {
        return 0;  // Caller falls back to Kotlin path.
    }

    const jsize n_op = env->GetArrayLength(j_opcodes);
    const jsize n_oper = env->GetArrayLength(j_operands);
    const jsize n_off = env->GetArrayLength(j_operand_offsets);
    if (n_op != n_oper || n_op != n_off) {
        return 0;  // Malformed input.
    }

    auto* method = new NativeMethod();
    method->max_locals = max_locals;
    method->max_stack = max_stack;
    method->reserve(static_cast<size_t>(n_op));
    method->opcodes.resize(static_cast<size_t>(n_op));
    method->operands.resize(static_cast<size_t>(n_op));
    method->operand_offsets.resize(static_cast<size_t>(n_op));

    if (n_op > 0) {
        env->GetIntArrayRegion(j_opcodes, 0, n_op, method->opcodes.data());
        env->GetIntArrayRegion(j_operands, 0, n_op, method->operands.data());
        env->GetIntArrayRegion(j_operand_offsets, 0, n_op, method->operand_offsets.data());
    }
    return reinterpret_cast<jlong>(method);
}

void NativeBridge_freeMethod(jlong handle) {
    if (handle == 0) return;
    auto* method = reinterpret_cast<NativeMethod*>(handle);
    delete method;
}

}  // namespace hotswan
