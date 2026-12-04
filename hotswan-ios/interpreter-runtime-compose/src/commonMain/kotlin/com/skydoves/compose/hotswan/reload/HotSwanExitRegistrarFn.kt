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
package com.skydoves.compose.hotswan.reload

/**
 * Marks a module's EXIT registrar: a hand-declared no-op function that `ComposableThunkInjector` (when
 * `injectReloadAdapter` is on) fills with one `HotSwanExitRegistry.register[Content](<key>) { ... }` per
 * `@ComposableThunk` `@Composable` compiled in that module. Every plugin-applied module thus registers its own
 * EXIT targets into the shared [HotSwanExitRegistry], and an interpreter in one module can reach a composable
 * compiled in another (the compiler cannot rewrite a dependency's function bodies).
 *
 * The compiler matches this annotation by fully-qualified name
 * (`com.skydoves.compose.hotswan.reload.HotSwanExitRegistrarFn`), so a consumer declares its own
 * `@HotSwanExitRegistrarFn fun registerConsumerExits() {}` and its compilation fills it. The pass also records
 * the registrar's fqName in `<module>/build/generated/hotswan-v2/exit-registrars.json`, which the Gradle plugin
 * reads to call every module's registrar from the app entry before `setContent`.
 *
 * Binary retention lets the IR pass see the marker without runtime reflection (like [ComposableThunk]).
 */
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION)
annotation class HotSwanExitRegistrarFn
