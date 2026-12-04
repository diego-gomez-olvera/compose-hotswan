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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket

/**
 * Pins the manifest freshness check ([manifestProvenance] and its two call sites in
 * [pushOpStreamReloadOverSocket]).
 *
 * A stale op-stream manifest diffed against the baseline reads as "nothing changed" and would report a
 * zero-update success over a stale screen. The contract:
 *  - a manifest whose `build` stamp still verifies against the sources on disk may back the zero-update
 *    instant success (a genuine no-op must stay instant, or every comment edit costs a warm restart);
 *  - a manifest with no stamp is unknown, never fresh: it keeps the legacy push behaviour but may not back
 *    an evidence-free success;
 *  - a manifest proven not current (a source moved since it was written, or the producer marked its own
 *    walk degraded) is refused for every fast-path outcome;
 *  - a non-empty changed-file set over sources this compile reads contradicts a zero-changed-declaration
 *    gate result, and the side with no evidence must not win.
 */
class HotReloadIosManifestFreshnessTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  /** `<module>/build/generated/hotswan-v2/`: the manifest and its baseline/adapter siblings, as on a real build. */
  private val generatedDir: File by lazy { tmp.newFolder("shared", "build", "generated", "hotswan-v2") }

  /** The module source file the stamps are evidence about. */
  private val source: File by lazy {
    ManifestStampTestSupport.sourceFile(tmp.newFolder("shared-src"), text = "package demo\nfun x() = 1\n")
  }

  // ── 1. The legitimate no-op stays instant ──────────────────────────────────────────────────────────────

  @Test(timeout = 10_000)
  fun `a stamp that still matches the sources on disk backs the zero-update instant success`() {
    val manifest = manifest(freshStamp())
    val port = deadPort() // nothing to push; the manifest decides what, [liveApp] proves who
    assertEquals(
      OpStreamPushResult.Applied(installedCount = 0, port = port, pushedCount = 0),
      push(manifest, documents(port)),
    )
  }

  // ── 2. An evidence-free green is not available ─────────────────────────────────────────────────────────

  @Test(timeout = 10_000)
  fun `a manifest with no build stamp cannot back the zero-update instant success`() {
    // An unstamped manifest is not evidence of staleness but the absence of evidence, so it may not
    // stand behind a success nobody can verify.
    val result = push(manifest(stamp = null), documents(deadPort()))
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
    assertTrue(
      "the reason must say the claim cannot be proven, got: ${reason(result)}",
      reason(result).contains("cannot prove your edit was compiled") &&
        reason(result).contains("no build stamp"),
    )
    // ...and both legs must route away from the fast path, which is what makes the IDE run the full reload.
    assertEquals(FastDecision.FALLBACK, fastPathDecision(result, fastPathOnly = true))
    assertEquals(FastDecision.COPY, fastPathDecision(result, fastPathOnly = false))
  }

  // ── 3. An edit that was never compiled ────────────────────────────────────────────────────────────────

  @Test(timeout = 10_000)
  fun `an edit that was never compiled is refused, and the refusal names the file`() {
    val manifest = manifest(freshStamp())
    // The user edits and nothing recompiles, so the manifest keeps describing the old bytes.
    source.appendText("\nfun theEditThatWasNeverCompiled() = 2\n")
    val result = push(manifest, documents(deadPort()))
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
    assertTrue(
      "the reason must name the uncompiled file, got: ${reason(result)}",
      reason(result).contains("was not compiled into the instant-reload data") &&
        reason(result).contains(source.name),
    )
    // ...and the refusal must be typed, not only worded: this is the one `NotApplicable` that condemns the
    // warm-restart leg as well, and the flag is what carries that to the leg that would otherwise ship.
    assertTrue(
      "a stale-provenance refusal must raise buildOutputStale",
      (result as OpStreamPushResult.NotApplicable).buildOutputStale,
    )
  }

  // ── 3b. ...and the full leg refuses instead of shipping the previous version ───────────────────────────

  @Test
  fun `a stale build output stops the full leg instead of shipping it under a success report`() {
    val manifest = manifest(freshStamp())
    source.appendText("\nfun theEditThatWasNeverCompiled() = 2\n")
    val result = push(manifest, documents(deadPort()))

    // `fastPathDecision` sends this to COPY, and COPY would relink the same klib the stale manifest was
    // emitted beside, rendering the previous variant under a success report.
    assertEquals(FastDecision.COPY, fastPathDecision(result, fastPathOnly = false))

    val refusal = iosStaleBuildOutputRefusal(result, fastPathOnly = false)
    assertTrue("the full leg must refuse, got null", refusal != null)
    assertTrue(
      "the refusal must name the file and both remedies, got: $refusal",
      refusal!!.contains(source.name) &&
        refusal.contains("save again") &&
        refusal.contains("--rerun"),
    )

    // The fast leg copies no framework, so it has nothing to refuse, and the delta tier it does reach is
    // already closed to this case (a stale-provenance refusal carries no `deltaCandidate`).
    assertNull(iosStaleBuildOutputRefusal(result, fastPathOnly = true))
    assertNull((result as OpStreamPushResult.NotApplicable).deltaCandidate)
  }

  @Test
  fun `every OTHER refusal still falls through to the warm restart, which is right for those`() {
    // "The warm restart relinks every module, so the edit lands" holds for every refusal about the edit.
    // Narrowing the gate to `buildOutputStale` keeps those working; a gate on "is NotApplicable" would
    // turn every uncovered edit on iOS into a build failure.
    val aboutTheEdit = OpStreamPushResult.NotApplicable("uncovered edit: demo.Home()")
    assertEquals(FastDecision.COPY, fastPathDecision(aboutTheEdit, fastPathOnly = false))
    assertNull(iosStaleBuildOutputRefusal(aboutTheEdit, fastPathOnly = false))

    assertNull(iosStaleBuildOutputRefusal(OpStreamPushResult.Failed("restart required"), fastPathOnly = false))
    assertNull(
      iosStaleBuildOutputRefusal(
        OpStreamPushResult.Applied(installedCount = 1, port = 1),
        fastPathOnly = false,
      ),
    )
  }

  @Test(timeout = 10_000)
  fun `a stale manifest is refused for a CHANGED-declaration push too, not only for the no-op`() {
    // The gate here would happily push: `demo.Home()` is covered, adapter-eligible and its fp moved. But the
    // streams it would carry come from a manifest that predates the source on disk.
    val manifest = manifest(freshStamp(), decls = listOf(Triple("demo.Home()", "new", true)))
    adapterSubjects("demo.Home()")
    baseline(mapOf("demo.Home()" to "old"))
    source.writeText("package demo\nfun x() = 999\n")
    val result = push(manifest, documents(deadPort()))
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
    assertTrue(reason(result).contains("was not compiled into the instant-reload data"))
  }

  @Test(timeout = 10_000)
  fun `a producer-declared degraded walk is refused`() {
    // The compiler contained a per-declaration failure and reported it. Its declaration list is incomplete,
    // which the gate would otherwise read as a benign "declaration removed"; the status makes it a refusal.
    val degraded = ManifestStampTestSupport.stampJson(
      listOf(source),
      module = "shared",
      status = "degraded:declaration-walk-failed",
    )
    val result = push(manifest(degraded), documents(deadPort()))
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
    assertTrue(
      "the reason must carry the producer's own status, got: ${reason(result)}",
      reason(result).contains("could not produce complete instant-reload data") &&
        reason(result).contains("degraded:declaration-walk-failed"),
    )
  }

  // ── 4. The IDE's changed-file set vs. a zero-changed-declaration result ────────────────────────────────

  @Test(timeout = 10_000)
  fun `a changed file this compile reads contradicts a zero-change census and is refused`() {
    val manifest = manifest(freshStamp())
    val result = push(manifest, documents(deadPort()), changed = listOf(source.absolutePath))
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
    assertTrue(
      "the reason must name the edited file, got: ${reason(result)}",
      reason(result).contains("produced no instant-reloadable change") && reason(result).contains(source.name),
    )
  }

  @Test(timeout = 10_000)
  fun `a changed file this iOS compile never reads does not cost a warm restart`() {
    // An `androidMain` (or other-target) edit is not this manifest's business: the stamp lists exactly the
    // files the compile read, and only those can contradict it.
    val manifest = manifest(freshStamp())
    val port = deadPort()
    val elsewhere = ManifestStampTestSupport.sourceFile(tmp.newFolder("androidMain"), name = "Other.kt")
    assertEquals(
      OpStreamPushResult.Applied(installedCount = 0, port = port, pushedCount = 0),
      push(manifest, documents(port), changed = listOf(elsewhere.absolutePath)),
    )
  }

  // ── 5. The pure helpers ───────────────────────────────────────────────────────────────────────────────

  @Test
  fun `provenance helpers - unstamped, order-independent, missing file, tampered status`() {
    // A schema 1 or 2 manifest is unknown, never "fresh".
    assertNull(parseManifestStamp("""{"schemaVersion": 2, "count": 0, "composables": []}"""))
    assertEquals(
      ManifestProvenance.Unstamped,
      manifestProvenance("""{"schemaVersion": 2, "count": 0, "composables": []}"""),
    )

    val a = ManifestStampSource("/m/A.kt", EmittedClassFingerprint.hash("a".toByteArray()))
    val b = ManifestStampSource("/m/B.kt", EmittedClassFingerprint.hash("b".toByteArray()))
    // The digest is path-sorted, so `moduleFragment.files` order cannot change the token.
    assertEquals(
      manifestStampToken("m", MANIFEST_STAMP_STATUS_OK, listOf(a, b)),
      manifestStampToken("m", MANIFEST_STAMP_STATUS_OK, listOf(b, a)),
    )
    val bytes = mapOf("/m/A.kt" to "a".toByteArray(), "/m/B.kt" to "b".toByteArray())
    val stamp = ManifestStamp(
      token = manifestStampToken("m", MANIFEST_STAMP_STATUS_OK, listOf(a, b)),
      module = "m",
      status = MANIFEST_STAMP_STATUS_OK,
      sources = listOf(a, b),
    )
    assertEquals(ManifestProvenance.Current, manifestProvenance(stamp) { bytes[it] })
    // A deleted source is a change like any other, never "unchanged because unreadable".
    val afterDelete = manifestProvenance(stamp) { if (it == "/m/B.kt") null else bytes[it] }
    assertTrue("$afterDelete", afterDelete is ManifestProvenance.NotCurrent)
    assertTrue((afterDelete as ManifestProvenance.NotCurrent).detail.contains("B.kt"))
    // `status` is inside the digest, so a degraded stamp cannot be re-labelled `ok` and pass.
    val relabelled = stamp.copy(
      status = MANIFEST_STAMP_STATUS_OK,
      token = manifestStampToken("m", "degraded:x", listOf(a, b)),
    )
    assertTrue(manifestProvenance(relabelled) { bytes[it] } is ManifestProvenance.NotCurrent)
  }

  @Test
  fun `the IDE changed-source property parses on commas and the path separator`() {
    assertEquals(emptyList<String>(), parseChangedSourcePaths(null))
    assertEquals(emptyList<String>(), parseChangedSourcePaths("  ,, "))
    assertEquals(
      listOf(File("/a/A.kt").absolutePath, File("/b/B.kt").absolutePath),
      parseChangedSourcePaths(" /a/A.kt , /b/B.kt "),
    )
    assertEquals(
      listOf(File("/a/A.kt").absolutePath, File("/b/B.kt").absolutePath),
      parseChangedSourcePaths("/a/A.kt${File.pathSeparator}/b/B.kt"),
    )
  }

  // ── fixtures ──────────────────────────────────────────────────────────────────────────────────────────

  /** A stamp that matches [source]'s current bytes, as a real compile writes it. */
  private fun freshStamp(): String = ManifestStampTestSupport.stampJson(listOf(source), module = "shared")

  /**
   * `<module>/build/generated/hotswan-v2/op-stream-manifest.json` carrying [decls] (default: one covered,
   * unchanged declaration, so the gate allows with an empty changed set and takes the no-op branch) and
   * [stamp].
   */
  private fun manifest(
    stamp: String?,
    decls: List<Triple<String, String, Boolean>> = listOf(Triple("demo.Home()", "h1", true)),
  ): File {
    val comps = decls.filter { it.third }.joinToString(", ") { (k, _, _) ->
      """{"funKey": ${declKeyToFunKey(k)}, "valueParamCount": 0, "ops": [1], "consts": []}"""
    }
    val rows = decls.joinToString(", ") { (k, fp, cov) -> """{"key": "$k", "fp": "$fp", "covered": $cov}""" }
    val build = stamp?.let { """"build": $it, """ }.orEmpty()
    // The default baseline agrees with the default decls, so nothing changed: the zero-update branch.
    if (!File(generatedDir, BASELINE_SHARD_FILE_NAME).isFile) {
      baseline(decls.associate { it.first to it.second })
    }
    return File(generatedDir, "op-stream-manifest.json").apply {
      writeText(
        """{"schemaVersion": 3, "count": ${decls.count { it.third }}, """ +
          """$build"composables": [$comps], "reloadableDecls": [$rows]}""",
      )
    }
  }

  private fun baseline(map: Map<String, String>): File =
    File(generatedDir, BASELINE_SHARD_FILE_NAME).apply { writeText(EmittedClassFingerprint.serialize(map)) }

  private fun adapterSubjects(vararg keys: String) {
    File(generatedDir, ADAPTER_SUBJECTS_FILE_NAME)
      .writeText(keys.joinToString(prefix = "[", postfix = "]") { "\"$it\"" })
  }

  private fun documents(port: Int): File =
    tmp.newFolder("CONTAINER-A", "Documents").apply {
      File(this, HOTSWAN_PORT_FILE_NAME).writeText(port.toString())
    }

  /**
   * A live app on the reload port reporting no image identity (a runtime older than the `image=` line).
   * The zero-update success may stand on it: contact proven, identity unknown, so fail open. Injected
   * because the zero-update branch makes device contact; a `Documents/hotswan_v2_port` file alone
   * outlives the process that wrote it.
   */
  private val liveApp: (Int) -> IosInstantProbe = { IosInstantProbe(reachable = true, imageId = null) }

  private fun push(
    manifest: File,
    documents: File,
    changed: List<String> = emptyList(),
    probe: (Int) -> IosInstantProbe = liveApp,
  ): OpStreamPushResult = pushOpStreamReloadOverSocket(
    documents = documents,
    manifestFile = manifest,
    buildId = "b",
    pluginVersion = "v",
    baselineFile = File(generatedDir, BASELINE_SHARD_FILE_NAME),
    udid = "SIM-A",
    connectTimeoutMs = 300,
    readTimeoutMs = 300,
    changedSourcePaths = changed,
    instantProbe = probe,
  )

  private fun reason(result: OpStreamPushResult): String =
    (result as? OpStreamPushResult.NotApplicable)?.reason ?: "<not a NotApplicable: $result>"

  /** A closed loopback port: no case here pushes, so nothing may dial it for real. */
  private fun deadPort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
}
