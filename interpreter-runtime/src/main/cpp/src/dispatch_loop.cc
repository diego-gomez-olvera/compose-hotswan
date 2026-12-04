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
// Native dispatch loop for the "pure" opcode subset: int and long arithmetic, stack and local operations,
// conditional branches and returns, which run entirely in native code with no JNI callback.
//
// Anything outside the supported set (INVOKE*, GETFIELD, PUTFIELD, NEW, LDC of a reference, ATHROW,
// table/lookup switch, …) returns `RunResult::UNSUPPORTED_OPCODE`, and the Kotlin caller falls back to
// `StackInterpreter.interpret`: native code takes the hot inner loops, Kotlin handles the long tail.
//
// A switch is used rather than GNU computed goto (`&&label`) to keep the code portable; modern compilers
// lower it to the same indirect-branch table.

#include "compact_ir.h"
#include "frame_arena.h"
#include "hotswan_interp.h"

#include <jni.h>
#include <cstdint>
#include <cstring>
#include <vector>

// JVMS opcode constants (subset). Mirrors org.objectweb.asm.Opcodes.
namespace {
constexpr int32_t OP_NOP = 0;
constexpr int32_t OP_ICONST_M1 = 2;
constexpr int32_t OP_ICONST_0 = 3;
constexpr int32_t OP_ICONST_1 = 4;
constexpr int32_t OP_ICONST_2 = 5;
constexpr int32_t OP_ICONST_3 = 6;
constexpr int32_t OP_ICONST_4 = 7;
constexpr int32_t OP_ICONST_5 = 8;
constexpr int32_t OP_BIPUSH = 16;
constexpr int32_t OP_SIPUSH = 17;
constexpr int32_t OP_ILOAD = 21;
constexpr int32_t OP_ISTORE = 54;
constexpr int32_t OP_POP = 87;
constexpr int32_t OP_DUP = 89;
constexpr int32_t OP_SWAP = 95;
constexpr int32_t OP_IADD = 96;
constexpr int32_t OP_ISUB = 100;
constexpr int32_t OP_IMUL = 104;
constexpr int32_t OP_IDIV = 108;
constexpr int32_t OP_IREM = 112;
constexpr int32_t OP_INEG = 116;
constexpr int32_t OP_ISHL = 120;
constexpr int32_t OP_ISHR = 122;
constexpr int32_t OP_IUSHR = 124;
constexpr int32_t OP_IAND = 126;
constexpr int32_t OP_IOR = 128;
constexpr int32_t OP_IXOR = 130;
constexpr int32_t OP_IINC = 132;
constexpr int32_t OP_GOTO = 167;
constexpr int32_t OP_IFEQ = 153;
constexpr int32_t OP_IFNE = 154;
constexpr int32_t OP_IFLT = 155;
constexpr int32_t OP_IFGE = 156;
constexpr int32_t OP_IFGT = 157;
constexpr int32_t OP_IFLE = 158;
constexpr int32_t OP_IF_ICMPEQ = 159;
constexpr int32_t OP_IF_ICMPNE = 160;
constexpr int32_t OP_IF_ICMPLT = 161;
constexpr int32_t OP_IF_ICMPGE = 162;
constexpr int32_t OP_IF_ICMPGT = 163;
constexpr int32_t OP_IF_ICMPLE = 164;
constexpr int32_t OP_IRETURN = 172;
constexpr int32_t OP_LRETURN = 173;
constexpr int32_t OP_RETURN = 177;
// Long ops.
constexpr int32_t OP_LCONST_0 = 9;
constexpr int32_t OP_LCONST_1 = 10;
constexpr int32_t OP_LLOAD = 22;
constexpr int32_t OP_LSTORE = 55;
constexpr int32_t OP_LADD = 97;
constexpr int32_t OP_LSUB = 101;
constexpr int32_t OP_LMUL = 105;
constexpr int32_t OP_LDIV = 109;
constexpr int32_t OP_LREM = 113;
constexpr int32_t OP_LNEG = 117;
constexpr int32_t OP_LSHL = 121;
constexpr int32_t OP_LSHR = 123;
constexpr int32_t OP_LUSHR = 125;
constexpr int32_t OP_LAND = 127;
constexpr int32_t OP_LOR = 129;
constexpr int32_t OP_LXOR = 131;
constexpr int32_t OP_LCMP = 148;
constexpr int32_t OP_I2L = 133;
constexpr int32_t OP_L2I = 136;
}  // namespace

