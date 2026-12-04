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
// Shared declarations of the native interpreter library. The JNI entry points are in jni_bridge.cc and the
// dispatch loop in dispatch_loop.cc.

#pragma once

#include <cstdint>
#include <cstddef>
#include <jni.h>

namespace hotswan {

// ─── Result codes (mirror Kotlin NativeBridge.Status) ────────────────────────

enum class Status : int32_t {
    OK = 0,
    NOT_IMPLEMENTED = 1,
    UNSUPPORTED_OPCODE = 2,
    DECODE_FAILED = 3,
    EXECUTION_FAILED = 4,
};

// ─── Build identity ──────────────────────────────────────────────────────────

// Compile-time short SHA so the Kotlin side can check that the Kotlin and native halves match. The build
// passes `-DHOTSWAN_BUILD_HASH=...` (see interpreter-runtime/build.gradle.kts); "dev" otherwise.
#ifndef HOTSWAN_BUILD_HASH
#define HOTSWAN_BUILD_HASH "dev"
#endif

// ─── Native method opaque handles ────────────────────────────────────────────
//
// Opaque handle type carried across JNI as `jlong handle`; 0 is invalid. The decoded method record itself
// is NativeMethod (compact_ir.h).

using NativeMethodHandle = uintptr_t;
constexpr NativeMethodHandle kInvalidNativeMethodHandle = 0;

}  // namespace hotswan
