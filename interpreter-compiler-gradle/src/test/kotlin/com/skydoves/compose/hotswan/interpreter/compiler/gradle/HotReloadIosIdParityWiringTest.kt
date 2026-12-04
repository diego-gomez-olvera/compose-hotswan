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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket

/**
 * The false-covered audit, wired. [OpStreamIdParityAudit] is unit-tested as pure logic elsewhere; these
 * tests prove it is actually reached from the real push path, reads the registered-id sidecar as a manifest
 * sibling (so the union spans dependency modules for free), and reports through the injected note sink.
 *
 * Every case here decides without a simulator: the port file points at a dead port, so a test that
 * accidentally depended on a live device would hang rather than pass.
 */
class HotReloadIosIdParityWiringTest {

  @get:Rule
  public val tmp: TemporaryFolder = TemporaryFolder()

  // ── fixtures (same shapes as HotReloadIosCrossModuleManifestTest) ─────────────────────────────────────

  private fun documentsWithPort(port: Int): File {
    val documents = tmp.newFolder("Documents")
    File(documents, HOTSWAN_PORT_FILE_NAME).writeText(port.toString())
    return documents
  }

  private fun deadPort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

  /**
   * A schema-v2 manifest whose single covered decl carries [ops] verbatim, so a test can plant an exact id.
   * `[9, <id>, 0]` is `OP_INVOKE_COMPOSABLE_STACK` with a receiver count of 0, the shortest real shape that
   * carries a registered id.
   */
  private fun manifestWithOps(key: String, fp: String, ops: List<Int>): String {
    val comp = """{"funKey": ${declKeyToFunKey(key)}, "valueParamCount": 0, """ +
      """"ops": [${ops.joinToString(", ")}], "consts": []}"""
    // Schema v4 carries the signature digest beside `fp`; [baselineOf] seeds the same value, so a moved
    // `fp` models a body edit and the gate still reaches the audit these tests are about.
    val rd = """{"key": "$key", "fp": "$fp", "covered": true, "sigFp": "${sigOf(key)}"}"""
    return """{"schemaVersion": 4, "count": 1, "composables": [$comp], "reloadableDecls": [$rd]}"""
  }

  /** The stable per-key signature digest these fixtures use; see [manifestWithOps]. */
  private fun sigOf(key: String): String = "sig-${key.hashCode()}"

  /** Materialize a module dir with its manifest, adapter-subjects sidecar, and registered-id sidecar. */
  private fun module(
    name: String,
    manifestJson: String,
    adapterSubject: String,
    registeredIds: List<Int>?,
  ): File {
    val gen = tmp.newFolder(name, "build", "generated", "hotswan-v2")
    File(gen, ADAPTER_SUBJECTS_FILE_NAME).writeText("[\"$adapterSubject\"]")
    if (registeredIds != null) {
      File(gen, EXIT_REGISTRY_IDS_FILE_NAME)
        .writeText("""{"exit": [${registeredIds.joinToString(", ")}]}""")
    }
    return File(gen, "op-stream-manifest.json").apply { writeText(manifestJson) }
  }

  /** The baseline shard: `key → fp` plus the `@sig:` signature rows a real promote writes. */
  private fun baselineOf(map: Map<String, String>): File =
    tmp.newFile().apply {
      val rows = LinkedHashMap(map)
      for (key in map.keys) rows[BASELINE_SIGNATURE_KEY_PREFIX + key] = sigOf(key)
      writeText(EmittedClassFingerprint.serialize(rows))
    }

  /**
   * Run a push that reaches the audit, collecting the notes it emits.
   *
   * The gate runs before the request is built and refuses the fast path outright on an uncovered or
   * non-reloadable edit, so a test that wants to observe the audit must present a changed, covered,
   * adapter-eligible declaration: [baseline] deliberately disagrees with the manifest's fingerprint.
   * The audit then runs before the socket is touched, which is why a dead port is fine.
   */
  private fun pushCollectingNotes(
    manifest: File,
    deps: List<File> = emptyList(),
    baseline: Map<String, String> = mapOf("app.Root()" to "old"),
  ): List<String> {
    val notes = ArrayList<String>()
    pushOpStreamReloadOverSocket(
      documents = documentsWithPort(deadPort()),
      manifestFile = manifest,
      dependencyManifestFiles = deps,
      buildId = "b",
      pluginVersion = "v",
      baselineFile = baselineOf(baseline),
      connectTimeoutMs = 200,
      readTimeoutMs = 200,
      note = { notes.add(it) },
    )
    return notes
  }

  // ── the wiring ───────────────────────────────────────────────────────────────────────────────────────

