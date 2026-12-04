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
 * Keeps a class or function off HotSwan's interpreted path.
 *
 * The compiler plugin leaves an annotated class or function out of the dispatch-stub and `_INTERP`
 * sibling split, so it runs as ordinary compiled code: it costs no interpretation overhead, and edits
 * to it need a rebuild instead of a hot reload. Use it as a narrow escape hatch for a hot path where
 * interpretation is measurably too slow, or for code that hits an interpreter limitation.
 *
 * Applies to a whole class or to a single function (for example one function in a file facade). For
 * module-wide rules without source changes, such as third-party or generated code, use the Gradle
 * extension's `exclude(...)` patterns.
 */
@MustBeDocumented
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class HotPathArt
