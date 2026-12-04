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
// JNI entry points for libhotswan_interp.so, mapping the NativeBridge.kt `external fun` declarations to the
// C++ implementation.

#include "hotswan_interp.h"

#include <jni.h>

namespace hotswan {

// Native-side handlers (native_bridge.cc, decoder.cc, dispatch_loop.cc).
extern jstring NativeBridge_version(JNIEnv* env);
extern jlong NativeBridge_decodeMethod(JNIEnv* env, jintArray opcodes, jintArray operands,
                                       jintArray operandOffsets, jint maxLocals, jint maxStack);
extern void NativeBridge_freeMethod(jlong handle);
extern jobject NativeBridge_run(JNIEnv* env, jlong methodHandle, jobjectArray args);

}  // namespace hotswan

// ─── JNI exports ────────────────────────────────────────────────────────────
//
// Symbol naming: `Java_<mangled Kotlin object FQN>_<method>`. The Kotlin object
// `com.skydoves.compose.hotswan.interpreter.runtime.NativeBridge` maps to
// `Java_com_skydoves_compose_hotswan_interpreter_runtime_NativeBridge_…`.

extern "C" {

JNIEXPORT __attribute__((visibility("default")))
jstring JNICALL
Java_com_skydoves_compose_hotswan_interpreter_runtime_NativeBridge_nativeVersion(
    JNIEnv* env, jclass /*clazz*/) {
    return hotswan::NativeBridge_version(env);
}

JNIEXPORT __attribute__((visibility("default")))
jlong JNICALL
Java_com_skydoves_compose_hotswan_interpreter_runtime_NativeBridge_nativeDecodeMethod(
    JNIEnv* env, jclass /*clazz*/,
    jintArray opcodes, jintArray operands, jintArray operandOffsets,
    jint maxLocals, jint maxStack) {
    return hotswan::NativeBridge_decodeMethod(env, opcodes, operands, operandOffsets,
                                              maxLocals, maxStack);
}

JNIEXPORT __attribute__((visibility("default")))
void JNICALL
Java_com_skydoves_compose_hotswan_interpreter_runtime_NativeBridge_nativeFreeMethod(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    hotswan::NativeBridge_freeMethod(handle);
}

JNIEXPORT __attribute__((visibility("default")))
jobject JNICALL
Java_com_skydoves_compose_hotswan_interpreter_runtime_NativeBridge_nativeRun(
    JNIEnv* env, jclass /*clazz*/, jlong methodHandle, jobjectArray args) {
    return hotswan::NativeBridge_run(env, methodHandle, args);
}

}  // extern "C"
