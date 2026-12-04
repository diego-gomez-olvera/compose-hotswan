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
 * This module's exit registrar: a no-op body that `ComposableThunkInjector` (gated by `injectReloadAdapter`)
 * replaces with one `HotSwanExitRegistry.register…` call per `@ComposableThunk`, so an interpreter in another
 * module can reach these composables. Matched by the [HotSwanExitRegistrarFn] marker; without the pass
 * nothing registers and the interpreter falls back to the bridge.
 */
object HotSwanExitRegistrar {
  @HotSwanExitRegistrarFn
  fun registerAll() {
    // Replaced by ComposableThunkInjector when injectReloadAdapter is on; a safe no-op otherwise.
  }
}
