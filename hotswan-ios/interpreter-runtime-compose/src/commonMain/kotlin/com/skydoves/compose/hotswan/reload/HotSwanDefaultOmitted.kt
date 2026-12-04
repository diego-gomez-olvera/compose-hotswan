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
 * Sentinel for an omitted defaulted argument. [OP_PUSH_DEFAULT_OMITTED] pushes this object in an argument
 * position where the source call site omitted a defaulted parameter (`Text(text = text, style = ...)` omitting
 * `modifier` and `color`). The compiler-generated EXIT invoker detects it by identity
 * (`args[i] === HotSwanDefaultOmitted`), sets that parameter's bit in the callee's `$default` mask and passes a
 * placeholder, so the callee's own default initializer runs natively (including a `@Composable` default, which
 * lives in the callee's own `startDefaults` group).
 *
 * Identity is the whole contract. The producer emits the sentinel only for defaulted parameters, so an invoker's
 * unconditional `args[i] as T` cast for a non-defaulted parameter never meets it. A runtime without this object
 * rejects a stream carrying opcode 12 in [validateOpStream] (unknown opcode, baseline kept).
 */
object HotSwanDefaultOmitted
