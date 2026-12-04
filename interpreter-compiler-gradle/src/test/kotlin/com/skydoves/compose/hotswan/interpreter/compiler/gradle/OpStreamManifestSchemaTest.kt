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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **The op-stream manifest's `schemaVersion` check, and proof it can fire.**
 *
 * Written in the sibling readers' idiom: the future-schema fixture is expressed as
 * `SCHEMA_VERSION + 1` rather than a hard-coded number, so the test survives the next bump instead of
 * silently becoming a no-op (`SkipManifestReaderTest`, `LiteralKeyManifestReaderTest` and
 * `IosBorrowedTopologyTest` all do exactly this).
 */
class OpStreamManifestSchemaTest {

  @Test
  fun theMirroredConstantMatchesTheWriter() {
    // `OpStreamManifestWriter.SCHEMA_VERSION` is `internal` to `:interpreter-compiler-pre`, a module this
    // one does not depend on, so the value is duplicated by hand. Pinned here so a bump on the writer
    // side that forgets this one is a test failure and not a build that refuses its own manifests.
    assertEquals(4, OpStreamManifestSchema.SCHEMA_VERSION)
  }

  // ─── The refusal ──────────────────────────────────────────────────────────────────────────────

  @Test
  fun aManifestFromAFutureSchemaIsRefusedByName() {
    val refusal = OpStreamManifestSchema.refusalFor(manifest(OpStreamManifestSchema.SCHEMA_VERSION + 1))
    assertNotNull(refusal)
    assertTrue(refusal!!, refusal.contains("schema v${OpStreamManifestSchema.SCHEMA_VERSION + 1}"))
    assertTrue(refusal, refusal.contains("up to v${OpStreamManifestSchema.SCHEMA_VERSION}"))
    assertTrue(refusal, refusal.contains("newer HotSwan compiler plugin"))
    // The remedy and the (safe) outcome both have to be in the sentence.
    assertTrue(refusal, refusal.contains("Update the HotSwan Gradle plugin"))
    assertTrue(refusal, refusal.contains("full reload"))
  }

  @Test
  fun theRefusalReachesTheProductionDeltaReaderAsANamedUnavailable() {
    // The check is worth nothing in isolation: this is the production path it actually guards, and the
    // `Unavailable` reason is what `IosDeltaDeclsValueSource` logs to the developer.
    val derived = deriveIosDeltaDecls(
      manifestJson = manifest(OpStreamManifestSchema.SCHEMA_VERSION + 1),
      subjectKeys = listOf("org.example.Screen()"),
      readSource = { "package org.example\n" },
    )
    val unavailable = derived as? IosDeltaDeclsDerivation.Unavailable
      ?: error("a future-schema manifest must be Unavailable, was $derived")
    assertTrue(unavailable.reason, unavailable.reason.contains("instant-reload data is schema"))
  }

  @Test
  fun theSchemaGuardRunsBeforeEveryOtherGuard() {
    // A future-schema manifest that is also missing its build stamp must be reported as the schema
    // problem, not as the stamp one: the stamp reader is exactly the kind of key whose meaning a newer
    // writer may have changed, so its verdict cannot be trusted to name the real cause.
    val derived = deriveIosDeltaDecls(
      manifestJson = """{"schemaVersion": ${OpStreamManifestSchema.SCHEMA_VERSION + 1}}""",
      subjectKeys = listOf("org.example.Screen()"),
      readSource = { "package org.example\n" },
    )
    val unavailable = derived as IosDeltaDeclsDerivation.Unavailable
    assertTrue(unavailable.reason, unavailable.reason.contains("instant-reload data is schema"))
    assertTrue(unavailable.reason, !unavailable.reason.contains("carries no build stamp"))
  }

  // ─── What must not be refused ─────────────────────────────────────────────────────────────────

  @Test
  fun theCurrentSchemaIsRead() {
    assertNull(OpStreamManifestSchema.refusalFor(manifest(OpStreamManifestSchema.SCHEMA_VERSION)))
  }

  @Test
  fun everyOlderSchemaIsStillRead() {
    // The deliberate deviation from the sibling readers' strict `!=`. Every bump so far was purely
    // additive and this module's readers degrade structurally on an absent key, so refusing an older
    // manifest would turn a working instant reload into a full one for no reason.
    for (version in 1 until OpStreamManifestSchema.SCHEMA_VERSION) {
      assertNull("v$version must still be readable", OpStreamManifestSchema.refusalFor(manifest(version)))
    }
  }

  @Test
  fun aManifestThatDeclaresNoSchemaProvesNothing_andIsNotRefused() {
    // "I cannot tell" is not "you are too new". The caller's structural guards decline such a file by
    // name one line later, which is a better sentence than a version accusation.
    assertNull(OpStreamManifestSchema.refusalFor("""{"count": 0, "composables": []}"""))
    assertNull(OpStreamManifestSchema.declaredVersionOf("""{"count": 0}"""))
  }

  @Test
  fun aManifestThatWillNotParseIsToleratedRatherThanThrowing() {
    assertNull(OpStreamManifestSchema.refusalFor("not json at all"))
    assertNull(OpStreamManifestSchema.refusalFor(""))
    assertNull(OpStreamManifestSchema.declaredVersionOf("""{"schemaVersion": "four"}"""))
  }

  @Test
  fun theDeclaredVersionIsReadBackExactly() {
    assertEquals(4, OpStreamManifestSchema.declaredVersionOf(manifest(4)))
    assertEquals(11, OpStreamManifestSchema.declaredVersionOf(manifest(11)))
  }

  private fun manifest(version: Int): String =
    """{"schemaVersion": $version, "count": 0, "composables": [], "reloadableDecls": []}"""
}