  @Test(timeout = 20_000)
  fun `an emitted id no registrar registered is REPORTED on the real push path`() {
    // The producer emitted id 4242; the module's registry holds only 1 and 2. On a device this stream is
    // rejected at install while the task reports a successful push: the false-covered bug.
    val own = module(
      "shared",
      manifestWithOps("app.Root()", "new", listOf(9, 4242, 0)),
      adapterSubject = "app.Root()",
      registeredIds = listOf(1, 2),
    )

    val notes = pushCollectingNotes(own)

    assertTrue(
      "the audit must fire from the real push path, not just from its unit tests. Notes: $notes",
      notes.any { it.contains("PARITY BROKEN") },
    )
    assertTrue("the offending id must be named", notes.any { it.contains("4242") })
    assertTrue(
      "the note must state the user-visible consequence — a green build hiding a stale edit",
      notes.any { it.contains("stale") },
    )
    // Every note carries the stable [IOS_DIAGNOSTIC_NOTE_HEAD]. The task logs the notes at `quiet` (the
    // only level surviving the IDE's `-q`), the IDE streams every `hotswan-ios:`-headed line to the tool
    // window, and `resolveIosGradleFailureReason` excludes this head so a diagnostic is never surfaced as
    // the failure reason of an unrelated failing leg.
    assertTrue(
      "every diagnostic note must carry the stable head the IDE streams + excludes. Notes: $notes",
      notes.all { it.startsWith(IOS_DIAGNOSTIC_NOTE_HEAD) },
    )
  }

  @Test(timeout = 20_000)
  fun `a registered id produces no note at all`() {
    val own = module(
      "shared",
      manifestWithOps("app.Root()", "new", listOf(9, 777, 0)),
      adapterSubject = "app.Root()",
      registeredIds = listOf(777),
    )
    assertEquals("a clean audit must be silent", emptyList<String>(), pushCollectingNotes(own))
  }

  /**
   * The cross-module case, which is why the sidecar is read per manifest rather than from one task property.
   * `:shared`'s stream references an id that only `:ui-components` registers, a supported path. Reading only
   * the entry module's registry would fabricate a divergence here, and on a real app that means hundreds of
   * false warnings, which is worse than no audit at all.
   */
  @Test(timeout = 20_000)
  fun `an id registered only by a DEPENDENCY module is clean`() {
    val own = module(
      "shared",
      manifestWithOps("app.Root()", "new", listOf(9, 555, 0)),
      adapterSubject = "app.Root()",
      registeredIds = listOf(1), // the entry module does not register 555
    )
    val dep = module(
      "ui-components",
      manifestWithOps("ui.Card()", "same", listOf(9, 1, 0)),
      adapterSubject = "ui.Card()",
      registeredIds = listOf(555), // the dependency does
    )

    val notes = pushCollectingNotes(
      own,
      deps = listOf(dep),
      baseline = mapOf("app.Root()" to "old", "ui.Card()" to "same"),
    )

    assertFalse(
      "a cross-module id must NOT be reported — the union is read across manifests. Notes: $notes",
      notes.any { it.contains("PARITY BROKEN") },
    )
  }

  /**
   * An absent sidecar means "cannot audit", not "nothing is registered". Auditing against an empty union
   * would report every id in the program as broken: the fabricated finding that makes a check worth less
   * than none.
   */
  @Test(timeout = 20_000)
  fun `no registry sidecar means the audit stays silent instead of flagging everything`() {
    val own = module(
      "shared",
      manifestWithOps("app.Root()", "new", listOf(9, 12345, 0)),
      adapterSubject = "app.Root()",
      registeredIds = null, // sidecar absent, e.g. an older plugin or a cache miss
    )
    assertEquals(emptyList<String>(), pushCollectingNotes(own))
  }

  /**
   * A stream the walk could not read is unchecked, not verified. Opcode 250 is not in the wire table, so the
   * audit declines that stream and must say so: silence would read as a clean bill of health while examining
   * nothing.
   */
  @Test(timeout = 20_000)
  fun `a stream using an unmodelled opcode is reported as UNCHECKED`() {
    val own = module(
      "shared",
      manifestWithOps("app.Root()", "new", listOf(250, 0)),
      adapterSubject = "app.Root()",
      registeredIds = listOf(1),
    )

    val notes = pushCollectingNotes(own)

    assertTrue(
      "a declined stream must be announced, not counted as verified. Notes: $notes",
      notes.any { it.contains("NOT APPLIED") && it.contains("UNCHECKED") },
    )
    assertFalse(
      "declining is not a divergence — it must not be reported as broken parity",
      notes.any { it.contains("PARITY BROKEN") },
    )
  }

  // ── the sidecar parser ───────────────────────────────────────────────────────────────────────────────

  @Test
  fun `every registry bucket is unioned`() {
    // Mapping each opcode to its own registry would be a second contract to keep in sync, and getting it
    // wrong fabricates divergences. A union can only be more permissive, and the audit's job is to catch an
    // id no registry holds.
    val json = """{"compositionLocal": [1, 2], "exit": [3], "valueExit": [4]}"""
    assertEquals(setOf(1, 2, 3, 4), parseRegisteredIds(json))
  }

  @Test
  fun `malformed or empty registry json yields an empty set rather than throwing`() {
    assertEquals(emptySet<Int>(), parseRegisteredIds("not json"))
    assertEquals(emptySet<Int>(), parseRegisteredIds("{}"))
    assertEquals(emptySet<Int>(), parseRegisteredIds("[1, 2, 3]")) // an array is not the documented shape
  }

  @Test
  fun `non-numeric bucket elements are skipped rather than failing the whole file`() {
    assertEquals(setOf(7), parseRegisteredIds("""{"exit": [7, "oops", null]}"""))
  }
}
