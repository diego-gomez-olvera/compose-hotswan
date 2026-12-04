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
package com.skydoves.compose.hotswan

import com.skydoves.compose.hotswan.BytecodeInvocations.invocationsIn
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **Refused-class notice wiring, asserted in bytecode, because every other test here is a pure
 * function.**
 *
 * `SkipManifestReader` can be perfect and the feature still dead: the whole user-visible half of the
 * refused-class notice is one call in `runForFiles`. Deleting it breaks nothing that compiles and no
 * unit test that reads a manifest, which is exactly the shape of a vacuous suite. So the call itself
 * is pinned here, positionally.
 *
 * The two properties that matter:
 *  - `runForFiles` really does reach the notice (it is the only entry point that knows which files
 *    the user changed; `run` collapses them to Gradle module paths and can never recover them);
 *  - the notice is produced after the Gradle build, not before. That ordering is the soundness
 *    argument: only after the build has the compiler read the bytes on disk and rewritten the
 *    manifest from them, so only then does a `sourceHash` match prove the sentence is about code the
 *    compiler actually saw.
 */
class RefusedClassNoticeWiringTest {

  private companion object {
    const val PKG = BytecodeInvocations.PKG
    const val SERVICE = "$PKG/HotReloadService"
    const val READER = "$PKG/analyzer/SkipManifestReader"
  }

  @Test
  fun `THE WIRING — runForFiles reports the refused classes, and does it AFTER the build`() {
    val calls = invocationsIn("HotReloadService", "runForFiles")
    val run = calls.indexOfFirst { it == "$SERVICE.run" }
    val report = calls.indexOfFirst { it == "$SERVICE.reportRefusedClasses" }
    assertTrue(
      "runForFiles must call reportRefusedClasses — without it M-1's whole user-visible half " +
        "is dead code. Calls seen: $calls",
      report >= 0,
    )
    assertTrue("runForFiles must still delegate to `run`. Calls seen: $calls", run >= 0)
    assertTrue(
      "the notice must come AFTER `run`; before it, the manifest describes the PREVIOUS " +
        "build's text and the sourceHash gate would silence it on every real edit. " +
        "Calls seen: $calls",
      report > run,
    )
  }

  @Test
  fun `the notice is not gated on ok, so a legitimately empty reload still explains itself`() {
    // The case this protects: the user's edited file held only a refused class, so nothing was
    // pushed and the outcome is `ok = false`. Gating on `ok` would bring back exactly the silence
    // the notice exists to remove, on the one reload where the explanation matters most.
    val calls = invocationsIn("HotReloadService", "runForFiles")
    assertTrue(
      "runForFiles must not gate the notice on Result.ok. Calls seen: $calls",
      calls.none { it == "$SERVICE\$Result.getOk" },
    )
  }

  @Test
  fun `the report path reads the manifest and logs — it never talks to the device`() {
    val calls = invocationsIn("HotReloadService", "reportRefusedClasses")
    assertTrue(
      "reportRefusedClasses must consult the manifest. Calls seen: $calls",
      calls.any { it == "$READER.refusalNoticeFor" },
    )
    assertTrue(
      "a diagnostic must never open a socket or spawn a process. Calls seen: $calls",
      calls.none { it.startsWith("java/net/Socket") || it.startsWith("java/lang/ProcessBuilder") },
    )
  }
}
