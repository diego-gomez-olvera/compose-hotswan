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
package com.skydoves.compose.hotswan.interpreter.fixtures.canary

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/**
 * Fixture for rewriting top-level functions. [greet] (not `@Composable`) becomes an `Interpreter.dispatch(…)`
 * stub with its body copied to `CanaryKt_INTERP`. [Banner] is `@Composable` and is rewritten too; it covers the
 * post-lowering cases `ComposableSiblingFixer` handles: a restart group with `updateScope`, a `remember`, a
 * no-capture lambda hoisted into `ComposableSingletons$CanaryKt` (whose `lambda$N` field the fixer makes
 * public), and a capturing `composableLambda` wrapper. Inspect with `javap -c`.
 */
fun greet(name: String): String = "Hello, $name"

@Composable
fun Banner(text: String) {
  val prefix = remember { "[banner] " }
  // No captures, so kotlinc hoists this @Composable lambda into ComposableSingletons$CanaryKt.lambda$N.
  BannerHost(label = "static") { BannerLine("static-line") }
  // Captures prefix and text, so it gets a composableLambda(...) / rememberComposableLambda(...) wrapper.
  BannerHost(label = prefix + text) { BannerLine(prefix + text) }
}

@Composable
fun BannerHost(label: String, content: @Composable () -> Unit) {
  println("host: $label")
  content()
}

@Composable
fun BannerLine(s: String) {
  println("line: $s")
}
