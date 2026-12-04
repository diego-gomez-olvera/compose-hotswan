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

import java.io.Writer
import java.security.MessageDigest

/**
 * Interpreter behaviour trace: a deterministic, line-oriented (NDJSON) record of method entry and
 * exit (level 1+), invoke sites (level 2+) and per-opcode steps (level 3+), so two runs of the same
 * scenario can be compared event by event.
 *
 * Disabled by default. Enable with the JVM system properties `hotswan.trace.enabled=true` and
 * `hotswan.trace.level=N`, or on Android with `adb shell setprop debug.hotswan.trace 1` (read at
 * process start and mirrored to the JVM property by `HotSwanV2Initializer`).
 *
 * The caller installs a [Writer] via [installWriter]; on Android the trace goes to
 * `Context.filesDir/hotswan-trace/<sessionId>.ndjson`, and JVM tests install a writer directly.
 *
 * Every hook checks [enabled] and its level first, so when off the cost is one volatile read. When
 * on, an event costs a few hundred nanoseconds; never enable it for production traffic.
 *
 * Two runs of the same scenario must produce identical traces, so these are masked:
 *   - identity hash codes, replaced by per-session ids in traversal order (`ref:Foo#0`, `ref:Foo#1`);
 *   - `Float`/`Double`, printed as raw-bit hex so `-0.0` and `0.0` differ and output is host-independent;
 *   - `String` payloads, printed as a 12-hex-character SHA-256 prefix of their UTF-8 bytes.
 *
 * Not masked (the caller must pin these, for example with `Dispatchers.Unconfined`): coroutine
 * dispatch order, wall-clock readings and `HashMap` iteration order in user code.
 *
 * [installWriter] runs once per session and closes any prior writer; [reset] clears the object-id
 * map between scenarios.
 */
@InternalHotSwanApi
public object InterpreterTrace {

  // ─── Public flags (mutable for test isolation) ─────────────────────────────

  /**
   * Master gate, initialized from the `hotswan.trace.enabled` system property. Tests should toggle it
   * through [enable] / [disable]; production code only reads it.
   */
  @Volatile @JvmField
  public var enabled: Boolean = System.getProperty("hotswan.trace.enabled") == "true"

  /**
   * Verbosity: 0 = off, 1 = method entry/exit, 2 = also invoke sites, 3 = also every opcode step.
   * Default 1.
   */
  @Volatile @JvmField
  public var level: Int =
    (System.getProperty("hotswan.trace.level") ?: "1").toIntOrNull()?.coerceIn(0, 3) ?: 1

  // ─── Internal state ────────────────────────────────────────────────────────

  @Volatile private var writer: Writer? = null

  /** Object identity to deterministic short id, allocated in traversal order. */
  private val objIds = java.util.IdentityHashMap<Any, Int>()
  private var nextId: Int = 0
  private val emitLock = Any()

  // ─── Public test-friendly API ──────────────────────────────────────────────

  /**
   * Installs a writer for trace events, closing any prior one; `null` detaches. Also clears the
   * object-id map so the first id is always `#0`.
   */
  @JvmStatic
  public fun installWriter(w: Writer?) {
    synchronized(emitLock) {
      writer?.runCatching {
        flush()
        close()
      }
      writer = w
      objIds.clear()
      nextId = 0
    }
  }

  /**
   * Resets per-session state (a fresh object-id space) without changing the installed writer.
   */
  @JvmStatic
  public fun reset() {
    synchronized(emitLock) {
      writer?.runCatching { flush() }
      objIds.clear()
      nextId = 0
    }
  }

  /** Test helper: sets [level] and turns tracing on. */
  @JvmStatic
  public fun enable(level: Int = 1) {
    require(level in 1..3) { "level must be 1..3; got $level" }
    this.level = level
    this.enabled = true
  }

  /** Test helper. Counterpart of [enable]. */
  @JvmStatic
  public fun disable() {
    this.enabled = false
  }

  /** Flushes the installed writer. */
  @JvmStatic
  public fun flush() {
    synchronized(emitLock) { writer?.runCatching { flush() } }
  }

  // ─── Hook surface (called by StackInterpreter / Interpreter) ───────────────

  /** Called at the start of every `interpret()` invocation (level 1+) with its argument slots. */
  @JvmStatic
  public fun onMethodEntry(owner: String, nameAndDesc: String, args: Array<Any?>) {
    if (!enabled || level < 1) return
    val sb = StringBuilder(128)
    sb.append("{\"t\":\"E\",\"owner\":")
    appendJsonStr(sb, owner)
    sb.append(",\"m\":")
    appendJsonStr(sb, nameAndDesc)
    sb.append(",\"args\":")
    appendFingerprintArray(sb, args)
    sb.append('}')
    emit(sb.toString())
  }

  /**
   * Called when `interpret()` exits. [returnValue] is the boxed return value (null for void or when
   * [threw] is set); [threw] is the propagating exception, or null on a normal return.
   */
  @JvmStatic
  public fun onMethodExit(owner: String, nameAndDesc: String, returnValue: Any?, threw: Throwable?) {
    if (!enabled || level < 1) return
    val sb = StringBuilder(96)
    sb.append("{\"t\":\"X\",\"owner\":")
    appendJsonStr(sb, owner)
    sb.append(",\"m\":")
    appendJsonStr(sb, nameAndDesc)
    if (threw != null) {
      sb.append(",\"threw\":")
      appendJsonStr(sb, threw.javaClass.name)
    } else {
      sb.append(",\"ret\":")
      appendFingerprint(sb, returnValue)
    }
    sb.append('}')
    emit(sb.toString())
  }

