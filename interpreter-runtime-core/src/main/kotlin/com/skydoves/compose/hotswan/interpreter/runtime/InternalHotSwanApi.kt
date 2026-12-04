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
 * Marks an interpreter-runtime symbol that is `public` only so the platform shells (the Android layer
 * in `:interpreter-runtime` and the desktop bootstrap) can reach it across module boundaries; Kotlin's
 * `internal` does not cross modules. Not a supported API: it may change or disappear without notice.
 *
 * The core and both shells opt in module-wide, so only an outside consumer gets the warning.
 * Supported entry points (`HotSwanRoot`, `installInterpreterBaselineDesktop`, the platform interfaces)
 * are not annotated.
 */
@RequiresOptIn(
  level = RequiresOptIn.Level.WARNING,
  message = "Interpreter-runtime internal — public only for the platform shells across the " +
    "Desktop-KMP module split; not a supported API. Opt in with @OptIn(InternalHotSwanApi::class).",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
public annotation class InternalHotSwanApi
