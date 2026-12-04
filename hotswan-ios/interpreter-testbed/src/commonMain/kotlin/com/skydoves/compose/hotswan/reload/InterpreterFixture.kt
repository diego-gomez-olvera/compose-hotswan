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

// Sample op-streams the tests install, referencing fixture exit ids (the interpreter itself ships in
// `:interpreter-runtime-compose`).

/** The interpreted "World" body. */
val worldOpStream: OpStream = OpStream(intArrayOf(OP_REMEMBER_STATE, 0, OP_EMIT, 0), arrayOf("World"))

/** The same, with the text from the compiled [formatText] via [OP_INVOKE_EMIT]. */
val worldViaThunkOpStream: OpStream =
    OpStream(intArrayOf(OP_REMEMBER_STATE, 0, OP_INVOKE_EMIT, THUNK_FORMAT, 0), arrayOf("World"))

/**
 * Keeps an outer counter (`OP_REMEMBER_STATE`), emits it (`OP_EMIT`, which subscribes), and invokes the compiled
 * [Label]("Hi from Label") via `OP_INVOKE_COMPOSABLE LABEL_ID 1 1` (argCount 1, arg from consts[1]).
 */
val labelViaComposableOpStream: OpStream =
    OpStream(
        intArrayOf(OP_REMEMBER_STATE, 0, OP_EMIT, 0, OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 1),
        arrayOf("World", "Hi from Label"),
    )

/** Invokes [Badge] with typed arguments: `OP_INVOKE_COMPOSABLE BADGE_ID 2 1 2` (`Int` 5, `Boolean` true). */
val badgeViaComposableOpStream: OpStream =
    OpStream(
        intArrayOf(OP_REMEMBER_STATE, 0, OP_EMIT, 0, OP_INVOKE_COMPOSABLE, BADGE_ID, 2, 1, 2),
        arrayOf("World", 5, true),
    )

/** Invokes [Container] with a nested content stream that itself invokes [Label] (`Container { Label(…) }`). */
val containerViaComposableOpStream: OpStream =
    OpStream(
        intArrayOf(OP_REMEMBER_STATE, 0, OP_EMIT, 0, OP_INVOKE_COMPOSABLE_CONTENT, CONTAINER_ID, 1),
        arrayOf(
            "World",
            OpStream(intArrayOf(OP_INVOKE_COMPOSABLE, LABEL_ID, 1, 0), arrayOf("Nested Label")),
        ),
    )
