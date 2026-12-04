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
package com.skydoves.compose.hotswan.interpreter.runtime.testutil

/**
 * Fixture: a Kotlin shape that can leave a screen blank through static initialization order.
 *
 * A `sealed class` whose nested `object`s pass constructor arguments, plus a
 * `companion object` holding a list of those very objects (the declarations below).
 *
 * The shape encodes a **static cycle**: `SealedRoute.<clinit>` reads
 * `SealedRoute$Home.INSTANCE`, while `SealedRoute$Home.<clinit>` must first initialize its
 * superclass `SealedRoute`. The JVMS 5.5 same-thread recursion rule therefore makes the value
 * of `All` depend on which of the two is initialized first:
 *
 *  - `SealedRoute` first (what the un-instrumented app does) → `All` holds three real objects.
 *  - `SealedRoute$Home` first → `SealedRoute.<clinit>` reads a still-unassigned `INSTANCE`
 *    and `All[0]` is `null` **forever**.
 *
 * Compiled by the ordinary test-source Kotlin compiler, so the bytecode under test is the
 * real thing (private primary ctor + synthetic `(…, DefaultConstructorMarker)` accessor +
 * `access$getAll$cp()` companion bridge), not a hand-rolled `ClassNode`.
 *
 * Nothing may reference these declarations by symbol from a test body: that would initialize
 * the app-classloader copy and hide the very ordering the test measures. Reach them by name
 * through [FreshClassLoader] instead.
 */
internal sealed class SealedRoute(val route: String) {

  internal object Home : SealedRoute("home")

  internal object Search : SealedRoute("search")

  internal object Library : SealedRoute("library")

  internal companion object {
    val All: List<SealedRoute> = listOf(Home, Search, Library)
  }
}
