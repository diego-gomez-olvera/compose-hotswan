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
package watchfixture

/**
 * A second fixture file, so every cycle proves the delta is a multi-file recompile and [title] is read
 * across a file facade (`WatchTokensKt`).
 *
 * Deliberately a `val` and not a `const val`: a `const val` is folded into every caller's constant pool,
 * so the caller would keep the old text however the new one arrived. That is a different defect with a
 * different fix, and a fixture that used one would report a reload as failed when it had worked.
 */
public val title: String = "Testbench"
