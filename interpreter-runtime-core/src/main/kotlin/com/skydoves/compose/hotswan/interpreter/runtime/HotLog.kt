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
 * Platform-neutral logging used across the interpreter core, so no call site references
 * `android.util.Log`.
 *
 * Output goes to [sink]. The default ([defaultSink]) is resolved reflectively, so this module has no
 * compile-time `android.util.Log` reference: on a device it logs through `android.util.Log`, and on a
 * desktop JVM it falls back to `System.out` / `System.err`. A platform bootstrap or a test may
 * replace [sink].
 *
 * Only `i`, `w` and `e` are exposed, the levels the runtime uses.
 */
@InternalHotSwanApi
public object HotLog {

  /** A single log call. [level] is one of `'I'`, `'W'`, `'E'`; [t] is only passed for w and e. */
  public fun interface Sink {
    public fun log(level: Char, tag: String, msg: String, t: Throwable?)
  }

  /**
   * Where log lines go; defaults to [defaultSink]. A platform bootstrap or a test may replace it.
   */
  @Volatile
  @JvmField
  public var sink: Sink = defaultSink()

  /**
   * Resolves the platform default without a compile-time `android.util.Log` dependency: reflects
   * `Log.{i,w,e,d}` once, or returns a console sink when the class is absent (a desktop JVM).
   */
  private fun defaultSink(): Sink {
    val s = String::class.java
    val th = Throwable::class.java
    val log = runCatching { Class.forName("android.util.Log") }.getOrNull()
      ?: return consoleSink()
    val i = runCatching { log.getMethod("i", s, s) }.getOrNull()
    val w = runCatching { log.getMethod("w", s, s) }.getOrNull()
    val wt = runCatching { log.getMethod("w", s, s, th) }.getOrNull()
    val e = runCatching { log.getMethod("e", s, s) }.getOrNull()
    val et = runCatching { log.getMethod("e", s, s, th) }.getOrNull()
    val d = runCatching { log.getMethod("d", s, s) }.getOrNull()
    return Sink { level, tag, msg, t ->
      try {
        when (level) {
          'I' -> i?.invoke(null, tag, msg)
          'W' -> if (t != null) wt?.invoke(null, tag, msg, t) else w?.invoke(null, tag, msg)
          'E' -> if (t != null) et?.invoke(null, tag, msg, t) else e?.invoke(null, tag, msg)
          else -> d?.invoke(null, tag, msg)
        }
      } catch (failure: Throwable) {
        // The android.jar stub on local unit-test classpaths throws ("Stub! ...") from every Log
        // method. A logger must never crash the process, so switch permanently to the console sink and
        // re-emit this line there.
        val console = consoleSink()
        sink = console
        console.log(level, tag, msg, t)
      }
      Unit
    }
  }

  /** Console fallback for a desktop or host JVM, and the target after a stub `Log` failure. */
  private fun consoleSink(): Sink = Sink { level, tag, msg, t ->
    val stream = if (level == 'W' || level == 'E') System.err else System.out
    stream.println("[$level] $tag: $msg")
    t?.printStackTrace(stream)
  }

  public fun i(tag: String, msg: String): Unit = sink.log('I', tag, msg, null)

  public fun w(tag: String, msg: String, t: Throwable? = null): Unit = sink.log('W', tag, msg, t)

  public fun e(tag: String, msg: String, t: Throwable? = null): Unit = sink.log('E', tag, msg, t)
}
