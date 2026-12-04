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

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A key sent without the interpreted prefix is no receipt while an installed body reads it with the prefix.
 *
 * An installed body reads its own file's literals under `i:<key>`, and the IDE sends a patch for one there. An IDE that
 * lost its view of the app (a restart, while the app kept its installed bodies) sends the plain key: the compiled
 * readers take it and the installed body does not. Counting it would make the IDE read the push as complete over an
 * unchanged body, so it is stored and not counted, and the IDE takes the structural reload.
 *
 * Keys are unique to this class: the overlay and its read sites are process-wide.
 */
class InterpreterInterpretedKeyGuardTest {

    @Test
    fun aPlainKeyShadowedByAnInstalledBodyIsNotCountedUntilThatBodyIsGone() {
        val plain = "T5Guard.kt:10"
        val interpreted = "i:$plain"
        Interpreter.literalInt(plain, 1) // a compiled body read it once
        Interpreter.literalInt(interpreted, 1) // and an installed body reads it now

        assertEquals(0, Interpreter.applyLiteralPatchWithGeneration(mapOf(plain to 7)).patched, "the installed body is not reached")
        assertEquals(
            2,
            Interpreter.applyLiteralPatchWithGeneration(mapOf(plain to 7, interpreted to 7)).patched,
            "both readers, each under its own key",
        )

        Interpreter.forgetLiteralSites(listOf(interpreted))
        assertEquals(1, Interpreter.applyLiteralPatchWithGeneration(mapOf(plain to 8)).patched, "the body is gone: the compiled reader counts")
        assertEquals(0, Interpreter.applyLiteralPatchWithGeneration(mapOf(interpreted to 8)).patched, "and nothing reads the interpreted key")
    }

    @Test
    fun aPlainKeyNoInstalledBodyReadsCountsAsBefore() {
        val plain = "T5Guard.kt:20"
        Interpreter.literalInt(plain, 1)
        assertEquals(1, Interpreter.applyLiteralPatchWithGeneration(mapOf(plain to 3)).patched)
    }
}
