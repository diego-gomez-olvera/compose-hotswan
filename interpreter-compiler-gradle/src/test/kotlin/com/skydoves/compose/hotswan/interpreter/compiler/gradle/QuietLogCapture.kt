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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import org.gradle.api.logging.LogLevel
import org.slf4j.LoggerFactory
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/**
 * **Capture what a `@TaskAction` actually printed.**
 *
 * `task.logging.addStandardOutputListener` collects nothing under `ProjectBuilder`, but that only rules
 * out that route. Gradle's SLF4J binding under `ProjectBuilder` is an
 * `OutputEventListenerBackedLoggerContext`, and attaching an `OutputEventListener` to it (the mechanism
 * Gradle's own tests use) collects every `logger.quiet` line a task emits.
 *
 * Without this, a call site that only prints could be pinned solely by grepping the source, and a
 * source-regex pin cannot notice, for example, two transposed arguments to
 * [HotReloadMarkers.noClassesAlreadyDelivered].
 *
 * ## Non-vacuous by construction
 * The listener is global to the JVM, so it is installed, used and restored around [block] (previous
 * listener and previous level), and the helper emits its own canary through the same context and
 * hard-fails if the canary does not come back. A capture helper that silently collects nothing would
 * make every assertion built on it vacuous in the passing direction.
 *
 * The level defaults to [LogLevel.QUIET] deliberately: that is what the IDE's `-q` invocation sees,
 * so a line this helper cannot see is a line the IDE would not have received either. A test of what a
 * plain command-line build prints passes [LogLevel.LIFECYCLE].
 */
internal object QuietLogCapture {

  private const val CONTEXT = "org.gradle.internal.logging.slf4j.OutputEventListenerBackedLoggerContext"
  private const val LISTENER = "org.gradle.internal.logging.events.OutputEventListener"

  /** Every [level]-or-above line emitted anywhere in the JVM while [block] ran. */
  fun capture(level: LogLevel = LogLevel.QUIET, block: () -> Unit): List<String> {
    val ctx = LoggerFactory.getILoggerFactory()
    val ctxCls = Class.forName(CONTEXT)
    check(ctxCls.isInstance(ctx)) {
      "expected Gradle's $CONTEXT SLF4J binding, got ${ctx.javaClass.name} — this helper's " +
        "assertions would be vacuous, so it refuses to run"
    }
    val listenerCls = Class.forName(LISTENER)
    val setListener = ctxCls.getMethod("setOutputEventListener", listenerCls)
    val getListener = ctxCls.getMethod("getOutputEventListener")
    val setLevel = ctxCls.getMethod("setLevel", LogLevel::class.java)
    val getLevel = ctxCls.getMethod("getLevel")

    val lines = CopyOnWriteArrayList<String>()
    val collector = Proxy.newProxyInstance(listenerCls.classLoader, arrayOf(listenerCls)) { proxy, m, args ->
      when (m.name) {
        "onOutput" -> {
          args?.firstOrNull()?.let { lines += it.toString() }
          null
        }
        "equals" -> proxy === args?.firstOrNull()
        "hashCode" -> System.identityHashCode(proxy)
        "toString" -> "QuietLogCapture.collector"
        else -> null
      }
    }
    val priorListener = getListener.invoke(ctx)
    val priorLevel = getLevel.invoke(ctx)
    try {
      setListener.invoke(ctx, collector)
      setLevel.invoke(ctx, level)
      LoggerFactory.getLogger(QuietLogCapture::class.java).let { probe ->
        (probe as org.gradle.api.logging.Logger).quiet(CANARY)
      }
      block()
    } finally {
      setListener.invoke(ctx, priorListener)
      setLevel.invoke(ctx, priorLevel)
    }
    check(lines.any { CANARY in it }) {
      "the capture wired up but collected nothing — every assertion on it would be vacuous"
    }
    return lines.filterNot { CANARY in it }
  }

  /** [capture], joined: the shape assertions read against. */
  fun captureText(block: () -> Unit): String = capture(block = block).joinToString("\n")

  private const val CANARY = "hotswan-quiet-log-capture-canary"
}