  /**
   * Called at every INVOKE* site (level 2+). The callee coordinates are as declared in the bytecode,
   * before resolution.
   */
  @JvmStatic
  public fun onInvoke(
    callerOwner: String,
    callerMethod: String,
    calleeOwner: String,
    calleeName: String,
    calleeDesc: String,
  ) {
    if (!enabled || level < 2) return
    val sb = StringBuilder(96)
    sb.append("{\"t\":\"I\",\"from\":")
    appendJsonStr(sb, "$callerOwner.$callerMethod")
    sb.append(",\"to\":")
    appendJsonStr(sb, "$calleeOwner.$calleeName$calleeDesc")
    sb.append('}')
    emit(sb.toString())
  }

  /**
   * Called before each opcode dispatch (level 3+) with `(pc, opcode)`. The operand stack is not
   * recorded: any state difference shows up as different opcodes downstream.
   */
  @JvmStatic
  public fun onStep(owner: String, methodName: String, pc: Int, opcode: Int) {
    if (!enabled || level < 3) return
    val sb = StringBuilder(64)
    sb.append("{\"t\":\"S\",\"owner\":")
    appendJsonStr(sb, owner)
    sb.append(",\"m\":")
    appendJsonStr(sb, methodName)
    sb.append(",\"pc\":").append(pc)
    sb.append(",\"op\":").append(opcode)
    sb.append('}')
    emit(sb.toString())
  }

  // ─── Internal: emit + fingerprinting ───────────────────────────────────────

  private fun emit(line: String) {
    val w = writer ?: return
    synchronized(emitLock) {
      w.write(line)
      w.write("\n")
    }
  }

  private fun appendFingerprintArray(sb: StringBuilder, values: Array<Any?>) {
    sb.append('[')
    for ((i, v) in values.withIndex()) {
      if (i > 0) sb.append(',')
      appendFingerprint(sb, v)
    }
    sb.append(']')
  }

  /**
   * Deterministic value fingerprint, written as a JSON string:
   *   - `null` as `"null"`;
   *   - primitives exactly (`"int:42"`, `"long:1234"`, `"bool:true"`, …);
   *   - floats and doubles as raw-bit hex;
   *   - a String as `"str:<sha256-12hex>"`;
   *   - any other object as `"ref:<className>#<deterministicId>"`.
   */
  internal fun appendFingerprint(sb: StringBuilder, value: Any?) {
    sb.append('"')
    when (value) {
      null -> sb.append("null")
      is Boolean -> sb.append("bool:").append(value)
      is Byte -> sb.append("byte:").append(value.toInt())
      is Short -> sb.append("short:").append(value.toInt())
      is Char -> sb.append("char:").append(value.code)
      is Int -> sb.append("int:").append(value)
      is Long -> sb.append("long:").append(value)
      is Float -> sb.append("float:0x").append(java.lang.Integer.toHexString(value.toRawBits()))
      is Double -> sb.append("double:0x").append(java.lang.Long.toHexString(value.toRawBits()))
      is String -> sb.append("str:").append(sha256Prefix12(value))
      is Unit -> sb.append("unit")
      else -> {
        sb.append("ref:")
        // Escape the class name defensively (backslashes, quotes, control characters).
        val name = value.javaClass.name
        for (c in name) appendJsonStrChar(sb, c)
        sb.append('#').append(objectIdLocked(value))
      }
    }
    sb.append('"')
  }

  private fun objectIdLocked(value: Any): Int {
    // Not synchronized: fingerprints are built before emit() takes [emitLock], so traces from several
    // threads at once can race on this map.
    return objIds.getOrPut(value) { nextId++ }
  }

  private fun appendJsonStr(sb: StringBuilder, s: String) {
    sb.append('"')
    for (c in s) appendJsonStrChar(sb, c)
    sb.append('"')
  }

  private fun appendJsonStrChar(sb: StringBuilder, c: Char) {
    when {
      c == '"' -> sb.append("\\\"")
      c == '\\' -> sb.append("\\\\")
      c == '\n' -> sb.append("\\n")
      c == '\r' -> sb.append("\\r")
      c == '\t' -> sb.append("\\t")
      c.code < 0x20 -> sb.append("\\u").append(String.format("%04x", c.code))
      else -> sb.append(c)
    }
  }

  // ─── SHA-256 prefix-12 for string fingerprints ─────────────────────────────

  private val hexChars = charArrayOf(
    '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
  )

  private fun sha256Prefix12(s: String): String {
    val md = MessageDigest.getInstance("SHA-256")
    val digest = md.digest(s.toByteArray(Charsets.UTF_8))
    val out = CharArray(12)
    for (i in 0 until 6) {
      out[i * 2] = hexChars[(digest[i].toInt() shr 4) and 0xF]
      out[i * 2 + 1] = hexChars[digest[i].toInt() and 0xF]
    }
    return String(out)
  }
}