namespace hotswan {

// Operand stack and locals. Slots are int64_t so one stack carries both int and long values: int ops use
// the low 32 bits, long ops the full 64. A long takes one slot rather than the JVMS two-slot encoding,
// which is a verifier requirement this private stack does not need (the Kotlin `Frame.kt` keeps two slots
// for its own verifier contract).
//
// Locals and stack are allocated from the per-thread [FrameArena], sized to max_locals and max_stack, so a
// frame costs a single bump-pointer move instead of two heap allocations.
struct IntFrame {
    int64_t* locals;   // arena-allocated, size = max_locals
    int64_t* stack;    // arena-allocated, size = max_stack
    int32_t  sp;       // operand stack pointer (relative to stack[0])
    int32_t  max_locals;
    int32_t  max_stack;
};

namespace {

// Whether [op] is in the supported set, so the caller can reject a method with unsupported ops before
// running the dispatch loop at all.
bool isSupportedIntOp(int32_t op) {
    switch (op) {
        case OP_NOP:
        case OP_ICONST_M1: case OP_ICONST_0: case OP_ICONST_1: case OP_ICONST_2:
        case OP_ICONST_3: case OP_ICONST_4: case OP_ICONST_5:
        case OP_BIPUSH: case OP_SIPUSH:
        case OP_ILOAD: case OP_ISTORE: case OP_POP: case OP_DUP: case OP_SWAP:
        case OP_IADD: case OP_ISUB: case OP_IMUL: case OP_IDIV: case OP_IREM:
        case OP_INEG: case OP_ISHL: case OP_ISHR: case OP_IUSHR:
        case OP_IAND: case OP_IOR: case OP_IXOR: case OP_IINC:
        case OP_GOTO:
        case OP_IFEQ: case OP_IFNE: case OP_IFLT: case OP_IFGE: case OP_IFGT: case OP_IFLE:
        case OP_IF_ICMPEQ: case OP_IF_ICMPNE: case OP_IF_ICMPLT:
        case OP_IF_ICMPGE: case OP_IF_ICMPGT: case OP_IF_ICMPLE:
        case OP_IRETURN: case OP_RETURN:
        // Long ops.
        case OP_LCONST_0: case OP_LCONST_1:
        case OP_LLOAD: case OP_LSTORE:
        case OP_LADD: case OP_LSUB: case OP_LMUL: case OP_LDIV: case OP_LREM:
        case OP_LNEG:
        case OP_LSHL: case OP_LSHR: case OP_LUSHR:
        case OP_LAND: case OP_LOR: case OP_LXOR:
        case OP_LCMP:
        case OP_I2L: case OP_L2I:
        case OP_LRETURN:
        case OP_NOP_SENTINEL:  // ASM pseudo nodes
            return true;
        default:
            return false;
    }
}

}  // namespace

// How the caller (the JNI bridge) should box the value of one dispatch run.
enum class ResultKind : int32_t {
    VOID = 0,
    INT = 1,
    LONG = 2,
};

// Dispatch loop core. On IRETURN or LRETURN the value is written to [out_value] and [out_kind] is set
// accordingly; RETURN leaves [out_kind] as VOID. An unsupported opcode, and integer division by zero,
// returns UNSUPPORTED_OPCODE so the Kotlin interpreter takes over (and raises the exception). Never throws.
RunResult runDispatchLoop(
    const NativeMethod& method,
    IntFrame& frame,
    int64_t* out_value,
    ResultKind* out_kind) {
    *out_kind = ResultKind::VOID;

    const int32_t n = static_cast<int32_t>(method.opcodes.size());
    int32_t pc = 0;
    while (pc < n) {
        const int32_t op = method.opcodes[pc];
        const int32_t operand = method.operands[pc];

        // Pseudo-node skip.
        if (op == OP_NOP_SENTINEL) { ++pc; continue; }

        switch (op) {
            // ── constants ────────────────────────────────────────────────
            case OP_NOP: break;
            case OP_ICONST_M1: frame.stack[frame.sp++] = -1; break;
            case OP_ICONST_0: frame.stack[frame.sp++] = 0; break;
            case OP_ICONST_1: frame.stack[frame.sp++] = 1; break;
            case OP_ICONST_2: frame.stack[frame.sp++] = 2; break;
            case OP_ICONST_3: frame.stack[frame.sp++] = 3; break;
            case OP_ICONST_4: frame.stack[frame.sp++] = 4; break;
            case OP_ICONST_5: frame.stack[frame.sp++] = 5; break;
            case OP_BIPUSH: case OP_SIPUSH:
                frame.stack[frame.sp++] = operand;
                break;

            // ── locals ───────────────────────────────────────────────────
            case OP_ILOAD: frame.stack[frame.sp++] = frame.locals[operand]; break;
            case OP_ISTORE: frame.locals[operand] = frame.stack[--frame.sp]; break;
            case OP_IINC: frame.locals[operand & 0xFFFF] +=
                static_cast<int16_t>((method.operands[pc] >> 16) & 0xFFFF); break;

            // ── stack ────────────────────────────────────────────────────
            case OP_POP: --frame.sp; break;
            case OP_DUP: {
                int32_t top = frame.stack[frame.sp - 1];
                frame.stack[frame.sp++] = top;
                break;
            }
            case OP_SWAP: {
                int32_t a = frame.stack[frame.sp - 1];
                int32_t b = frame.stack[frame.sp - 2];
                frame.stack[frame.sp - 1] = b;
                frame.stack[frame.sp - 2] = a;
                break;
            }

            // ── arithmetic ───────────────────────────────────────────────
            case OP_IADD: { int32_t b = frame.stack[--frame.sp]; int32_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = a + b; break; }
            case OP_ISUB: { int32_t b = frame.stack[--frame.sp]; int32_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = a - b; break; }
            case OP_IMUL: { int32_t b = frame.stack[--frame.sp]; int32_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = a * b; break; }
            case OP_IDIV: {
                int32_t b = frame.stack[--frame.sp];
                int32_t a = frame.stack[--frame.sp];
                if (b == 0) return RunResult::UNSUPPORTED_OPCODE;  // the Kotlin interpreter raises the exception
                frame.stack[frame.sp++] = a / b;
                break;
            }
            case OP_IREM: {
                int32_t b = frame.stack[--frame.sp];
                int32_t a = frame.stack[--frame.sp];
                if (b == 0) return RunResult::UNSUPPORTED_OPCODE;
                frame.stack[frame.sp++] = a % b;
                break;
            }
            case OP_INEG: { int32_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = -a; break; }

            // ── shifts ──────────────────────────────────────────────────
            case OP_ISHL: { int32_t b = frame.stack[--frame.sp]; int32_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = a << (b & 0x1F); break; }
            case OP_ISHR: { int32_t b = frame.stack[--frame.sp]; int32_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = a >> (b & 0x1F); break; }
            case OP_IUSHR: { int32_t b = frame.stack[--frame.sp]; uint32_t a = static_cast<uint32_t>(frame.stack[--frame.sp]); frame.stack[frame.sp++] = static_cast<int32_t>(a >> (b & 0x1F)); break; }

            // ── bitwise ─────────────────────────────────────────────────
            case OP_IAND: { int32_t b = frame.stack[--frame.sp]; int32_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = a & b; break; }
            case OP_IOR:  { int32_t b = frame.stack[--frame.sp]; int32_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = a | b; break; }
            case OP_IXOR: { int32_t b = frame.stack[--frame.sp]; int32_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = a ^ b; break; }

            // ── branches ────────────────────────────────────────────────
            case OP_GOTO: pc = operand; continue;
            case OP_IFEQ: { int32_t a = frame.stack[--frame.sp]; if (a == 0) { pc = operand; continue; } break; }
            case OP_IFNE: { int32_t a = frame.stack[--frame.sp]; if (a != 0) { pc = operand; continue; } break; }
            case OP_IFLT: { int32_t a = frame.stack[--frame.sp]; if (a <  0) { pc = operand; continue; } break; }
            case OP_IFGE: { int32_t a = frame.stack[--frame.sp]; if (a >= 0) { pc = operand; continue; } break; }
            case OP_IFGT: { int32_t a = frame.stack[--frame.sp]; if (a >  0) { pc = operand; continue; } break; }
            case OP_IFLE: { int32_t a = frame.stack[--frame.sp]; if (a <= 0) { pc = operand; continue; } break; }
            case OP_IF_ICMPEQ: { int32_t b = frame.stack[--frame.sp]; int32_t a = frame.stack[--frame.sp]; if (a == b) { pc = operand; continue; } break; }
            case OP_IF_ICMPNE: { int32_t b = frame.stack[--frame.sp]; int32_t a = frame.stack[--frame.sp]; if (a != b) { pc = operand; continue; } break; }
            case OP_IF_ICMPLT: { int32_t b = frame.stack[--frame.sp]; int32_t a = frame.stack[--frame.sp]; if (a <  b) { pc = operand; continue; } break; }
            case OP_IF_ICMPGE: { int32_t b = frame.stack[--frame.sp]; int32_t a = frame.stack[--frame.sp]; if (a >= b) { pc = operand; continue; } break; }
            case OP_IF_ICMPGT: { int32_t b = frame.stack[--frame.sp]; int32_t a = frame.stack[--frame.sp]; if (a >  b) { pc = operand; continue; } break; }
            case OP_IF_ICMPLE: { int32_t b = frame.stack[--frame.sp]; int32_t a = frame.stack[--frame.sp]; if (a <= b) { pc = operand; continue; } break; }

            // ── long: constants + locals ─────────────────────────────────
            case OP_LCONST_0: frame.stack[frame.sp++] = 0; break;
            case OP_LCONST_1: frame.stack[frame.sp++] = 1; break;
            case OP_LLOAD: frame.stack[frame.sp++] = frame.locals[operand]; break;
            case OP_LSTORE: frame.locals[operand] = frame.stack[--frame.sp]; break;

            // ── long arithmetic ──────────────────────────────────────────
            case OP_LADD: { int64_t b = frame.stack[--frame.sp]; int64_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = a + b; break; }
            case OP_LSUB: { int64_t b = frame.stack[--frame.sp]; int64_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = a - b; break; }
            case OP_LMUL: { int64_t b = frame.stack[--frame.sp]; int64_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = a * b; break; }
            case OP_LDIV: {
                int64_t b = frame.stack[--frame.sp];
                int64_t a = frame.stack[--frame.sp];
                if (b == 0) return RunResult::UNSUPPORTED_OPCODE;
                frame.stack[frame.sp++] = a / b;
                break;
            }
            case OP_LREM: {
                int64_t b = frame.stack[--frame.sp];
                int64_t a = frame.stack[--frame.sp];
                if (b == 0) return RunResult::UNSUPPORTED_OPCODE;
                frame.stack[frame.sp++] = a % b;
                break;
            }
            case OP_LNEG: { int64_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = -a; break; }

            // ── long shifts (shift amount is an int, masked to 6 bits as the JVM spec requires) ──
            case OP_LSHL:  { int32_t s = static_cast<int32_t>(frame.stack[--frame.sp]); int64_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = a << (s & 0x3F); break; }
            case OP_LSHR:  { int32_t s = static_cast<int32_t>(frame.stack[--frame.sp]); int64_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = a >> (s & 0x3F); break; }
            case OP_LUSHR: { int32_t s = static_cast<int32_t>(frame.stack[--frame.sp]); uint64_t a = static_cast<uint64_t>(frame.stack[--frame.sp]); frame.stack[frame.sp++] = static_cast<int64_t>(a >> (s & 0x3F)); break; }

            // ── long bitwise ─────────────────────────────────────────────
            case OP_LAND: { int64_t b = frame.stack[--frame.sp]; int64_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = a & b; break; }
            case OP_LOR:  { int64_t b = frame.stack[--frame.sp]; int64_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = a | b; break; }
            case OP_LXOR: { int64_t b = frame.stack[--frame.sp]; int64_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = a ^ b; break; }

            // ── LCMP (three-valued: -1 / 0 / 1) ─────────────────────────
            case OP_LCMP: {
                int64_t b = frame.stack[--frame.sp];
                int64_t a = frame.stack[--frame.sp];
                int32_t r = (a < b) ? -1 : (a > b ? 1 : 0);
                frame.stack[frame.sp++] = r;
                break;
            }

            // ── long/int conversions ─────────────────────────────────────
            case OP_I2L: { int32_t a = static_cast<int32_t>(frame.stack[--frame.sp]); frame.stack[frame.sp++] = static_cast<int64_t>(a); break; }
            case OP_L2I: { int64_t a = frame.stack[--frame.sp]; frame.stack[frame.sp++] = static_cast<int32_t>(a); break; }

            // ── returns ─────────────────────────────────────────────────
            case OP_IRETURN: *out_value = static_cast<int32_t>(frame.stack[--frame.sp]); *out_kind = ResultKind::INT; return RunResult::OK;
            case OP_LRETURN: *out_value = frame.stack[--frame.sp]; *out_kind = ResultKind::LONG; return RunResult::OK;
            case OP_RETURN: *out_kind = ResultKind::VOID; return RunResult::OK;

            // ── unsupported ─────────────────────────────────────────────
            default: return RunResult::UNSUPPORTED_OPCODE;
        }
        ++pc;
    }
    return RunResult::DECODE_INVALID;  // fell off the end without RETURN
}

// JNI entry. Boxes an IRETURN result as java.lang.Integer and an LRETURN result as java.lang.Long; a void
// RETURN returns null. UNSUPPORTED_OPCODE surfaces as an UnsupportedOperationException, which the Kotlin
// caller catches before falling back to its own interpreter.
jobject NativeBridge_run(
    JNIEnv* env,
    jlong method_handle,
    jobjectArray /*args*/) {  // TODO: load arguments into locals
    auto* method = reinterpret_cast<NativeMethod*>(method_handle);
    if (method == nullptr) {
        jclass exc = env->FindClass("java/lang/UnsupportedOperationException");
        if (exc != nullptr) env->ThrowNew(exc, "NativeBridge.run: null handle");
        return nullptr;
    }

    // Fast-fail: scan opcodes for anything we don't support, before allocating
    // a frame. Prevents partial execution on unsupported methods.
    for (int32_t op : method->opcodes) {
        if (!isSupportedIntOp(op)) {
            jclass exc = env->FindClass("java/lang/UnsupportedOperationException");
            if (exc != nullptr) {
                char buf[96];
                std::snprintf(buf, sizeof(buf), "NativeBridge.run: unsupported opcode %d", op);
                env->ThrowNew(exc, buf);
            }
            return nullptr;
        }
    }

    // Allocate the frame from the per-thread bump arena. The mark is restored on every exit path, so nested
    // calls reuse the same memory without freeing per call.
    auto& arena = FrameArena::thread_local_instance();
    auto mark = arena.push_mark();

    IntFrame frame{};
    frame.max_locals = method->max_locals > 0 ? method->max_locals : 1;
    frame.max_stack = method->max_stack > 0 ? method->max_stack : 1;
    frame.locals = arena.alloc_array<int64_t>(static_cast<size_t>(frame.max_locals));
    frame.stack = arena.alloc_array<int64_t>(static_cast<size_t>(frame.max_stack));
    if (frame.locals == nullptr || frame.stack == nullptr) {
        arena.pop_to_mark(mark);
        jclass exc = env->FindClass("java/lang/OutOfMemoryError");
        if (exc != nullptr) env->ThrowNew(exc, "NativeBridge.run: arena alloc failed");
        return nullptr;
    }
    std::memset(frame.locals, 0, sizeof(int64_t) * frame.max_locals);
    frame.sp = 0;

    int64_t result_value = 0;
    ResultKind result_kind = ResultKind::VOID;
    RunResult rc = runDispatchLoop(*method, frame, &result_value, &result_kind);

    arena.pop_to_mark(mark);

    if (rc != RunResult::OK) {
        jclass exc = env->FindClass("java/lang/UnsupportedOperationException");
        if (exc != nullptr) env->ThrowNew(exc, "NativeBridge.run: dispatch ended with non-OK status");
        return nullptr;
    }

    switch (result_kind) {
        case ResultKind::VOID:
            return nullptr;
        case ResultKind::INT: {
            jclass cls = env->FindClass("java/lang/Integer");
            if (cls == nullptr) return nullptr;
            jmethodID m = env->GetStaticMethodID(cls, "valueOf", "(I)Ljava/lang/Integer;");
            if (m == nullptr) return nullptr;
            return env->CallStaticObjectMethod(cls, m, static_cast<jint>(result_value));
        }
        case ResultKind::LONG: {
            jclass cls = env->FindClass("java/lang/Long");
            if (cls == nullptr) return nullptr;
            jmethodID m = env->GetStaticMethodID(cls, "valueOf", "(J)Ljava/lang/Long;");
            if (m == nullptr) return nullptr;
            return env->CallStaticObjectMethod(cls, m, static_cast<jlong>(result_value));
        }
    }
    return nullptr;  // unreachable; satisfy compiler
}

}  // namespace hotswan
