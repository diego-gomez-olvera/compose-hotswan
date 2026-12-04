/*
 * Designed and developed by 2026 skydoves (Jaewoong Eum)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.skydoves.compose.hotswan.interpreter.runtime

/**
 * JNI bridge to the optional native interpreter, `libhotswan_interp.so`.
 *
 * Loaded lazily: [ensureLoaded] runs the first time [NativeMode.isEnabled] is checked at a
 * `StackInterpreter.interpret` entry, and never at process startup, so apps that do not opt in
 * (`NativeMode` SHADOW) pay nothing. A load failure (missing ABI, host JVM) is cached and
 * later calls return `false` without retrying.
 *
 *   1. [decodeMethod] converts an ASM method into packed native IR (cached per `MethodNode` in
 *      [StackInterpreter]); 0 means it cannot be decoded and the caller uses the Kotlin path.
 *   2. [run] executes a decoded method and returns the boxed result, or throws
 *      `UnsupportedOperationException` for something the native loop does not handle.
 *   3. [freeMethod] releases a decoded handle, called when the owning `MethodNode` is collected.
 */
internal object NativeBridge {

  // ─── Load state ────────────────────────────────────────────────────────────

  enum class LoadState { NOT_LOADED, LOADED, FAILED }

  @Volatile private var loadState: LoadState = LoadState.NOT_LOADED

  @Volatile private var loadError: String? = null

  @Volatile private var cachedVersion: String? = null

  /**
   * Loads `libhotswan_interp.so` on first call and returns whether its JNI symbols are callable.
   * Idempotent and thread-safe. Any failure (`UnsatisfiedLinkError` for a missing ABI or a host JVM,
   * or any other throwable) is cached in [loadError] with [loadState] = FAILED.
   */
  fun ensureLoaded(): Boolean {
    if (loadState == LoadState.LOADED) return true
    if (loadState == LoadState.FAILED) return false
    synchronized(this) {
      if (loadState == LoadState.LOADED) return true
      if (loadState == LoadState.FAILED) return false
      try {
        System.loadLibrary("hotswan_interp")
        cachedVersion = nativeVersion()
        loadState = LoadState.LOADED
        return true
      } catch (t: Throwable) {
        loadError = "${t.javaClass.simpleName}: ${t.message}"
        loadState = LoadState.FAILED
        return false
      }
    }
  }

  /** Current load state. */
  fun state(): LoadState = loadState

  /** Last load-failure diagnostic, or null if never tried or loaded. */
  fun loadError(): String? = loadError

  /** Native library version string, or null until [ensureLoaded] succeeds. */
  fun version(): String? = cachedVersion

  // ─── API (caller: StackInterpreter) ────────────────────────────────────────

  /**
   * Decodes an ASM method into the native compact IR. Returns 0 on any failure (unsupported opcode,
   * malformed input, library not loaded), in which case the caller must use the Kotlin path.
   *
   *   - [opcodes]: one JVMS opcode (0..255) per instruction, or -1 for pseudo-nodes (labels, frames,
   *     line numbers).
   *   - [operands]: pooled operand data (variable indices, labels, …).
   *   - [operandOffsets]: where each instruction's operand data begins in [operands].
   *   - [maxLocals] / [maxStack]: the verifier-checked frame size.
   */
  fun decodeMethod(
    opcodes: IntArray,
    operands: IntArray,
    operandOffsets: IntArray,
    maxLocals: Int,
    maxStack: Int,
  ): Long {
    if (!ensureLoaded()) return 0L
    return nativeDecodeMethod(opcodes, operands, operandOffsets, maxLocals, maxStack)
  }

  /** Releases a native method handle; 0 is a no-op. */
  fun freeMethod(handle: Long) {
    if (handle == 0L || !ensureLoaded()) return
    nativeFreeMethod(handle)
  }

  /**
   * Executes a decoded method. [args] follows `StackInterpreter.interpret` (boxed parameter slots,
   * `args[0]` is `this` for instance methods). Throws `UnsupportedOperationException` for anything
   * the native loop cannot run; the caller catches it and falls back.
   */
  fun run(handle: Long, args: Array<Any?>): Any? {
    if (handle == 0L) throw UnsupportedOperationException("NativeBridge: invalid handle 0")
    if (!ensureLoaded()) throw UnsupportedOperationException("NativeBridge: .so not loaded — ${loadError ?: "unknown"}")
    return nativeRun(handle, args)
  }

  // ─── JNI declarations (implemented in libhotswan_interp.so) ───────────────

  @JvmStatic private external fun nativeVersion(): String

  @JvmStatic private external fun nativeDecodeMethod(
    opcodes: IntArray,
    operands: IntArray,
    operandOffsets: IntArray,
    maxLocals: Int,
    maxStack: Int,
  ): Long

  @JvmStatic private external fun nativeFreeMethod(handle: Long)

  @JvmStatic private external fun nativeRun(handle: Long, args: Array<Any?>): Any?
}
