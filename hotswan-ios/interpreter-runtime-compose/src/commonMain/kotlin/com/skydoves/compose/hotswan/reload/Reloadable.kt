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
 * Opt-in marker: the compiler's `ReloadableAdapterInjector` (when `injectReloadAdapter` is on) rewrites an
 * annotated `@Composable` into the registry-driven reloadable adapter shape, `HotSwanBlocks.blockFor(...)` plus
 * `rememberComposableLambda(...)` around the extracted original body.
 *
 * The transform is opt-in so it touches only the composables that ask for it; the hand-written test subjects in
 * `:interpreter-testbed` depend on their exact shapes. Binary retention lets the IR pass see the marker without
 * runtime reflection.
 */
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION)
annotation class Reloadable
