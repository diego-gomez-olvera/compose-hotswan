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

import com.skydoves.compose.hotswan.protocol.Messages
import com.skydoves.compose.hotswan.protocol.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Unit tests for the iOS socket fast path ([pushOpStreamReloadOverSocket], [parseIosServerPort],
 * [buildOpStreamReloadRequest], [MiniJson]): the `hotswanReload<Target>` leg that pushes an op-stream
 * reload straight to the booted app's socket server when it is reachable and a produced manifest exists.
 * No simulator is needed: a loopback [ServerSocket] stands in for the device server, reads the `0x1B`
 * frame, decodes it with the shared `:protocol` codec and replies a `0x1C` frame.
 *
 * Covered contracts:
 *  - flat manifest (typed I/B/S consts) maps to a faithful [Messages.OpStreamReloadRequest] and `Applied`;
 *  - nested-const manifest maps to [Messages.SerializedConst.NestedConst];
 *  - the fall-back modes ([OpStreamPushResult.NotApplicable]) never throw: no port file, an unreachable
 *    port, a missing manifest, and a `count==0` manifest.
 */
class HotReloadIosSocketPushTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  /**
   * A loopback stand-in for the device server: serves the `0x1B` push (recording the request and replying
   * [response]) and keeps accepting, so the post-push `0x1D` health poll is answered on the same port, as on
   * a real device. [healthJson] is the `0x1E` payload; `null` makes the server ignore the health frame (a
   * runtime that does not speak `0x1D`).
   */
  private class FakeReloadServer(
    private val response: Messages.OpStreamReloadResponse,
    private val healthJson: String? = CLEAN_HEALTH_JSON,
  ) : AutoCloseable {
    val server: ServerSocket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val received: AtomicReference<Messages.OpStreamReloadRequest?> = AtomicReference(null)
    private val done = CountDownLatch(1)
    val port: Int get() = server.localPort

    fun start() {
      thread(isDaemon = true, name = "fake-reload-server") {
        try {
          while (!server.isClosed) {
            server.accept().use { socket ->
              val input = DataInputStream(socket.getInputStream())
              val type = input.readByte()
              val size = input.readInt()
              val payload = ByteArray(size)
              input.readFully(payload)
              when (type) {
                Protocol.FRAME_TYPE_OPSTREAM_RELOAD_REQUEST -> {
                  received.set(Protocol.decodeOpStreamReloadRequestFromPayload(payload))
                  socket.getOutputStream().apply {
                    write(Protocol.encodeOpStreamReloadResponse(response))
                    flush()
                  }
                  done.countDown()
                }

                Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST -> healthJson?.let { json ->
                  socket.getOutputStream().apply {
                    write(healthResponseFrame(json))
                    flush()
                  }
                }

                // The third frame pair the real server answers on this port: a freshly launched
                // app reporting an empty op-stream registry. Refusing it here would make the push
                // path's stats read look like a wire failure.
                Protocol.FRAME_TYPE_STATS_REQUEST -> socket.getOutputStream().apply {
                  write(statsResponseFrame())
                  flush()
                }

                else -> error("unexpected frame type $type")
              }
            }
          }
        } catch (_: Exception) {
          // Swallowed: the test asserts on `received` and the helper's return value, not on server errors.
        } finally {
          done.countDown()
        }
      }
    }

    fun awaitDone() {
      done.await(3, TimeUnit.SECONDS)
    }

    override fun close() {
      runCatching { server.close() }
    }
  }

  /** A `Documents` dir carrying a `hotswan_v2_port` file with [port]. */
  private fun documentsWithPort(port: Int): File {
    val documents = tmp.newFolder("Documents")
    File(documents, HOTSWAN_PORT_FILE_NAME).writeText(port.toString())
    return documents
  }

  /**
   * A `Documents` dir whose port file also carries the runtime's `image=` identity line: the two-line shape
   * `HotSwanReloadServer` publishes (`<port>\nimage=<token>\n`), which makes a host-side image comparison
   * possible.
   */
  private fun documentsWithPortAndImage(port: Int, image: String): File {
    val documents = tmp.newFolder("Documents")
    File(documents, HOTSWAN_PORT_FILE_NAME).writeText("$port\n$IOS_PORT_FILE_IMAGE_PREFIX$image\n")
    return documents
  }

  private fun manifestFile(json: String): File = tmp.newFile().apply { writeText(json) }

  @Test(timeout = 15_000)
  fun `flat manifest with typed consts pushes the right request and returns Applied`() {
    val json =
      """
      {
        "schemaVersion": 1,
        "count": 2,
        "composables": [
          {
            "funKey": 101,
            "valueParamCount": 0,
            "ops": [1, 2, 3, 4],
            "consts": [
              {"type": "I", "value": 42},
              {"type": "B", "value": true},
              {"type": "S", "value": "line1\nline2"}
            ]
          },
          {
            "funKey": 202,
            "valueParamCount": 2,
            "ops": [5, 6],
            "consts": []
          }
        ]
      }
      """.trimIndent()

    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 2)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(json),
        buildId = "hotswanreload7",
        pluginVersion = "9.9.9-test",
      )
      server.awaitDone()

      assertEquals(OpStreamPushResult.Applied(installedCount = 2, port = server.port), result)

      val expected = Messages.OpStreamReloadRequest(
        buildId = "hotswanreload7",
        pluginVersion = "9.9.9-test",
        streams = linkedMapOf(
          101 to Messages.SerializedOpStream(
            ops = intArrayOf(1, 2, 3, 4),
            consts = listOf(
              Messages.SerializedConst.IntConst(42),
              Messages.SerializedConst.BoolConst(true),
              Messages.SerializedConst.StringConst("line1\nline2"),
            ),
            valueParamCount = 0,
          ),
          202 to Messages.SerializedOpStream(
            ops = intArrayOf(5, 6),
            consts = emptyList(),
            valueParamCount = 2,
          ),
        ),
      )
      assertEquals(expected, server.received.get())
    }
  }

  @Test(timeout = 15_000)
  fun `nested-const manifest maps to NestedConst and round-trips`() {
    val json =
      """
      {
        "schemaVersion": 1,
        "count": 1,
        "composables": [
          {
            "funKey": 7,
            "valueParamCount": 1,
            "ops": [9],
            "consts": [
              {"type": "S", "value": "outer"},
              {"type": "NESTED", "stream": {"ops": [11, 12], "consts": [{"type": "I", "value": 3}], "valueParamCount": 0}}
            ]
          }
        ]
      }
      """.trimIndent()

    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(json),
        buildId = "b",
        pluginVersion = "v",
      )
      server.awaitDone()

      assertEquals(OpStreamPushResult.Applied(installedCount = 1, port = server.port), result)

      val expected = Messages.OpStreamReloadRequest(
        buildId = "b",
        pluginVersion = "v",
        streams = linkedMapOf(
          7 to Messages.SerializedOpStream(
            ops = intArrayOf(9),
            consts = listOf(
              Messages.SerializedConst.StringConst("outer"),
              Messages.SerializedConst.NestedConst(
                Messages.SerializedOpStream(
                  ops = intArrayOf(11, 12),
                  consts = listOf(Messages.SerializedConst.IntConst(3)),
                  valueParamCount = 0,
                ),
              ),
            ),
            valueParamCount = 1,
          ),
        ),
      )
      assertEquals(expected, server.received.get())
    }
  }

  @Test(timeout = 15_000)
  fun `value-class const manifest maps to ValueClassConst and round-trips`() {
    // `bits` is a plain decimal Long (4279967547 = 0xFF1B1F3B, a full 32-bit ARGB beyond Int range). This pins
    // the whole transport chain for a `Color(0xFF……)` op-stream: MiniJson (full-range Long) →
    // buildOpStreamReloadRequest (the "VC" const → ValueClassConst) → :protocol encode/decode (the 0x05 tag).
    val json =
      """
      {
        "schemaVersion": 1,
        "count": 1,
        "composables": [
          {
            "funKey": 99,
            "valueParamCount": 2,
            "ops": [4, 99, 2, 0, 1],
            "consts": [
              {"type": "S", "value": "x"},
              {"type": "VC", "kind": 1, "bits": 4279967547}
            ]
          }
        ]
      }
      """.trimIndent()

    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(json),
        buildId = "vc",
        pluginVersion = "2.0.0",
      )
      server.awaitDone()

      assertEquals(OpStreamPushResult.Applied(installedCount = 1, port = server.port), result)

      val expected = Messages.OpStreamReloadRequest(
        buildId = "vc",
        pluginVersion = "2.0.0",
        streams = linkedMapOf(
          99 to Messages.SerializedOpStream(
            ops = intArrayOf(4, 99, 2, 0, 1),
            consts = listOf(
              Messages.SerializedConst.StringConst("x"),
              Messages.SerializedConst.ValueClassConst(kind = 1, bits = 0xFF1B1F3B),
            ),
            valueParamCount = 2,
          ),
        ),
      )
      assertEquals(expected, server.received.get())
    }
  }

  @Test(timeout = 15_000)
  fun `raw Float Long Double const manifest maps to the primitive consts and round-trips`() {
    // Pins the Gradle wire-decode of the three primitive const types. Without these manifestConst branches a
    // covered stream that const-folds `1.5f`/`7L`/`2.5` (e.g. `Modifier.weight(1f)`) silently drops on the
    // push. FL/DB carry raw bits (Float.toRawBits int32 / Double.toRawBits int64), LN the Long value directly,
    // the exact shape OpStreamManifestWriter renders.
    val json =
      """
      {
        "schemaVersion": 1,
        "count": 1,
        "composables": [
          {
            "funKey": 77,
            "valueParamCount": 0,
            "ops": [7, 0, 7, 1, 7, 2],
            "consts": [
              {"type": "FL", "bits": ${1.5f.toRawBits()}},
              {"type": "LN", "value": 7},
              {"type": "DB", "bits": ${2.5.toRawBits()}}
            ]
          }
        ]
      }
      """.trimIndent()

    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(json),
        buildId = "prim",
        pluginVersion = "2.0.0",
      )
      server.awaitDone()

      assertEquals(OpStreamPushResult.Applied(installedCount = 1, port = server.port), result)

      val expected = Messages.OpStreamReloadRequest(
        buildId = "prim",
        pluginVersion = "2.0.0",
        streams = linkedMapOf(
          77 to Messages.SerializedOpStream(
            ops = intArrayOf(7, 0, 7, 1, 7, 2),
            consts = listOf(
              Messages.SerializedConst.FloatConst(1.5f),
              Messages.SerializedConst.LongConst(7L),
              Messages.SerializedConst.DoubleConst(2.5),
            ),
            valueParamCount = 0,
          ),
        ),
      )
      assertEquals(expected, server.received.get())
    }
  }

  @Test
  fun `MiniJson parses a full-range Long without narrowing to Int or Double`() {
    // The VALUE_CLASS manifest emits `bits` as a bare integer token (0xFF1B1F3B = 4279967547, > Int.MAX). The
    // reader must decode it as a Long: `readNumber` routes non-`.eE` tokens through `String.toLong()`.
    val bare = MiniJson.parse("4279967547")
    assertTrue("expected a Long, got ${bare?.let { it::class.simpleName }}", bare is Long)
    assertEquals(4279967547L, bare)

    // ...and via the exact object shape `manifestConst` reads (`(obj["bits"] as? Number).toLong()`).
    val obj = MiniJson.parse("""{"bits": 4279967547}""") as Map<*, *>
    assertEquals(0xFF1B1F3BL, (obj["bits"] as Number).toLong())
  }

  @Test(timeout = 10_000)
  fun `missing port file falls back to NotApplicable`() {
    val documents = tmp.newFolder("Documents") // no hotswan_v2_port written
    val result = pushOpStreamReloadOverSocket(
      documents = documents,
      manifestFile = manifestFile("""{"schemaVersion":1,"count":1,"composables":[{"funKey":1,"valueParamCount":0,"ops":[1],"consts":[]}]}"""),
      buildId = "b",
      pluginVersion = "v",
    )
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
  }

  @Test(timeout = 10_000)
  fun `port present but nothing listening falls back to NotApplicable (unreachable)`() {
    // Grab an ephemeral port, then close it so nothing is listening → connect is refused.
    val deadPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
    val result = pushOpStreamReloadOverSocket(
      documents = documentsWithPort(deadPort),
      manifestFile = manifestFile("""{"schemaVersion":1,"count":1,"composables":[{"funKey":1,"valueParamCount":0,"ops":[1],"consts":[]}]}"""),
      buildId = "b",
      pluginVersion = "v",
      connectTimeoutMs = 500,
      readTimeoutMs = 500,
    )
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
  }

  @Test(timeout = 10_000)
  fun `missing manifest falls back to NotApplicable`() {
    val result = pushOpStreamReloadOverSocket(
      documents = documentsWithPort(8601),
      manifestFile = File(tmp.root, "does-not-exist.json"),
      buildId = "b",
      pluginVersion = "v",
    )
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
  }

  @Test(timeout = 10_000)
  fun `count-zero manifest falls back to NotApplicable`() {
    val result = pushOpStreamReloadOverSocket(
      documents = documentsWithPort(8601),
      manifestFile = manifestFile("""{"schemaVersion":1,"count":0,"composables":[]}"""),
      buildId = "b",
      pluginVersion = "v",
    )
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
  }

  @Test(timeout = 5_000)
  fun `parseIosServerPort mirrors the tolerant style and accepts any valid port`() {
    assertEquals(8601, parseIosServerPort("8601"))
    assertEquals(8620, parseIosServerPort("8620\n"))
    assertEquals(50123, parseIosServerPort("  50123  ")) // ephemeral port: accepted (local file, not adb)
    assertEquals(65535, parseIosServerPort("65535"))
    assertEquals(null, parseIosServerPort(""))
    assertEquals(null, parseIosServerPort("   "))
    assertEquals(null, parseIosServerPort("not-a-number"))
    assertEquals(null, parseIosServerPort("0"))
    assertEquals(null, parseIosServerPort("70000"))
  }

  // --- link-free fast-path branch decision ([fastPathDecision]): the pure core of the
  //     `hotswanReload<Target>Fast` task's "socket push, else signal fall-back (no framework to copy)". ---

  @Test(timeout = 5_000)
  fun `fastPathDecision maps Applied to APPLIED regardless of fastPathOnly`() {
    val applied = OpStreamPushResult.Applied(installedCount = 1, port = 8601)
    assertEquals(FastDecision.APPLIED, fastPathDecision(applied, fastPathOnly = true))
    assertEquals(FastDecision.APPLIED, fastPathDecision(applied, fastPathOnly = false))
  }

  @Test(timeout = 5_000)
  fun `fastPathDecision maps a socket miss under fastPathOnly to FALLBACK`() {
    // The link-free fast task has no linked framework to copy, so a socket miss (Failed or NotApplicable)
    // must fall back to the full link+copy task, never attempt a copy.
    assertEquals(
      FastDecision.FALLBACK,
      fastPathDecision(OpStreamPushResult.NotApplicable("no instant-reload data (build the app once)"), fastPathOnly = true),
    )
    assertEquals(
      FastDecision.FALLBACK,
      fastPathDecision(OpStreamPushResult.Failed("restart required: schema change"), fastPathOnly = true),
    )
  }

  @Test(timeout = 5_000)
  fun `fastPathDecision maps a socket miss for the full task to COPY`() {
    // The full task does have a linked framework, so a socket miss falls through to the warm-restart copy.
    assertEquals(
      FastDecision.COPY,
      fastPathDecision(OpStreamPushResult.NotApplicable("app not reachable (no reload connection yet)"), fastPathOnly = false),
    )
    assertEquals(
      FastDecision.COPY,
      fastPathDecision(OpStreamPushResult.Failed("server rejected"), fastPathOnly = false),
    )
  }

  // ─────────────────────────────────────────────────────────────────────────────
  //  Silent-stale safety gate matrix, fed through the real pushOpStreamReloadOverSocket entry so it shows
  //  the gate runs before any socket attempt. The fast path is taken iff every changed declaration is a
  //  covered composable; an uncovered / added / removed change routes to NotApplicable (fallback).
  // ─────────────────────────────────────────────────────────────────────────────

  /**
   * A schema-v2 manifest built from the [decls] `(key, fp, covered)` gate rows, with a trivial op-stream
   * for every covered row keyed by `declKeyToFunKey(key)`.
   *
   * The funKey is derived, not invented: the producer emits `composables[].funKey` and
   * `reloadableDecls[].key` from the same declaration through one derivation
   * (`funKeyFor(decl) == stableKey(decl).hashCode()`), so `covered=true` always implies the push carries a
   * stream at `key.hashCode()`. The host joins the two by that identity, so the fixture must obey it.
   */
  private fun v2Manifest(
    decls: List<Triple<String, String, Boolean>>,
    // The `build` provenance stamp. Defaults to a fresh one over [stampSource] (what a real compile writes);
    // pass `null` for a legacy unstamped manifest, or a forged one for the stale/degraded cases.
    stamp: String? = ManifestStampTestSupport.stampJson(listOf(stampSource)),
    // Every composable's ops. The default `[1]` is one the id walk cannot read (its operand is missing), which only
    // the resident instant push's check reads.
    ops: String = "[1]",
    // Each row's `source`, by key; a row without one leaves the field out (the older manifest shape).
    sources: Map<String, String> = emptyMap(),
    // Each file-private row's `callers`, by key; any other row leaves the field out.
    callers: Map<String, List<String>> = emptyMap(),
  ): String {
    val comps = decls.filter { it.third }.joinToString(", ") { (k, _, _) ->
      """{"funKey": ${declKeyToFunKey(k)}, "valueParamCount": 0, "ops": $ops, "consts": []}"""
    }
    val rd = decls.joinToString(", ") { (k, fp, cov) ->
      // A covered row also carries its signature digest. [sigOf] is stable per key, so a fixture that moves only
      // `fp` models a body edit (signature held, still socket-reloadable). A fixture that wants a signature edit
      // moves the baseline's signature instead (see [baselineOf]'s `signatures`).
      val sig = if (cov) """, "sigFp": "${sigOf(k)}"""" else ""
      val source = sources[k]?.let { """, "source": "$it"""" }.orEmpty()
      val refs = callers[k]?.let { list -> """, "callers": [${list.joinToString(", ") { "\"$it\"" }}]""" }.orEmpty()
      """{"key": "$k", "fp": "$fp", "covered": $cov$sig$source$refs}"""
    }
    val count = decls.count { it.third }
    val build = stamp?.let { """"build": $it, """ }.orEmpty()
    return """{"schemaVersion": 4, "count": $count, $build"composables": [$comps], "reloadableDecls": [$rd]}"""
  }

  /**
   * The signature digest a [v2Manifest] covered row carries for [key], the fixture stand-in for
   * `OpStreamManifestWriter.signatureFingerprint(<the declaration's signature span>)`. Stable per key, so
   * "the signature did not move" is the default a test has to opt out of.
   */
  private fun sigOf(key: String): String = "sig-${key.hashCode()}"

  /**
   * The module source file every [v2Manifest] stamp is evidence about, created once per test, so a fresh
   * stamp verifies and a test that wants a stale one can rewrite this file after stamping.
   */
  private val stampSource: File by lazy {
    ManifestStampTestSupport.sourceFile(tmp.newFolder("stamp-src"))
  }

  /**
   * A baseline `key → fp` file in the exact `EmittedClassFingerprint` on-disk format the gate reads back,
   * plus the `@sig:` signature rows a real promote writes ([baselineShardRows]).
   *
   * [signatures] defaults to [sigOf] for every key ("the signature is exactly what the manifest still
   * says", the body-edit case). Pass a moved value to model a signature/default edit, or `emptyMap()` to
   * model a legacy shard with no signature evidence at all.
   */
  private fun baselineOf(
    map: Map<String, String>,
    signatures: Map<String, String> = map.keys.associateWith(::sigOf),
  ): File = tmp.newFile().apply { writeText(EmittedClassFingerprint.serialize(baselineRows(map, signatures))) }

  /** `key → fp` rows plus `@sig:key → sigFp` rows, exactly as a promoted shard holds them. */
  private fun baselineRows(map: Map<String, String>, signatures: Map<String, String>): Map<String, String> =
    LinkedHashMap(map).apply {
      for ((key, sig) in signatures) put(BASELINE_SIGNATURE_KEY_PREFIX + key, sig)
    }

  /** A dead loopback port: the gate must decide without ever connecting to it. */
  private fun deadPort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

  /**
   * Writes the adapter-subjects sidecar (`op-stream-adapter-subjects.json`) next to the manifest. The
   * [manifestFile]/[v2Manifest] helpers create the manifest in [tmp]'s root, so the gate (which reads the
   * sidecar as the manifest's sibling) finds it here. It names the composables the adapter turned into
   * `HotSwanBlocks.blockFor` reloadable sites; a covered composable not in this set is refused the socket
   * fast path (no site means silent stale). When it is absent, the gate treats every covered decl as not
   * reloadable.
   */
  private fun writeAdapterSubjects(vararg subjectKeys: String) {
    File(tmp.root, ADAPTER_SUBJECTS_FILE_NAME)
      .writeText(subjectKeys.joinToString(prefix = "[", postfix = "]") { "\"$it\"" })
  }

  private fun gateBlocked(
    manifest: String,
    baseline: File?,
  ): OpStreamPushResult = pushOpStreamReloadOverSocket(
    documents = documentsWithPort(deadPort()), // never reached when the gate blocks
    manifestFile = manifestFile(manifest),
    buildId = "b",
    pluginVersion = "v",
    baselineFile = baseline,
    connectTimeoutMs = 300,
    readTimeoutMs = 300,
  )

  @Test(timeout = 15_000)
  fun `gate (i) only a covered composable edited reaches the socket and returns Applied`() {
    val baseline = baselineOf(mapOf("demo.Home()" to "old"))
    val manifest = v2Manifest(
      listOf(Triple("demo.Home()", "new", true)), // fp moved, covered ⇒ carried by the push
    )
    writeAdapterSubjects("demo.Home()") // the adapter made a blockFor site for it ⇒ reloadable
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(manifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      server.awaitDone()
      assertEquals(OpStreamPushResult.Applied(installedCount = 1, port = server.port), result)
    }
  }

  /** [documentsWithPort], but under a parent folder named [containerId]: the `…/Application/<UUID>/Documents`
   *  shape the container check reads via `documents.parentFile.name`. */
  private fun documentsInContainer(containerId: String, port: Int): File {
    val documents = File(tmp.newFolder(containerId), "Documents").apply { mkdirs() }
    File(documents, HOTSWAN_PORT_FILE_NAME).writeText(port.toString())
    return documents
  }

  /** Write the `<baseline>.container` sidecar naming [containerId] (the install the baseline was seeded under). */
  private fun File.withContainerSidecar(containerId: String): File =
    apply { File(parentFile, "$name.container").writeText(containerId) }

  @Test(timeout = 10_000)
  fun `gate RISK-E a baseline whose sidecar names a DIFFERENT container is dropped (reinstall) then falls back`() {
    // Exactly gate (i), a covered-only edit that would be Applied, but the baseline's sidecar records a
    // different app-container UUID (an out-of-band reinstall since the baseline was seeded). The stale
    // baseline must be dropped, so `demo.Home()` reads as "added" ⇒ NotApplicable ⇒ warm-restart.
    val baseline = baselineOf(mapOf("demo.Home()" to "old")).withContainerSidecar("CONTAINER-OLD")
    val manifest = v2Manifest(listOf(Triple("demo.Home()", "new", true)))
    val result = pushOpStreamReloadOverSocket(
      documents = documentsInContainer("CONTAINER-NEW", deadPort()), // gate blocks before the socket
      manifestFile = manifestFile(manifest),
      buildId = "b",
      pluginVersion = "v",
      baselineFile = baseline,
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
    )
    assertTrue("stale-baseline (reinstall) must route to NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
  }

  @Test(timeout = 15_000)
  fun `gate RISK-E a baseline whose sidecar names the SAME container is trusted (normal reload)`() {
    // Same covered-only edit; the sidecar matches the current container, so the baseline is trusted and the
    // fast path proceeds (identical to gate (i)): the container check must not over-invalidate.
    val baseline = baselineOf(mapOf("demo.Home()" to "old")).withContainerSidecar("CONTAINER-SAME")
    val manifest = v2Manifest(listOf(Triple("demo.Home()", "new", true)))
    writeAdapterSubjects("demo.Home()") // reloadable (a blockFor site exists)
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsInContainer("CONTAINER-SAME", server.port),
        manifestFile = manifestFile(manifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      server.awaitDone()
      assertEquals(OpStreamPushResult.Applied(installedCount = 1, port = server.port), result)
    }
  }

  @Test(timeout = 10_000)
  fun `gate (ii) a BAILed-composable edit is NotApplicable (uncovered) and never opens the socket`() {
    val baseline = baselineOf(mapOf("demo.Home()" to "h1", "demo.Bail(kotlin.Boolean)" to "b1"))
    val manifest = v2Manifest(
      listOf(
        Triple("demo.Home()", "h1", true), // unchanged covered: fine
        Triple("demo.Bail(kotlin.Boolean)", "b2", false), // changed + uncovered ⇒ offending
      ),
    )
    val result = gateBlocked(manifest, baseline)
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
    assertTrue(
      "reason must name the uncovered edit AND which half of `covered \u2227 adapterEligible` failed, " +
        "got: ${(result as OpStreamPushResult.NotApplicable).reason}",
      result.reason.contains("producer could not express") && result.reason.contains("demo.Bail(kotlin.Boolean)"),
    )
  }

  @Test(timeout = 10_000)
  fun `gate (iii) a non-composable helper or val edit is NotApplicable (uncovered)`() {
    val baseline = baselineOf(mapOf("demo.Home()" to "h1", "demo.Seed" to "s1"))
    val manifest = v2Manifest(
      listOf(
        Triple("demo.Home()", "h1", true),
        Triple("demo.Seed", "s2", false), // a top-level val a composable may read: changed + uncovered
      ),
    )
    val result = gateBlocked(manifest, baseline)
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
    // The val is uncovered, so the refusal must name a specific reason rather than the generic sentence that
    // reads as "HotSwan does not support this composable", and that reason must be true: `demo.Seed` is a
    // top-level val, which has no body for the producer to fail to express.
    assertTrue(
      (result as OpStreamPushResult.NotApplicable).reason,
      result.reason.contains("not a composable body") && result.reason.contains("demo.Seed"),
    )
    assertFalse(
      "a `val` has no body, so the producer cannot have failed to express one: ${result.reason}",
      result.reason.contains("producer could not express"),
    )
  }

  /**
   * The split that produced the sentence above, exercised on the pure gate so each half can be shown alone.
   *
   * Three arms:
   *  1. a parenless key (a top-level `val`) → [FastReloadGate.notComposable];
   *  2. a function key whose body the producer bailed on → [FastReloadGate.notCovered], whose sentence
   *     stays byte-for-byte;
   *  3. one of each → neither list explains the whole offending set, so the generic sentence stands. A mix
   *     must never be described by half of itself.
   */
  @Test(timeout = 5_000)
  fun `a declaration with no body is refused as one, and a bailed body keeps its own sentence`() {
    val seed = FastReloadGate(false, listOf("demo.Seed"), notComposable = listOf("demo.Seed"))
    assertTrue(
      "a top-level val must be named as what it is: ${fastGateRefusalReason(seed)}",
      fastGateRefusalReason(seed).contains("not a composable body") &&
        fastGateRefusalReason(seed).contains("demo.Seed"),
    )

    val bailed = FastReloadGate(false, listOf("demo.Bail()"), notCovered = listOf("demo.Bail()"))
    assertEquals(
      "the op-stream producer could not express this body, so the instant path has nothing to carry — " +
        "the full reload will: [demo.Bail()]",
      fastGateRefusalReason(bailed),
    )

    val mixed = FastReloadGate(
      false,
      listOf("demo.Seed", "demo.Bail()"),
      notCovered = listOf("demo.Bail()"),
      notComposable = listOf("demo.Seed"),
    )
    assertEquals(
      // The head is the plain sentence; the tail counts the mix (see FastGateRefusalMixTest).
      "edit not instant-reloadable yet: [demo.Seed, demo.Bail()] " +
        "(mixed: 1 not a composable body, 1 not expressible by the producer)",
      fastGateRefusalReason(mixed),
    )
  }

  /**
   * [isFunctionDeclKey] is the whole discriminator, so it is pinned directly rather than only through the
   * sentences above. The declKey contract is `"<fqName>(<paramTypes>)"`; a bare fq-name is a property.
   */
  @Test(timeout = 5_000)
  fun `a function declKey is told from a property fq-name by the key contract`() {
    assertTrue(isFunctionDeclKey("demo.Home()"))
    assertTrue(isFunctionDeclKey("demo.Bail(kotlin.Boolean)"))
    assertTrue(isFunctionDeclKey("a.b.C.member(kotlin.Int,kotlin.String)"))
    assertFalse(isFunctionDeclKey("demo.Seed"))
    assertFalse(isFunctionDeclKey("com.example.app.ui.theme.LocalAppTheme"))
    assertFalse("a truncated key must not read as a function", isFunctionDeclKey("demo.Home("))
  }

  @Test(timeout = 10_000)
  fun `gate (iv) an ADDED composable is NotApplicable (device EXIT not yet registered)`() {
    val baseline = baselineOf(mapOf("demo.Home()" to "h1"))
    val manifest = v2Manifest(
      listOf(
        Triple("demo.Home()", "h1", true),
        Triple("demo.NewScreen()", "n1", true), // brand-new key: added, even though covered
      ),
    )
    val result = gateBlocked(manifest, baseline)
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
    assertTrue(
      (result as OpStreamPushResult.NotApplicable).reason,
      result.reason.contains("no reloadable site for this declaration"),
    )
  }

  @Test(timeout = 10_000)
  fun `gate (v) a REMOVED declaration is NotApplicable`() {
    val baseline = baselineOf(mapOf("demo.Home()" to "h1", "demo.Gone()" to "g1"))
    val manifest = v2Manifest(
      listOf(Triple("demo.Home()", "h1", true)), // Gone dropped from the manifest ⇒ removed
    )
    val result = gateBlocked(manifest, baseline)
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
    assertTrue(
      (result as OpStreamPushResult.NotApplicable).reason,
      result.reason.contains("no uninstall"),
    )
  }

  @Test(timeout = 15_000)
  fun `gate (vi) a no-op edit (nothing changed) is allowed and reaches Applied`() {
    val baseline = baselineOf(mapOf("demo.Home()" to "h1"))
    val manifest = v2Manifest(
      listOf(Triple("demo.Home()", "h1", true)), // identical fp ⇒ not modified
    )
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(manifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      // A no-op edit is already live by definition: Applied with zero streams and no socket round-trip (the
      // changed-only push carries nothing).
      assertEquals(
        OpStreamPushResult.Applied(installedCount = 0, port = server.port, pushedCount = 0),
        result,
      )
    }
  }

  @Test(timeout = 15_000)
  fun `a resident save rides the delta where the gate would push, and one that moved nothing does not`() {
    // The (i) edit: covered, adapted, allowed. A resident save must not push the unit's op-streams.
    val baseline = baselineOf(mapOf("demo.Home()" to "old"))
    writeAdapterSubjects("demo.Home()")
    val moved = pushOpStreamReloadOverSocket(
      documents = documentsWithPort(deadPort()), // never reached: a resident save does not push
      manifestFile = manifestFile(v2Manifest(listOf(Triple("demo.Home()", "new", true)))),
      buildId = "b",
      pluginVersion = "v",
      baselineFile = baseline,
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
      residentDeltaOnly = true,
    )
    assertTrue("$moved", moved is OpStreamPushResult.NotApplicable)
    moved as OpStreamPushResult.NotApplicable
    assertEquals("a resident save rides the reload delta", moved.reason)
    assertTrue("the delta candidate is born here, as for a refused gate", moved.deltaCandidate != null)
    assertTrue("and a delta that does not apply hands it back to the instant reload", moved.instantAllowed)
    // A gate that refused the edit is no instant reload's either: its delta missing sends it to the full reload.
    val refused = pushOpStreamReloadOverSocket(
      documents = documentsInContainer("refused", deadPort()),
      manifestFile = manifestFile(v2Manifest(listOf(Triple("demo.Home()", "new", true)))),
      buildId = "b",
      pluginVersion = "v",
      baselineFile = File(tmp.root, "no-baseline.json"),
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
      residentDeltaOnly = true,
    )
    assertTrue("$refused", refused is OpStreamPushResult.NotApplicable && refused.deltaCandidate != null)
    assertFalse("$refused", (refused as OpStreamPushResult.NotApplicable).instantAllowed)
    // The (vi) no-op: nothing moved, so the ordinary path settles it without a push.
    val unchanged = baselineOf(mapOf("demo.Home()" to "h1"))
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        // A second `Documents` in this test's folder, so under a container of its own.
        documents = documentsInContainer("second", server.port),
        manifestFile = manifestFile(v2Manifest(listOf(Triple("demo.Home()", "h1", true)))),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = unchanged,
        residentDeltaOnly = true,
      )
      assertEquals(OpStreamPushResult.Applied(installedCount = 0, port = server.port, pushedCount = 0), result)
    }
  }

  @Test(timeout = 15_000)
  fun `a resident save pushes instantly only when every id its streams name is one the installed app registered`() {
    // The (i) edit again, now with the installed build's registered ids: its unit's stream goes out.
    writeAdapterSubjects("demo.Home()")
    val homeKey = declKeyToFunKey("demo.Home()")
    val calling777 = v2Manifest(listOf(Triple("demo.Home()", "new", true)), ops = "[14, 777, 0]")
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val pushed = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(calling777),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baselineOf(mapOf("demo.Home()" to "old")),
        residentDeltaOnly = true,
        residentInstantIds = setOf(777),
      )
      assertTrue("$pushed", pushed is OpStreamPushResult.Applied)
      assertEquals(setOf(homeKey), server.received.get()?.streams?.keys)
      assertFalse(iosResidentInstantMissed(pushed))
    }
    // An id the installed app never registered is refused before anything is sent, with no delta candidate: the
    // caller asks again without the instant push, and that answer is the delta's.
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val documents = documentsInContainer("unregistered", server.port)
      // The live registry sidecar beside the manifest, which the diagnostic audit reads: it lacks 777 too.
      File(tmp.root, EXIT_REGISTRY_IDS_FILE_NAME).writeText("""{"exit": [5]}""")
      val notes = mutableListOf<String>()
      var tried = false
      val refused = pushOpStreamReloadOverSocket(
        documents = documents,
        manifestFile = manifestFile(calling777),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baselineOf(mapOf("demo.Home()" to "old")),
        note = { notes += it },
        residentDeltaOnly = true,
        residentInstantIds = setOf(778),
        residentInstantTried = { tried = true },
      )
      assertTrue("the edit went past the gate on the instant push's account", tried)
      assertFalse(
        "a callee added since the install is no producer/registrar divergence, so no parity warning: $notes",
        notes.any { "PARITY BROKEN" in it },
      )
      assertTrue("$refused", refused is OpStreamPushResult.NotApplicable)
      refused as OpStreamPushResult.NotApplicable
      assertTrue(refused.reason, refused.reason.contains("1 id(s) the installed app did not register (777)"))
      assertEquals(null, refused.deltaCandidate)
      assertTrue(iosResidentInstantMissed(refused))
      assertEquals("nothing reached the device", null, server.received.get())
      val delta = pushOpStreamReloadOverSocket(
        documents = documents,
        manifestFile = manifestFile(calling777),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baselineOf(mapOf("demo.Home()" to "old")),
        residentDeltaOnly = true,
      )
      assertTrue("$delta", delta is OpStreamPushResult.NotApplicable && delta.deltaCandidate != null)
      assertFalse(iosResidentInstantMissed(delta))
      assertEquals("nothing reached the device", null, server.received.get())
    }
    // A stream the id walk cannot read is unchecked, not verified, so it is refused too.
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val unreadable = pushOpStreamReloadOverSocket(
        documents = documentsInContainer("unreadable", server.port),
        manifestFile = manifestFile(v2Manifest(listOf(Triple("demo.Home()", "new", true)))),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baselineOf(mapOf("demo.Home()" to "old")),
        residentDeltaOnly = true,
        residentInstantIds = setOf(777),
      )
      assertTrue("$unreadable", unreadable is OpStreamPushResult.NotApplicable)
      unreadable as OpStreamPushResult.NotApplicable
      assertTrue(unreadable.reason, unreadable.reason.contains("1 stream(s) whose ids could not be read"))
      assertEquals(null, server.received.get())
    }
    // A save that moved nothing never tries the instant push, so nothing it returns is asked again.
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      var tried = false
      val unchanged = pushOpStreamReloadOverSocket(
        documents = documentsInContainer("unchanged", server.port),
        manifestFile = manifestFile(v2Manifest(listOf(Triple("demo.Home()", "h1", true)), ops = "[14, 777, 0]")),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baselineOf(mapOf("demo.Home()" to "h1")),
        residentDeltaOnly = true,
        residentInstantIds = setOf(777),
        residentInstantTried = { tried = true },
      )
      assertEquals(OpStreamPushResult.Applied(installedCount = 0, port = server.port, pushedCount = 0), unchanged)
      assertFalse(tried)
    }
  }

  @Test(timeout = 15_000)
  fun `a resident save that adds a private composable its caller expands pushes instantly, and not with the switch off`() {
    // Home moved and now calls the new private Badge, which its stream expands: no id of Badge's in it.
    writeAdapterSubjects("demo.Home()")
    val homeKey = declKeyToFunKey("demo.Home()")
    val manifest = v2Manifest(
      listOf(Triple("demo.Home()", "new", true), Triple("demo.Badge()", "b", false)),
      ops = "[14, 777, 0]",
      callers = mapOf("demo.Badge()" to listOf("demo.Home()")),
    )
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val notes = mutableListOf<String>()
      val pushed = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(manifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baselineOf(mapOf("demo.Home()" to "old")),
        note = { notes += it },
        residentDeltaOnly = true,
        residentInstantIds = setOf(777),
        addedPrivate = true,
      )
      assertTrue("$pushed", pushed is OpStreamPushResult.Applied)
      assertEquals("only the caller's stream is carried", setOf(homeKey), server.received.get()?.streams?.keys)
      assertTrue("the admission is named: $notes", notes.any { "[demo.Badge()] is a private declaration this save added" in it })
    }
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val notes = mutableListOf<String>()
      val off = pushOpStreamReloadOverSocket(
        documents = documentsInContainer("added-private-off", server.port),
        manifestFile = manifestFile(manifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baselineOf(mapOf("demo.Home()" to "old")),
        note = { notes += it },
        residentDeltaOnly = true,
        residentInstantIds = setOf(777),
        addedPrivate = false,
      )
      assertTrue("$off", off is OpStreamPushResult.NotApplicable)
      off as OpStreamPushResult.NotApplicable
      assertEquals("the gate refused on the addition, so the delta carries it", listOf("demo.Badge()"), off.deltaCandidate?.added)
      assertEquals(null, server.received.get())
      assertTrue("the refusal is named: $notes", notes.any { "instant push is refused by the gate on [demo.Badge()]" in it })
    }
    // Admitted, but another edit keeps the push back: the refusal names that edit, and no line claims the push went ahead.
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val notes = mutableListOf<String>()
      val held = pushOpStreamReloadOverSocket(
        documents = documentsInContainer("added-private-held", server.port),
        manifestFile = manifestFile(
          v2Manifest(
            listOf(Triple("demo.Home()", "new", true), Triple("demo.Badge()", "b", false), Triple("demo.Card()", "c2", false)),
            ops = "[14, 777, 0]",
            callers = mapOf("demo.Badge()" to listOf("demo.Home()")),
          ),
        ),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baselineOf(mapOf("demo.Home()" to "old", "demo.Card()" to "c1")),
        note = { notes += it },
        residentDeltaOnly = true,
        residentInstantIds = setOf(777),
        addedPrivate = true,
      )
      assertTrue("$held", held is OpStreamPushResult.NotApplicable && held.deltaCandidate != null)
      assertTrue("the refusal names the uncovered edit: $notes", notes.any { "instant push is refused by the gate on [demo.Card()]" in it })
      assertFalse("no admission line beside a refusal: $notes", notes.any { "private declaration" in it })
      assertEquals(null, server.received.get())
    }
    // Without the installed ids (the instant push is off) nothing holds the push to them, so nothing is admitted.
    val noIds = pushOpStreamReloadOverSocket(
      documents = documentsInContainer("added-private-no-ids", deadPort()),
      manifestFile = manifestFile(manifest),
      buildId = "b",
      pluginVersion = "v",
      baselineFile = baselineOf(mapOf("demo.Home()" to "old")),
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
      residentDeltaOnly = true,
      addedPrivate = true,
    )
    assertTrue("$noIds", noIds is OpStreamPushResult.NotApplicable && noIds.deltaCandidate?.added == listOf("demo.Badge()"))
    // …and a delta that then fails goes to the full reload, not to an instant leg that would name Badge by an id.
    assertFalse("$noIds", (noIds as OpStreamPushResult.NotApplicable).instantAllowed)
  }

  @Test(timeout = 15_000)
  fun `an instant push names the source file of every body the app installed`() {
    // Two covered declarations of two files moved; the IDE must learn both, not only the saved file.
    writeAdapterSubjects("demo.Home()", "demo.Card()")
    val manifest = v2Manifest(
      listOf(Triple("demo.Home()", "new", true), Triple("demo.Card()", "new", true)),
      sources = mapOf("demo.Home()" to "/p/Home.kt", "demo.Card()" to "/p/Card.kt"),
    )
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 2)).use { server ->
      server.start()
      val pushed = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(manifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baselineOf(mapOf("demo.Home()" to "old", "demo.Card()" to "old")),
      )
      assertTrue("$pushed", pushed is OpStreamPushResult.Applied)
      assertEquals(listOf("/p/Card.kt", "/p/Home.kt"), (pushed as OpStreamPushResult.Applied).installedSources)
    }
  }

  @Test
  fun `the installed sources leave out what the app declined, however it was named`() {
    val decls = listOf(
      ReloadableDecl("demo.A()", "f", true, source = "/p/A.kt"),
      ReloadableDecl("demo.B()", "f", true, source = "/p/B.kt"),
      ReloadableDecl("demo.C()", "f", true, source = "/p/A.kt"),
      ReloadableDecl("demo.D()", "f", true, source = "/p/D.kt"),
      ReloadableDecl("demo.E()", "f", true),
    )
    val funKeys = decls.map { declKeyToFunKey(it.key) }
    assertEquals(
      "A and C share a file, B is declined by name, D by its funKey, E has no source",
      listOf("/p/A.kt"),
      installedSourcesOf(funKeys, listOf("demo.B()", "funKey=${declKeyToFunKey("demo.D()")}"), decls),
    )
    assertEquals("hotswan-ios-interpreted: ", IOS_INTERPRETED_SOURCE_HEAD)
    val applied = OpStreamPushResult.Applied(installedCount = 2, port = 1, installedSources = listOf("/p/A.kt", "/p/B.kt"))
    assertEquals(listOf("hotswan-ios-interpreted: /p/A.kt", "hotswan-ios-interpreted: /p/B.kt"), iosInterpretedSourceLines(applied))
    assertEquals("an uninstall installs nothing", emptyList<String>(), iosInterpretedSourceLines(applied.copy(settledByUninstall = true)))
  }

  @Test
  fun `the literal state names every installed stream's file by offsets, and an old row silences it`() {
    val a1 = ReloadableDecl(
      "demo.A1()",
      "f",
      true,
      source = "/p/A.kt",
      blindLiterals = listOf("A.kt:40"),
      literalReads = listOf("A.kt:10", "A.kt:20"),
      literalOwn = listOf("A.kt:10"),
      literalForeign = listOf("/p/theme/Theme.kt", "/p/other/A.kt"),
    )
    val a2 = ReloadableDecl(
      "demo.A2()",
      "f",
      true,
      source = "/p/A.kt",
      blindLiterals = emptyList(),
      literalReads = listOf("A.kt:30"),
      literalOwn = listOf("A.kt:30"),
      literalForeign = listOf("/p/theme/Theme.kt"),
    )
    val b = ReloadableDecl(
      "demo.B()",
      "f",
      true,
      source = "/p/B.kt",
      blindLiterals = emptyList(),
      literalReads = emptyList(),
      literalOwn = emptyList(),
      literalForeign = emptyList(),
    )
    val notInstalled = ReloadableDecl(
      "demo.C()",
      "f",
      true,
      source = "/p/C.kt",
      blindLiterals = listOf("C.kt:1"),
      literalReads = emptyList(),
      literalOwn = emptyList(),
      literalForeign = emptyList(),
    )
    val expected = listOf(
      "hotswan-ios-literal-state: 2",
      // Another file by path, the same-named /p/other/A.kt included: a name would read it as this file.
      "hotswan-ios-literal-home: h1\t/p/A.kt\t10,20,30\t10,30\t40\t/p/other/A.kt\t/p/theme/Theme.kt",
      "hotswan-ios-literal-home: -\t/p/B.kt\t\t\t",
    )
    assertEquals(expected, iosLiteralStateLines(listOf(a1, a2, b), mapOf("/p/A.kt" to "h1")))
    assertEquals(
      "a row from a compile without literal reads cannot say what its stream reads",
      null,
      iosLiteralStateLines(listOf(a1, ReloadableDecl("demo.Old()", "f", true, source = "/p/A.kt")), emptyMap()),
    )

    // The state covers the rows the push carried and the ones the session record withheld, and nothing else.
    val keysDir = tmp.newFolder("literal-keys")
    File(keysDir, "A.kt-1.keys").writeText("# HotSwan v2 literal key manifest\nversion: 1\nsource: /p/A.kt\nsourceHash: h1\ncount: 0\n")
    val decls = listOf(a1, a2, b, notInstalled)
    val pushed = listOf(a1, b).map { declKeyToFunKey(it.key) }
    assertEquals(expected, iosLiteralStateOf(pushed, emptyList(), decls, setOf("demo.A2()"), listOf(keysDir)))
    assertEquals(
      "a refused row leaves the IDE on its whole-file rule",
      emptyList<String>(),
      iosLiteralStateOf(pushed, listOf("demo.B()"), decls, setOf("demo.A2()"), listOf(keysDir)),
    )
    assertEquals(
      "so does a pushed stream no row describes: it must never read as nothing installed",
      emptyList<String>(),
      iosLiteralStateOf(pushed + 424242, emptyList(), decls, setOf("demo.A2()"), listOf(keysDir)),
    )

    val applied = OpStreamPushResult.Applied(installedCount = 2, port = 1, installedSources = listOf("/p/A.kt", "/p/B.kt"), literalState = expected)
    assertEquals(
      listOf("hotswan-ios-interpreted: /p/A.kt", "hotswan-ios-interpreted: /p/B.kt") + expected,
      iosInterpretedSourceLines(applied),
    )
    assertEquals("an uninstall names nothing", emptyList<String>(), iosInterpretedSourceLines(applied.copy(settledByUninstall = true)))
  }

  @Test
  fun `a row's literal lists are read, and a malformed one reads as unknown`() {
    val manifest = """
      {"reloadableDecls": [
        {"key": "demo.A()", "fp": "1", "covered": true, "blindLiterals": ["A.kt:40"], "literalReads": ["A.kt:10"], "literalOwn": ["A.kt:10"], "literalForeign": ["/p/T.kt"]},
        {"key": "demo.B()", "fp": "2", "covered": true, "blindLiterals": [], "literalReads": [], "literalOwn": []},
        {"key": "demo.C()", "fp": "3", "covered": true},
        {"key": "demo.D()", "fp": "4", "covered": true, "blindLiterals": ["D.kt:1", 5], "literalReads": [7], "literalOwn": ["D.kt:2"]}
      ]}
    """.trimIndent()
    val rows = parseReloadableDecls(manifest).associateBy { it.key }
    assertEquals(listOf("A.kt:40"), rows.getValue("demo.A()").blindLiterals)
    assertEquals(listOf("A.kt:10"), rows.getValue("demo.A()").literalReads)
    assertEquals(listOf("A.kt:10"), rows.getValue("demo.A()").literalOwn)
    assertEquals(listOf("/p/T.kt"), rows.getValue("demo.A()").literalForeign)
    assertEquals("absent: unknown", null, rows.getValue("demo.B()").literalForeign)
    assertEquals(emptyList<String>(), rows.getValue("demo.B()").literalReads)
    assertEquals("absent: unknown", null, rows.getValue("demo.C()").literalReads)
    assertEquals("malformed: unknown, never a partial list", null, rows.getValue("demo.D()").blindLiterals)
    assertEquals(null, rows.getValue("demo.D()").literalReads)
  }

  @Test
  fun `the session record withholds a stream only while it reads the same literal keys`() {
    val image = "img"
    val record = IosSessionInstalls(
      imageId = image,
      containerStamp = 5L,
      revertedCount = 0,
      fingerprints = mapOf("demo.A()" to "fpA", "demo.B()" to "fpB"),
      literalReads = mapOf("demo.A()" to iosLiteralReadsDigest(listOf("A.kt:10"))),
    )
    fun live(reads: Map<String, String>) = iosSessionLiveDecls(
      record = record,
      current = mapOf("demo.A()" to "fpA", "demo.B()" to "fpB"),
      liveImageId = image,
      liveContainerStamp = 5L,
      currentLiteralReads = reads,
      health = { IosReloadHealth(containedCount = 0, revertedCount = 0, imageId = image) },
    )
    assertEquals(setOf("demo.A()", "demo.B()"), live(mapOf("demo.A()" to iosLiteralReadsDigest(listOf("A.kt:10")))))
    assertEquals(
      "a line above A moved its key: same fingerprint, re-pushed; B was a delta install and reads no interpreted key",
      setOf("demo.B()"),
      live(mapOf("demo.A()" to iosLiteralReadsDigest(listOf("A.kt:12")))),
    )
  }

  @Test
  fun `the resident instant push reads what the installed build registered, and names why it is off`() {
    val snapshot = tmp.newFolder("installed-sidecars")
    val dep = File(tmp.newFolder("dep", "generated", "hotswan-v2"), "op-stream-manifest.json")
    File(dep.parentFile, EXIT_REGISTRY_IDS_FILE_NAME).writeText("{\"exit\": [5, 6]}")
    val off = iosResidentInstant(enabled = true, installedSidecars = snapshot, dependencyManifests = listOf(dep))
    assertTrue("a snapshot without the ids names it: $off", (off as IosResidentInstant.Off).reason.contains("kept no registry ids"))
    File(snapshot, EXIT_REGISTRY_IDS_FILE_NAME).writeText("{\"exit\": [1], \"fn\": [2]}")
    assertEquals(
      IosResidentInstant.On(setOf(1, 2, 5, 6)),
      iosResidentInstant(enabled = true, installedSidecars = snapshot, dependencyManifests = listOf(dep)),
    )
    val switched = iosResidentInstant(enabled = false, installedSidecars = snapshot, dependencyManifests = listOf(dep))
    assertTrue("$switched", (switched as IosResidentInstant.Off).reason.contains("-PhotswanIosResidentInstant=false"))
    assertTrue(iosResidentInstantMissed(OpStreamPushResult.Failed("x")))
  }

  @Test(timeout = 15_000)
  fun `a resident revert concludes only a save back on its baseline, and never births a delta`() {
    // No unit and no module compile ran, so an edit the gate sees has nothing to push or build.
    writeAdapterSubjects("demo.Home()")
    val moved = pushOpStreamReloadOverSocket(
      documents = documentsWithPort(deadPort()), // never reached: nothing of this save may go out
      manifestFile = manifestFile(v2Manifest(listOf(Triple("demo.Home()", "new", true)))),
      buildId = "b",
      pluginVersion = "v",
      baselineFile = baselineOf(mapOf("demo.Home()" to "old")),
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
      zeroUpdateOnly = true,
    )
    assertTrue("$moved", moved is OpStreamPushResult.NotApplicable)
    moved as OpStreamPushResult.NotApplicable
    assertTrue(moved.reason, moved.reason.contains("baseline differs from the installed build in [demo.Home()]"))
    assertEquals("no delta candidate: there is no unit to build one from", null, moved.deltaCandidate)
    val refused = pushOpStreamReloadOverSocket(
      documents = documentsInContainer("revert-refused", deadPort()),
      manifestFile = manifestFile(v2Manifest(listOf(Triple("demo.Home()", "new", true)))),
      buildId = "b",
      pluginVersion = "v",
      baselineFile = File(tmp.root, "no-baseline.json"),
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
      zeroUpdateOnly = true,
    )
    assertTrue("$refused", refused is OpStreamPushResult.NotApplicable && refused.deltaCandidate == null)
    // Back on the baseline: the ordinary zero-update branch settles it.
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsInContainer("revert-settled", server.port),
        manifestFile = manifestFile(v2Manifest(listOf(Triple("demo.Home()", "h1", true)))),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baselineOf(mapOf("demo.Home()" to "h1")),
        zeroUpdateOnly = true,
      )
      assertEquals(OpStreamPushResult.Applied(installedCount = 0, port = server.port, pushedCount = 0), result)
    }
  }

  @Test(timeout = 10_000)
  fun `gate (vii) an empty baseline (first reload) is NotApplicable so the full copy seeds it`() {
    val absentBaseline = File(tmp.root, "no-baseline.json") // never written ⇒ empty baseline
    val manifest = v2Manifest(
      listOf(Triple("demo.Home()", "h1", true)),
    )
    val result = gateBlocked(manifest, absentBaseline)
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
    assertTrue(
      (result as OpStreamPushResult.NotApplicable).reason,
      result.reason.contains("no reloadable site for this declaration"),
    )
  }

  @Test(timeout = 15_000)
  fun `gate (viii) an un-edited BAILed composable coexists while a covered one is edited is ALLOWED`() {
    // An uncovered decl that did not change must not block a fast reload of a covered composable that did
    // (the gate must not be over-conservative).
    val baseline = baselineOf(mapOf("demo.Home()" to "h1", "demo.Bail(kotlin.Boolean)" to "b1"))
    val manifest = v2Manifest(
      listOf(
        Triple("demo.Home()", "h2", true), // changed + covered + adapter-eligible ⇒ carried
        Triple("demo.Bail(kotlin.Boolean)", "b1", false), // unchanged uncovered ⇒ not offending
      ),
    )
    writeAdapterSubjects("demo.Home()") // Home has a blockFor site; Bail has none (and did not change)
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(manifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      server.awaitDone()
      assertEquals(OpStreamPushResult.Applied(installedCount = 1, port = server.port), result)
    }
  }

  // ─────────────────────────────────────────────────────────────────────────────
  //  The adapter-eligibility gate. `covered=true` (the producer converted the body) does not imply the
  //  adapter made a `HotSwanBlocks.blockFor` site. A composable the producer covers but the adapter bails on
  //  (a `@Composable`-valued default, a foreign capture, arity > 9) has no site, so a socket push installs
  //  the op-stream, the host reports "Applied", and the screen stays stale. The gate intersects `covered`
  //  with the adapter's `op-stream-adapter-subjects.json`; these pin both the silent-stale catch and the
  //  working path.
  // ─────────────────────────────────────────────────────────────────────────────

  @Test(timeout = 10_000)
  fun `gate a covered composable the adapter BAILED on (no blockFor site) is NotApplicable`() {
    // demo.Home() is producer-covered and changed, but no adapter-subjects sidecar is written, so it has no
    // `blockFor` site. A socket push would be a silent no-op, so the gate must refuse the fast path (the warm
    // restart relinks a framework that has the site) and never open the socket.
    val baseline = baselineOf(mapOf("demo.Home()" to "old"))
    val manifest = v2Manifest(
      listOf(Triple("demo.Home()", "new", true)), // covered + changed, but not adapter-eligible
    )
    // deliberately no writeAdapterSubjects(...) ⇒ the adapter made no site for demo.Home()
    val result = gateBlocked(manifest, baseline)
    assertTrue(
      "covered-but-BAILED edit must be NotApplicable (no silent fast path), got $result",
      result is OpStreamPushResult.NotApplicable,
    )
    assertTrue(
      "reason must name the non-reloadable edit AND the ADAPTER half — a covered body with no site is " +
        "the silent-stale bug, so the message has to say the screen would stay stale, got: " +
        "${(result as OpStreamPushResult.NotApplicable).reason}",
      result.reason.contains("no reload adapter site") && result.reason.contains("stale") &&
        result.reason.contains("demo.Home()"),
    )
  }

  @Test(timeout = 5_000)
  fun `fastReloadGate covered but NOT adapter-eligible forces the warm-restart fallback (silent-stale caught)`() {
    // The pure gate decision: a modified covered composable with no blockFor site (empty adapter-eligible
    // set) is offending ⇒ fallback.
    val gate = fastReloadGate(
      current = listOf(ReloadableDecl("demo.Home()", "new", covered = true)),
      baseline = mapOf("demo.Home()" to "old"),
      adapterEligible = emptySet(), // producer covered it; adapter bailed → no reloadable site
    )
    assertFalse("covered ∧ ¬adapter-eligible must NOT be allowed", gate.allowed)
    assertTrue(gate.offending.contains("demo.Home()"))
  }

  @Test(timeout = 5_000)
  fun `fastReloadGate covered AND adapter-eligible keeps the socket fast path (working path preserved)`() {
    // A covered and adapted composable is still allowed onto the socket fast path. The signature is held
    // (same digest on both sides), i.e. a body edit: the only kind a socket push can carry.
    val gate = fastReloadGate(
      current = listOf(ReloadableDecl("demo.Home()", "new", covered = true, sigFp = "S")),
      baseline = mapOf("demo.Home()" to "old"),
      adapterEligible = setOf("demo.Home()"), // the adapter made a blockFor site for it
      baselineSignatures = mapOf("demo.Home()" to "S"),
    )
    assertTrue("covered ∧ adapter-eligible must take the fast path", gate.allowed)
    assertTrue(gate.offending.isEmpty())
    assertEquals(
      "the gate must NAME the edit the push is obliged to land",
      listOf("demo.Home()"),
      gate.changedReloadable,
    )
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // The signature half. `covered ∧ adapterEligible` says the push carries a fresh op-stream, which is the
  // body only: the adapter lifts a value parameter's default initialiser into the compiled shell
  // (`ReloadableAdapterInjector` splices the `$default` branches into the shell before
  // `ComposableLambda.invoke` and drops them from the reloadable body), so no push can change what a
  // default evaluates to.
  //
  // A default-only edit moves `fp` but not the op-stream. Treating it as an ordinary `modified` edit would
  // push a byte-identical body and report `1 update(s)` over an unchanged screen, which is worse than a
  // zero-update reload because the IDE flags the latter. These tests pin the signature check.
  // ─────────────────────────────────────────────────────────────────────────────

  private val padded = "demo.Padded(kotlin.Int)"

  @Test(timeout = 5_000)
  fun `fastReloadGate a SIGNATURE-only move is OFFENDING, never changedReloadable`() {
    // `fp` moved (the signature is inside it) but the op-stream did not: a `pad: Int = 8` → `16` edit.
    // Pushing the body would report a false success; the gate must refuse so the relink applies it.
    val gate = fastReloadGate(
      current = listOf(ReloadableDecl(padded, "F2", covered = true, sigFp = "S2")),
      baseline = mapOf(padded to "F1"),
      adapterEligible = setOf(padded),
      baselineSignatures = mapOf(padded to "S1"),
    )
    assertFalse("a signature-only move must NOT be allowed onto the socket fast path", gate.allowed)
    assertEquals(listOf(padded), gate.offending)
    assertEquals("…and it must be attributed to the signature", listOf(padded), gate.signatureChanged)
    assertTrue(
      "the push must be obliged to land NOTHING — it cannot carry this edit",
      gate.changedReloadable.isEmpty(),
    )
  }

  @Test(timeout = 5_000)
  fun `fastReloadGate a BODY-only move with the signature HELD still takes the fast path`() {
    // Control: the gate must not refuse everything; the body-edit path must survive.
    val gate = fastReloadGate(
      current = listOf(ReloadableDecl(padded, "F2", covered = true, sigFp = "S1")),
      baseline = mapOf(padded to "F1"),
      adapterEligible = setOf(padded),
      baselineSignatures = mapOf(padded to "S1"), // unchanged signature ⇒ the change is all body
    )
    assertTrue("a body edit must still be instant", gate.allowed)
    assertEquals(listOf(padded), gate.changedReloadable)
    assertTrue(gate.offending.isEmpty())
    assertTrue(gate.signatureChanged.isEmpty())
  }

  @Test(timeout = 5_000)
  fun `fastReloadGate BOTH halves moving is OFFENDING - the un-pushable half decides`() {
    // A body edit and a default edit in one save. The socket could deliver only half of it, which must never
    // be reported as success; the relink delivers both.
    val gate = fastReloadGate(
      current = listOf(ReloadableDecl(padded, "F2", covered = true, sigFp = "S2")),
      baseline = mapOf(padded to "F1"),
      adapterEligible = setOf(padded),
      baselineSignatures = mapOf(padded to "S1"),
    )
    assertFalse("a mixed edit must fall back — a partial application is not a success", gate.allowed)
    assertEquals(listOf(padded), gate.signatureChanged)
    assertTrue(gate.changedReloadable.isEmpty())
  }

  @Test(timeout = 5_000)
  fun `fastReloadGate an ABSENT baseline signature is UNKNOWN, and unknown is OFFENDING`() {
    // A shard without signature rows must not read as "the signature held". It reads as "cannot prove the
    // socket can carry this": one full reload, which re-seeds the shard with signatures and restores the
    // fast path.
    val gate = fastReloadGate(
      current = listOf(ReloadableDecl(padded, "F2", covered = true, sigFp = "S1")),
      baseline = mapOf(padded to "F1"),
      adapterEligible = setOf(padded),
      baselineSignatures = emptyMap(),
    )
    assertFalse("an unknown prior signature must not be assumed unchanged", gate.allowed)
    assertEquals(listOf(padded), gate.offending)
    assertTrue(
      "…but it is not EVIDENCE of a signature change, so it keeps the generic wording",
      gate.signatureChanged.isEmpty(),
    )
  }

  @Test(timeout = 5_000)
  fun `fastReloadGate an ABSENT current signature (pre-v4 manifest) is UNKNOWN, and unknown is OFFENDING`() {
    // The mirror case: a manifest without the `sigFp` field. Its `fp` already spans the signature, so the
    // move proves something changed and nothing on hand says which half.
    val gate = fastReloadGate(
      current = listOf(ReloadableDecl(padded, "F2", covered = true, sigFp = null)),
      baseline = mapOf(padded to "F1"),
      adapterEligible = setOf(padded),
      baselineSignatures = mapOf(padded to "S1"),
    )
    assertFalse("a manifest that cannot say what its signature is must not be trusted to have held it", gate.allowed)
    assertTrue(gate.changedReloadable.isEmpty())
    assertTrue(gate.signatureChanged.isEmpty())
  }

  @Test(timeout = 5_000)
  fun `fastReloadGate an UNCHANGED declaration never reaches the signature question`() {
    // The no-op reload must stay a no-op: nothing modified ⇒ nothing to classify ⇒ still allowed, even with
    // no signature evidence. Otherwise the "unknown ⇒ offending" rule would turn every comment edit and every
    // re-run into a warm restart.
    val gate = fastReloadGate(
      current = listOf(ReloadableDecl(padded, "F1", covered = true, sigFp = null)),
      baseline = mapOf(padded to "F1"),
      adapterEligible = setOf(padded),
      baselineSignatures = emptyMap(),
    )
    assertTrue("an unchanged fp must not be dragged into a fallback", gate.allowed)
    assertTrue(gate.changedReloadable.isEmpty())
  }

  @Test(timeout = 5_000)
  fun `fastGateRefusalReason names the signature change, and leaves every other refusal verbatim`() {
    val signature = FastReloadGate(false, listOf(padded), emptyList(), listOf(padded))
    assertTrue(
      "the reason must say a full reload is what applies this edit, and NAME it: ${fastGateRefusalReason(signature)}",
      fastGateRefusalReason(signature).contains("signature/default change needs a full reload") &&
        fastGateRefusalReason(signature).contains(padded),
    )
    // A mixed refusal keeps the plain sentence as its head and counts its mix; a plain one is byte-for-byte.
    val mixed = FastReloadGate(false, listOf(padded, "demo.helper()"), emptyList(), listOf(padded))
    assertEquals(
      "edit not instant-reloadable yet: [$padded, demo.helper()] (mixed: 1 signature changed)",
      fastGateRefusalReason(mixed),
    )
    assertEquals(
      "edit not instant-reloadable yet: [demo.helper()]",
      fastGateRefusalReason(FastReloadGate(false, listOf("demo.helper()"))),
    )
  }

  @Test(timeout = 5_000)
  fun `splitBaselineShard separates the signature rows so they can never read as removed declarations`() {
    val (fps, sigs) = splitBaselineShard(
      linkedMapOf(padded to "F1", "${BASELINE_SIGNATURE_KEY_PREFIX}$padded" to "S1"),
    )
    assertEquals(mapOf(padded to "F1"), fps)
    assertEquals(mapOf(padded to "S1"), sigs)
    // Left in the fingerprint map, `@sig:` rows are keys no manifest can contain ⇒ a permanent `removed` ⇒
    // the fast path would be unreachable forever. This guards against that.
    val gate = fastReloadGate(
      current = listOf(ReloadableDecl(padded, "F1", covered = true, sigFp = "S1")),
      baseline = fps,
      adapterEligible = setOf(padded),
      baselineSignatures = sigs,
    )
    assertTrue("a split shard must leave the gate with a clean view", gate.allowed)
  }

  @Test(timeout = 5_000)
  fun `baselineShardRows records a covered declaration's signature and leaves a pre-v4 manifest untouched`() {
    assertEquals(
      linkedMapOf(padded to "F1", "demo.helper()" to "H1", "${BASELINE_SIGNATURE_KEY_PREFIX}$padded" to "S1"),
      baselineShardRows(
        listOf(
          ReloadableDecl(padded, "F1", covered = true, sigFp = "S1"),
          ReloadableDecl("demo.helper()", "H1", covered = false),
        ),
      ),
    )
    assertEquals(
      "a manifest with no sigFp anywhere must promote the exact pre-v4 row set",
      mapOf(padded to "F1"),
      baselineShardRows(listOf(ReloadableDecl(padded, "F1", covered = true))),
    )
  }

  @Test(timeout = 15_000)
  fun `a default-only edit is REFUSED BY NAME through the real push entry, and never reaches the socket`() {
    // End to end through `pushOpStreamReloadOverSocket`: the composable is covered, adapter-eligible and
    // changed, but the manifest's signature digest moved while the baseline's did not (a default edit), so
    // the push must not happen. The server is live on purpose: against a dead port a wrongful push would only
    // surface as "unreachable", which is indistinguishable from benign misses.
    val manifest = moduleManifest("ui", v2Manifest(listOf(Triple(padded, "F2", true))))
      .withAdapterSubjects(padded)
      .withBaselineShard(mapOf(padded to "F1"), signatures = mapOf(padded to "moved-signature"))
      .withContainerRecords("SIM-A" to "CONTAINER-A")
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsInContainer("CONTAINER-A", server.port),
        manifestFile = manifest,
        buildId = "b",
        pluginVersion = "v",
        baselineFile = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME),
        udid = "SIM-A",
      )
      assertTrue(
        "a default-only edit must NOT be reported Applied — the push carries the BODY, and the default " +
          "lives in the compiled shell, so `Applied` here is a green over a screen that did not move. " +
          "Got $result",
        result is OpStreamPushResult.NotApplicable,
      )
      assertTrue(
        "…and the refusal must NAME the declaration, got: ${(result as OpStreamPushResult.NotApplicable).reason}",
        result.reason.contains(padded),
      )
      assertTrue(
        "…and say the full reload is the remedy, got: ${result.reason}",
        result.reason.contains("full reload"),
      )
      // The decisive assertion: the wire was never touched. A refusal that still pushed would leave the
      // device holding a stream the host then disowned.
      assertNull("nothing may be pushed for an edit the socket cannot carry", server.received.get())
    }
  }

  @Test(timeout = 15_000)
  fun `the CONTROL - a body edit with the signature held still pushes over the socket`() {
    // The same shape, one difference: the signature did not move, so this must still reach the wire and come
    // back Applied.
    val manifest = moduleManifest("ui-body", v2Manifest(listOf(Triple(padded, "F2", true))))
      .withAdapterSubjects(padded)
      .withBaselineShard(mapOf(padded to "F1")) // signatures default to unmoved
      .withContainerRecords("SIM-A" to "CONTAINER-A")
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsInContainer("CONTAINER-A", server.port),
        manifestFile = manifest,
        buildId = "b",
        pluginVersion = "v",
        baselineFile = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME),
        udid = "SIM-A",
      )
      server.awaitDone()
      assertEquals(
        "a body edit must still take the socket fast path",
        OpStreamPushResult.Applied(installedCount = 1, port = server.port),
        result,
      )
    }
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // The rejected-key back-channel: the device refuses part of the push and the host must stop calling it a
  // success. `HotSwanBlocks.install` returns false for a stream whose op ids its registries lack; the reply
  // names those funKeys and the host holds them against the gate's changed-and-reloadable declarations.
  // The loopback [FakeReloadServer] plays the device, including the version-skew case
  // (`rejectedFunKeys = null`, an installed app whose runtime predates the back-channel).
  // ─────────────────────────────────────────────────────────────────────────────

  @Test(timeout = 5_000)
  fun `verifyPushLanded accepts when every pushed stream installed`() {
    assertEquals(
      null,
      verifyPushLanded(3, 3, rejectedFunKeys = emptyList(), requiredFunKeys = setOf(1), nameOf = { null }),
    )
  }

  @Test(timeout = 5_000)
  fun `verifyPushLanded accepts a rejection of a composable the edit did not touch`() {
    // Not over-conservative: a refused composable the edit did not touch must not fail the fast path. It still
    // renders its correct baseline, and failing on it would disable the fast path for the whole app on a
    // device that can never install it.
    assertEquals(
      null,
      verifyPushLanded(
        installedCount = 2,
        pushedCount = 3,
        rejectedFunKeys = listOf(999),
        requiredFunKeys = setOf(101),
        nameOf = { null },
      ),
    )
  }

  @Test(timeout = 5_000)
  fun `verifyPushLanded rejects when the device refused the edited composable`() {
    val reason = verifyPushLanded(
      installedCount = 2,
      pushedCount = 3,
      rejectedFunKeys = listOf(101),
      requiredFunKeys = setOf(101),
      nameOf = { if (it == 101) "demo.Home()" else null },
    )
    assertTrue("must reject, got null", reason != null)
    assertTrue("must NAME the edit, got: $reason", reason!!.contains("demo.Home()"))
  }

  // A silently truncated name list makes a truthful refusal read as a wrong one: the names are sorted, so a
  // developer whose own composable sorts past the cap sees only declarations they never touched. The
  // message must say how many it did not name.
  @Test(timeout = 5_000)
  fun `verifyPushLanded says how many rejections it did NOT name`() {
    val keys = (1..(NAMED_REJECTION_LIMIT + 12)).toList()
    val reason = verifyPushLanded(
      installedCount = 0,
      pushedCount = keys.size,
      rejectedFunKeys = keys,
      requiredFunKeys = keys.toSet(),
      nameOf = { "demo.C%02d()".format(it) },
    )
    assertTrue("must reject, got null", reason != null)
    assertTrue(
      "must disclose the truncation, got: $reason",
      reason!!.contains("(+12 more)"),
    )
    assertTrue("must still name the first ones, got: $reason", reason.contains("demo.C01()"))
  }

  @Test(timeout = 5_000)
  fun `verifyPushLanded does not add a truncation note when nothing was truncated`() {
    val keys = (1..NAMED_REJECTION_LIMIT).toList()
    val reason = verifyPushLanded(
      installedCount = 0,
      pushedCount = keys.size,
      rejectedFunKeys = keys,
      requiredFunKeys = keys.toSet(),
      nameOf = { "demo.C%02d()".format(it) },
    )
    assertTrue("must reject, got null", reason != null)
    assertTrue("must NOT claim a truncation, got: $reason", !reason!!.contains("more)"))
  }

  @Test(timeout = 5_000)
  fun `verifyPushLanded rejects a partial install from a device that cannot name its rejections (skew)`() {
    val reason = verifyPushLanded(
      installedCount = 2,
      pushedCount = 3,
      rejectedFunKeys = null, // an app whose runtime predates the back-channel
      requiredFunKeys = setOf(101),
      nameOf = { if (it == 101) "demo.Home()" else null },
    )
    assertTrue("an unknowable partial install must not be reported as success", reason != null)
    assertTrue("must say WHY it cannot decide, got: $reason", reason!!.contains("older HotSwan runtime"))
  }

  // ── The shortfall is the ground truth; the trailer only explains it. ─────────────────────────────────
  // `installedCount < pushedCount` is derived from what the device did; the rejected-key list is what it
  // chose to say. Trusting the list when it does not account for the whole shortfall lets a device hide the
  // refusal that matters (for example an older installed binary refusing newer op ids en masse).

  @Test(timeout = 5_000)
  fun `verifyPushLanded rejects a shortfall the trailer does not fully account for`() {
    // 4 pushed, 1 installed ⇒ three streams went missing, but the device named only one; the other two are
    // unaccounted for and either could be the edit.
    val reason = verifyPushLanded(
      installedCount = 1,
      pushedCount = 4,
      rejectedFunKeys = listOf(999),
      requiredFunKeys = setOf(101),
      nameOf = { if (it == 101) "demo.Home()" else null },
    )
    assertTrue("an unexplained shortfall must not read as success", reason != null)
    assertTrue("must NAME the edit at risk, got: $reason", reason!!.contains("demo.Home()"))
    assertTrue("must say how many are unaccounted for, got: $reason", reason.contains("unaccounted for"))
  }

  @Test(timeout = 5_000)
  fun `verifyPushLanded rejects a device that installs fewer while reporting NO rejections`() {
    // The literal "installedCount < streams.size must itself count as a miss" case: an empty trailer is a
    // claim of "I refused nothing" that the install count contradicts.
    val reason = verifyPushLanded(
      installedCount = 0,
      pushedCount = 2,
      rejectedFunKeys = emptyList(),
      requiredFunKeys = setOf(101),
      nameOf = { if (it == 101) "demo.Home()" else null },
    )
    assertTrue("a self-contradicting reply must not read as success", reason != null)
    assertTrue("must NAME the edit at risk, got: $reason", reason!!.contains("demo.Home()"))
  }

  @Test(timeout = 5_000)
  fun `verifyPushLanded does not let a duplicated funKey excuse a second missing stream`() {
    // Two streams missing, the same funKey named twice: that is one explanation, not two.
    val reason = verifyPushLanded(
      installedCount = 1,
      pushedCount = 3,
      rejectedFunKeys = listOf(999, 999),
      requiredFunKeys = setOf(101),
      nameOf = { if (it == 101) "demo.Home()" else null },
    )
    assertTrue("a duplicated rejection cannot account for two misses", reason != null)
  }

  @Test(timeout = 5_000)
  fun `verifyPushLanded accepts a skewed partial install when the reload had no obligation`() {
    // Nothing changed among the reloadable declarations (a re-run with no edit), so a partial install cannot
    // be hiding anything and the old-device fast path survives the common case.
    assertEquals(
      null,
      verifyPushLanded(1, 3, rejectedFunKeys = null, requiredFunKeys = emptySet(), nameOf = { null }),
    )
  }

  @Test(timeout = 15_000)
  fun `device rejecting the EDITED composable is Failed, not a reported success`() {
    // `demo.Home()` was edited, the push carries it and the device refuses it: the push must fall back so the
    // warm restart applies it, not report `reloaded … via socket`.
    val baseline = baselineOf(mapOf("demo.Home()" to "old"))
    val manifest = v2Manifest(listOf(Triple("demo.Home()", "new", true)))
    writeAdapterSubjects("demo.Home()")
    val rejected = Messages.OpStreamReloadResponse.Ok(
      installedCount = 0,
      rejectedFunKeys = listOf(declKeyToFunKey("demo.Home()")),
    )
    FakeReloadServer(rejected).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(manifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      server.awaitDone()
      assertTrue("a refused edit must NOT be Applied, got $result", result is OpStreamPushResult.Failed)
      assertTrue(
        "the reason must name the composable, got: ${(result as OpStreamPushResult.Failed).reason}",
        result.reason.contains("demo.Home()"),
      )
      // ...and the routing is the honest one on both legs: the full task copies the framework, the link-free
      // fast task signals "fast-path unavailable" so the IDE runs phase 2.
      assertEquals(FastDecision.COPY, fastPathDecision(result, fastPathOnly = false))
      assertEquals(FastDecision.FALLBACK, fastPathDecision(result, fastPathOnly = true))
    }
  }

  @Test(timeout = 15_000)
  fun `device rejecting an UNEDITED composable still Applies and reports it`() {
    // A composable the device can never install coexists with an edit it can. The reload is genuinely live,
    // so it stays Applied, but the permanent hole is surfaced, not swallowed.
    val baseline = baselineOf(mapOf("demo.Home()" to "old", "demo.Broken()" to "same"))
    val manifest = v2Manifest(
      listOf(
        Triple("demo.Home()", "new", true), // edited ⇒ the push must land this one
        Triple("demo.Broken()", "same", true), // untouched; this device refuses it every time
      ),
    )
    writeAdapterSubjects("demo.Home()", "demo.Broken()")
    val partial = Messages.OpStreamReloadResponse.Ok(
      installedCount = 1,
      rejectedFunKeys = listOf(declKeyToFunKey("demo.Broken()")),
    )
    FakeReloadServer(partial).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(manifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      server.awaitDone()
      // The unchanged `demo.Broken()` is not offered (changed-only push ⇒ pushedCount 1), but the device
      // volunteered its rejection and the report still surfaces it without re-pushing it.
      assertEquals(
        OpStreamPushResult.Applied(
          installedCount = 1,
          port = server.port,
          pushedCount = 1,
          incidentallyRejected = listOf("demo.Broken()"),
        ),
        result,
      )
    }
  }

  @Test(timeout = 15_000)
  fun `an old device that cannot name its rejections falls back instead of claiming success (skew)`() {
    // Version skew: the installed app's runtime predates the trailer, so its `Ok` carries no rejected-key
    // list. `installedCount` is short of what was pushed and the edit cannot be proven to have landed, so it
    // falls back; one app rebuild restores the fast path. Both decls changed, so the changed-only push carries
    // the two streams this scenario needs.
    val baseline = baselineOf(mapOf("demo.Home()" to "old", "demo.Broken()" to "old2"))
    val manifest = v2Manifest(
      listOf(
        Triple("demo.Home()", "new", true),
        Triple("demo.Broken()", "same", true),
      ),
    )
    writeAdapterSubjects("demo.Home()", "demo.Broken()")
    val oldDeviceReply = Messages.OpStreamReloadResponse.Ok(installedCount = 1, rejectedFunKeys = null)
    FakeReloadServer(oldDeviceReply).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(manifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      server.awaitDone()
      assertTrue("an unknowable partial install must fall back, got $result", result is OpStreamPushResult.Failed)
      assertTrue(
        "the reason must explain the skew, got: ${(result as OpStreamPushResult.Failed).reason}",
        result.reason.contains("older HotSwan runtime") && result.reason.contains("demo.Home()"),
      )
    }
  }

  @Test(timeout = 15_000)
  fun `a device that under-reports its rejections falls back instead of claiming success`() {
    // End to end: three changed covered streams are pushed; the device installs one and names none of the
    // others, so the two missing streams are unaccounted for and may include the edit. The reply is an `Ok`,
    // and it must still not be reported as `reloaded … via socket`.
    val baseline = baselineOf(
      mapOf("demo.Home()" to "old", "demo.Broken()" to "old2", "demo.Other()" to "old3"),
    )
    val manifest = v2Manifest(
      listOf(
        Triple("demo.Home()", "new", true), // edited ⇒ the push must land this one
        Triple("demo.Broken()", "same", true),
        Triple("demo.Other()", "same", true),
      ),
    )
    writeAdapterSubjects("demo.Home()", "demo.Broken()", "demo.Other()")
    // Every pushed stream is a required edit, so a named rejection routes to the required-rejection failure
    // before the shortfall math. The unaccounted shortfall is therefore reproduced by a device that names
    // nothing.
    val underReporting = Messages.OpStreamReloadResponse.Ok(
      installedCount = 1, // 3 pushed − 1 installed = two missing ...
      rejectedFunKeys = emptyList(), // ... and none named: the unaccounted shortfall
    )
    FakeReloadServer(underReporting).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(manifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      server.awaitDone()
      assertTrue("an unaccounted-for shortfall must not be Applied, got $result", result is OpStreamPushResult.Failed)
      assertTrue(
        // With every pushed stream required, an unnamed shortfall is indistinguishable from a runtime that
        // predates the back-channel, so it gets the skew wording. What matters: Failed, with the edits at risk
        // named.
        "the reason must name the edit at risk, got: ${(result as OpStreamPushResult.Failed).reason}",
        result.reason.contains("demo.Home()") && result.reason.contains("declined"),
      )
      // ...and it routes to the honest fall-back on both legs.
      assertEquals(FastDecision.COPY, fastPathDecision(result, fastPathOnly = false))
      assertEquals(FastDecision.FALLBACK, fastPathDecision(result, fastPathOnly = true))
    }
  }

  @Test(timeout = 15_000)
  fun `an old device that installed everything still Applies (no gratuitous skew fallback)`() {
    // For an app that predates the back-channel, nothing refused means no ambiguity to be conservative about,
    // so the fast path is unaffected by the skew rule.
    val baseline = baselineOf(mapOf("demo.Home()" to "old"))
    val manifest = v2Manifest(listOf(Triple("demo.Home()", "new", true)))
    writeAdapterSubjects("demo.Home()")
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1, rejectedFunKeys = null)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(manifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      server.awaitDone()
      assertEquals(OpStreamPushResult.Applied(installedCount = 1, port = server.port), result)
    }
  }

  @Test(timeout = 10_000)
  fun `an edited composable the push carries no op-stream for is refused before the socket`() {
    // A device cannot reject what it never received. If the gate calls a declaration socket-reloadable but the
    // manifest ships no stream at its funKey, the reply would be a clean `Ok` over a push that cannot apply
    // the edit. Refuse up front.
    val baseline = baselineOf(mapOf("demo.Home()" to "old"))
    // Hand-built: a covered+changed decl whose funKey is deliberately absent from `composables[]` (the
    // producer's single derivation makes this impossible in a real manifest; this pins the guard).
    val manifest =
      """
      {
        "schemaVersion": 2,
        "count": 1,
        "composables": [{"funKey": 424242, "valueParamCount": 0, "ops": [1], "consts": []}],
        "reloadableDecls": [{"key": "demo.Home()", "fp": "new", "covered": true,
          "sigFp": "${sigOf("demo.Home()")}"}]
      }
      """.trimIndent()
    writeAdapterSubjects("demo.Home()")
    val result = gateBlocked(manifest, baseline)
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
    assertTrue(
      "reason must name the un-shippable edit, got: ${(result as OpStreamPushResult.NotApplicable).reason}",
      result.reason.contains("is not instant-reloadable") && result.reason.contains("demo.Home()"),
    )
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // The manifest parser must refuse what it cannot read.
  //
  // `ops` and `consts` are positional: an op's operands index the op array and a PUSH_CONST names a const
  // by ordinal. Dropping an unparseable op or unknown const kind would shift every later index while
  // leaving the stream structurally valid, so it would encode, install and render a program the source
  // never wrote. A refused reload (warm restart) is always the better outcome.
  // ─────────────────────────────────────────────────────────────────────────────

  /** A gate-allowing manifest whose single op-stream is [stream] verbatim. The decl is changed vs the
   *  baseline ("new" vs "same"), since only a changed stream is carried and reaches the encoder. */
  private fun unchangedManifestWithStream(stream: String): String =
    """
    {
      "schemaVersion": 2,
      "count": 1,
      "composables": [{"funKey": ${declKeyToFunKey("demo.Home()")}, $stream}],
      "reloadableDecls": [{"key": "demo.Home()", "fp": "new", "covered": true,
        "sigFp": "${sigOf("demo.Home()")}"}]
    }
    """.trimIndent()

  @Test(timeout = 15_000)
  fun `an unknown const kind is REFUSED and nothing is pushed (never silently re-indexed)`() {
    // consts = [I 10, <unknown kind>, I 30]. Dropping the middle one would silently turn every reference to
    // const #2 into const #1's value: the corruption this refusal prevents.
    val baseline = baselineOf(mapOf("demo.Home()" to "same")) // fp moved, signature held ⇒ allowed ⇒ reaches the encoder
    val manifest = unchangedManifestWithStream(
      """
      "valueParamCount": 0, "ops": [1, 2], "consts": [
        {"type": "I", "value": 10},
        {"type": "XX", "value": 20},
        {"type": "I", "value": 30}
      ]
      """.trimIndent(),
    )
    writeAdapterSubjects("demo.Home()")
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(manifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      assertTrue("an unreadable const kind must be refused, got $result", result is OpStreamPushResult.NotApplicable)
      assertTrue(
        "the reason must name the const it could not encode, got: " +
          (result as OpStreamPushResult.NotApplicable).reason,
        result.reason.contains("not supported by instant reload") && result.reason.contains("const #1"),
      )
      // The decisive assertion: the device is never handed a re-indexed stream.
      assertNull("nothing may be pushed from a manifest the host cannot faithfully read", server.received.get())
    }
  }

  @Test(timeout = 10_000)
  fun `an op that is not a number is REFUSED (operand indices would shift)`() {
    val baseline = baselineOf(mapOf("demo.Home()" to "same"))
    val manifest = unchangedManifestWithStream(
      """
      "valueParamCount": 0, "ops": [1, "nope", 3], "consts": []
      """.trimIndent(),
    )
    writeAdapterSubjects("demo.Home()")
    val result = pushOpStreamReloadOverSocket(
      documents = documentsWithPort(deadPort()), // refused before any connect
      manifestFile = manifestFile(manifest),
      buildId = "b",
      pluginVersion = "v",
      baselineFile = baseline,
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
    )
    assertTrue("a non-numeric op must be refused, got $result", result is OpStreamPushResult.NotApplicable)
    assertTrue(
      "the reason must name the offending op, got: ${(result as OpStreamPushResult.NotApplicable).reason}",
      result.reason.contains("not supported by instant reload") && result.reason.contains("op #1"),
    )
  }

  @Test(timeout = 5_000)
  fun `buildOpStreamReloadRequest throws instead of re-indexing an unknown const kind`() {
    // The same defect at the pure layer: the surviving consts must never be returned with the unknown one
    // squeezed out (as `[IntConst(10), IntConst(30)]`).
    val json =
      """
      {"schemaVersion": 1, "count": 1, "composables": [{"funKey": 7, "valueParamCount": 0, "ops": [0],
        "consts": [{"type": "I", "value": 10}, {"type": "XX"}, {"type": "I", "value": 30}]}]}
      """.trimIndent()
    val thrown = assertThrows(OpStreamManifestException::class.java) {
      buildOpStreamReloadRequest(listOf(json), "b", "v")
    }
    assertTrue("must name the const ordinal, got: ${thrown.message}", thrown.message!!.contains("const #1"))
  }

  @Test(timeout = 5_000)
  fun `a NESTED const with no stream object is REFUSED rather than dropped`() {
    val json =
      """
      {"schemaVersion": 1, "count": 1, "composables": [{"funKey": 7, "valueParamCount": 0, "ops": [0],
        "consts": [{"type": "NESTED"}]}]}
      """.trimIndent()
    val thrown = assertThrows(OpStreamManifestException::class.java) {
      buildOpStreamReloadRequest(listOf(json), "b", "v")
    }
    assertTrue("must say WHY, got: ${thrown.message}", thrown.message!!.contains("no `stream`"))
  }

  @Test(timeout = 5_000)
  fun `a present-but-non-array consts field is REFUSED rather than read as empty`() {
    // Reading it as empty would erase a whole op-stream (a composable that renders nothing) just as silently
    // as a dropped element re-indexes one.
    val json =
      """
      {"schemaVersion": 1, "count": 1, "composables": [{"funKey": 7, "valueParamCount": 0, "ops": [0],
        "consts": {"type": "I", "value": 10}}]}
      """.trimIndent()
    val thrown = assertThrows(OpStreamManifestException::class.java) {
      buildOpStreamReloadRequest(listOf(json), "b", "v")
    }
    assertTrue("must name the field, got: ${thrown.message}", thrown.message!!.contains("`consts` is not an array"))
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // The gate baseline is a shard per manifest whose container record is keyed per simulator.
  //
  // The baseline describes (module × device), not the module alone. A single bare `<baseline>.container`
  // can only be true for one simulator, so with two booted each delivery would invalidate the other's
  // record; and a per-module union baseline refreshed only by that module's own full task would leave a
  // dependency module's reload task (where the IDE routes a dependency-module edit) diffing against a shard
  // nobody refreshed.
  // ─────────────────────────────────────────────────────────────────────────────

  /** `<tmp>/<module>/op-stream-manifest.json`: a manifest in its own module dir, so its sidecars are siblings. */
  private fun moduleManifest(module: String, json: String): File =
    File(tmp.newFolder(module), "op-stream-manifest.json").apply { writeText(json) }

  /** That module's adapter-subjects sidecar, written next to its manifest. */
  private fun File.withAdapterSubjects(vararg subjectKeys: String): File = apply {
    File(parentFile, ADAPTER_SUBJECTS_FILE_NAME)
      .writeText(subjectKeys.joinToString(prefix = "[", postfix = "]") { "\"$it\"" })
  }

  /**
   * That module's baseline shard, holding only its own declarations (what a delivery promotes).
   * [signatures] carries the same meaning as [baselineOf]'s: defaulted to "unmoved", i.e. a body edit.
   */
  private fun File.withBaselineShard(
    map: Map<String, String>,
    signatures: Map<String, String> = map.keys.associateWith(::sigOf),
  ): File = apply {
    File(parentFile, BASELINE_SHARD_FILE_NAME)
      .writeText(EmittedClassFingerprint.serialize(baselineRows(map, signatures)))
  }

  /**
   * That shard's per-simulator container record, as [mergeContainerRecord] writes it: each named simulator
   * recorded against the shard content on disk right now ("this sim received exactly this shard"). Call it
   * after [withBaselineShard]; a sim that must read as behind is given a stale digest explicitly (see
   * [withStaleContainerRecords]).
   */
  private fun File.withContainerRecords(vararg records: Pair<String, String>): File = apply {
    val shard = File(parentFile, BASELINE_SHARD_FILE_NAME)
    val digest = baselineShardDigest(shard.takeIf { it.isFile }?.readText())
    var text: String? = null
    // ...and the launch record the promote writes beside it: `-`, a promote that delivered nothing.
    var launches: String? = null
    for ((udid, container) in records) {
      text = mergeContainerRecord(text, udid, container, digest)
      launches = mergeLaunchRecord(launches, udid, digest, launchStamp = null)
    }
    File(parentFile, "$BASELINE_SHARD_FILE_NAME.container").writeText(text.orEmpty())
    File(parentFile, "$BASELINE_SHARD_FILE_NAME$BASELINE_LAUNCH_SUFFIX").writeText(launches.orEmpty())
  }

  /**
   * The same sidecar, but recording a different shard content for the named simulators: the on-disk state
   * of a sim whose sibling's delivery re-promoted the shard after this sim was last refreshed.
   */
  private fun File.withStaleContainerRecords(vararg records: Pair<String, String>): File = apply {
    var text: String? = null
    for ((udid, container) in records) {
      text = mergeContainerRecord(text, udid, container, baselineShardDigest("a shard this sim never got"))
    }
    File(parentFile, "$BASELINE_SHARD_FILE_NAME.container").writeText(text.orEmpty())
  }

  /** `mergeContainerRecord` for a shard whose content is [shardText]. */
  private fun records(vararg entries: Pair<String, String>, shardText: String = "S1"): String {
    var text: String? = null
    for ((udid, container) in entries) {
      text = mergeContainerRecord(text, udid, container, baselineShardDigest(shardText))
    }
    return text!!
  }

  @Test(timeout = 5_000)
  fun `baselineTrustedForContainer keys the record per simulator so two booted sims both stay trusted`() {
    val recs = records("SIM-A" to "C-A", "SIM-B" to "C-B")
    val d = baselineShardDigest("S1")
    assertTrue("sim A must trust its own record", baselineTrustedForContainer(recs, "SIM-A", "C-A", d))
    assertTrue("sim B must trust its own record", baselineTrustedForContainer(recs, "SIM-B", "C-B", d))
    // ...and each still detects its own reinstall, which is what the record is for.
    assertFalse("a reinstalled sim A must be caught", baselineTrustedForContainer(recs, "SIM-A", "C-A2", d))
  }

  @Test(timeout = 5_000)
  fun `mergeContainerRecord does not let one simulator erase another's record`() {
    // A bare container id in the sidecar would let the second of two booted sims' deliveries invalidate the
    // first, so both would read as mismatched on the next reload. Records are merged per simulator.
    val d = baselineShardDigest("S1")
    val afterA = mergeContainerRecord(null, "SIM-A", "C-A", d)
    val afterB = mergeContainerRecord(afterA, "SIM-B", "C-B", d)
    assertTrue("sim A's record must survive sim B's delivery, got: $afterB", afterB.contains("SIM-A\tC-A\t$d"))
    assertTrue(afterB.contains("SIM-B\tC-B\t$d"))
    // Deterministic: re-promoting an unchanged pair rewrites identical bytes.
    assertEquals(afterB, mergeContainerRecord(afterB, "SIM-B", "C-B", d))
    // ...and a promote that advances the shard rewrites only its own simulator's digest: the sibling's record
    // must keep naming the content that sibling actually received.
    val advanced = mergeContainerRecord(afterB, "SIM-B", "C-B", baselineShardDigest("S2"))
    assertTrue("sim A's DIGEST must survive sim B's promote: $advanced", advanced.contains("SIM-A\tC-A\t$d"))
    assertTrue(advanced.contains("SIM-B\tC-B\t${baselineShardDigest("S2")}"))
  }

  /**
   * The silent-stale case at the pure level.
   *
   * The shard file is shared by every simulator while the record is per-simulator, so sim B's framework
   * copy advances the shard sim A is next gated against. Trust must therefore be a statement about the
   * content this simulator received, not only about the install it received something under.
   */
  @Test(timeout = 5_000)
  fun `a shard re-promoted by another simulator is no longer trusted by the one that did not get it`() {
    val before = baselineShardDigest("S1")
    val after = baselineShardDigest("S2")
    // Both sims were delivered at S1; then B alone was delivered at S2, which rewrote the shared shard.
    val recs = mergeContainerRecord(records("SIM-A" to "C-A", "SIM-B" to "C-B"), "SIM-B", "C-B", after)
    assertTrue("sim B got S2, so sim B trusts S2", baselineTrustedForContainer(recs, "SIM-B", "C-B", after))
    assertFalse(
      "sim A never received S2 — trusting it is the `reloaded instantly (0 update(s))` over a stale screen",
      baselineTrustedForContainer(recs, "SIM-A", "C-A", after),
    )
    // ...and the trust is not blanket-off: an unchanged shard (a no-op edit, a rebuild) still fast-paths.
    assertTrue("an unchanged shard must stay trusted", baselineTrustedForContainer(recs, "SIM-A", "C-A", before))
  }

  @Test(timeout = 5_000)
  fun `a digest-less container record proves an install and never a content, so it is not trusted`() {
    // The `<udid>\t<containerId>` shape with no digest. Trusting it would deadlock the self-heal:
    // trusted ⇒ fast path ⇒ no promote ⇒ the record never gains a digest.
    assertFalse(
      "a digest-less record cannot back a fast path",
      baselineTrustedForContainer("SIM-A\tC-A\n", "SIM-A", "C-A", baselineShardDigest("S1")),
    )
  }

  @Test(timeout = 5_000)
  fun `baselineTrustedForContainer keeps every older record shape working`() {
    val d = baselineShardDigest("S1")
    assertTrue("no sidecar at all is trusted", baselineTrustedForContainer(null, "SIM-A", "C", d))
    assertTrue("a LEGACY bare record still compares", baselineTrustedForContainer("C\n", "SIM-A", "C", d))
    assertFalse("…and still catches a reinstall", baselineTrustedForContainer("C-OLD\n", "SIM-A", "C-NEW", d))
    assertTrue("an unresolvable container cannot be judged", baselineTrustedForContainer("C\n", "SIM-A", null, d))
    // A simulator with no record of its own, where others have one, has never received this shard.
    assertFalse(
      "a sim that never received this shard must not trust it",
      baselineTrustedForContainer(records("SIM-A" to "C-A"), "SIM-B", "C-B", d),
    )
  }

  /**
   * The same case at the level of the push's own verdict.
   *
   * With `-PhotswanIosUdid=<A>,<B>`, sim B's framework copy promotes the shard; sim A is then gated against
   * it, sees `current == baseline`, and would be told `reloaded … instantly (0 update(s), no rebuild
   * needed)` although its `Documents` never received the framework. The refusal must fire only for the
   * simulator that is behind; a blanket refusal would trade a silent stale for a permanent warm restart.
   */
  @Test(timeout = 10_000)
  fun `a simulator left behind by a sibling's promote is refused the zero-update instant success`() {
    // Two independent module dirs + containers holding identical inputs, so the only difference between the
    // two pushes below is which shard content SIM-A's record names.
    fun push(module: String, container: String, behind: Boolean): OpStreamPushResult {
      val manifest = moduleManifest(module, v2Manifest(listOf(Triple("demo.Home()", "h1", true))))
        .withAdapterSubjects("demo.Home()")
        .withBaselineShard(mapOf("demo.Home()" to "h1"))
      if (behind) {
        manifest.withStaleContainerRecords("SIM-A" to container)
      } else {
        manifest.withContainerRecords("SIM-A" to container)
      }
      return pushOpStreamReloadOverSocket(
        documents = documentsInContainer(container, deadPort()),
        manifestFile = manifest,
        buildId = "b",
        pluginVersion = "v",
        baselineFile = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME),
        udid = "SIM-A",
        connectTimeoutMs = 300,
        readTimeoutMs = 300,
        instantProbe = liveApp,
      )
    }
    // (a) SIM-A's record names the shard that is on disk ⇒ the byte-identical instant success.
    val current = push("current-sim", "CONTAINER-CURRENT", behind = false)
    assertTrue(
      "an up-to-date simulator must keep its no-op instant success, got: $current",
      current is OpStreamPushResult.Applied && current.installedCount == 0 && current.pushedCount == 0,
    )
    // (b) ...and the same inputs, differing only in which shard content SIM-A last received, must refuse
    //     and route the full task to the framework copy.
    val behind = push("behind-sim", "CONTAINER-BEHIND", behind = true)
    assertTrue("a simulator that never received this shard must not be told it is live: $behind", behind is OpStreamPushResult.NotApplicable)
    assertEquals(FastDecision.COPY, fastPathDecision(behind, fastPathOnly = false))
    assertEquals(FastDecision.FALLBACK, fastPathDecision(behind, fastPathOnly = true))
  }

  @Test(timeout = 5_000)
  fun `baselineShardDigest is content-addressed and stable`() {
    assertEquals(baselineShardDigest("S1"), baselineShardDigest("S1"))
    assertNotEquals(baselineShardDigest("S1"), baselineShardDigest("S2"))
    // An absent shard digests as the empty string: it can only match a record written for an empty one.
    assertEquals(baselineShardDigest(""), baselineShardDigest(null))
    assertNotEquals(baselineShardDigest(null), baselineShardDigest("S1"))
  }

  @Test(timeout = 15_000)
  fun `a second booted simulator takes the fast path instead of falling back forever`() {
    // Both simulators were delivered to, so both carry a record; neither may fall back because the other was
    // promoted last.
    val manifest = moduleManifest("shared", v2Manifest(listOf(Triple("demo.Home()", "new", true))))
      .withAdapterSubjects("demo.Home()")
      .withBaselineShard(mapOf("demo.Home()" to "old"))
      .withContainerRecords("SIM-A" to "CONTAINER-A", "SIM-B" to "CONTAINER-B")
    val shard = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME)

    for ((sim, container) in listOf("SIM-A" to "CONTAINER-A", "SIM-B" to "CONTAINER-B")) {
      FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
        server.start()
        val result = pushOpStreamReloadOverSocket(
          documents = documentsInContainer(container, server.port),
          manifestFile = manifest,
          buildId = "b",
          pluginVersion = "v",
          baselineFile = shard,
          udid = sim,
        )
        server.awaitDone()
        assertEquals(
          "$sim must reach the socket fast path — a second booted simulator is a first-class case",
          OpStreamPushResult.Applied(installedCount = 1, port = server.port),
          result,
        )
      }
    }
  }

  @Test(timeout = 15_000)
  fun `a dependency module's own reload task fast-paths off the shard the entry delivery seeded`() {
    // At the level the IDE drives: an edit in `:ui` routes to `:ui`'s own reload task, whose manifest set is
    // `:ui` alone. It reads `:ui`'s shard, which the entry module's framework copy promotes (that copy relinked
    // `:ui` into the delivered framework, so it genuinely refreshed it).
    val uiManifest = moduleManifest("ui", v2Manifest(listOf(Triple("ui.Card()", "new", true))))
      .withAdapterSubjects("ui.Card()")
      .withBaselineShard(mapOf("ui.Card()" to "old")) // seeded by the entry module's delivery
      .withContainerRecords("SIM-A" to "CONTAINER-A")
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsInContainer("CONTAINER-A", server.port),
        manifestFile = uiManifest,
        buildId = "b",
        pluginVersion = "v",
        baselineFile = File(uiManifest.parentFile, BASELINE_SHARD_FILE_NAME),
        udid = "SIM-A",
      )
      server.awaitDone()
      assertEquals(OpStreamPushResult.Applied(installedCount = 1, port = server.port), result)
    }
  }

  @Test(timeout = 15_000)
  fun `the entry module's gate unions the dependency shards, so a cross-module edit still fast-paths`() {
    // The other half of sharding: the entry task's baseline is not one file holding the union, so it must
    // assemble the union from the shards; otherwise every dependency declaration reads as `added`.
    val ownManifest = moduleManifest("shared", v2Manifest(listOf(Triple("demo.Home()", "same", true))))
      .withAdapterSubjects("demo.Home()")
      .withBaselineShard(mapOf("demo.Home()" to "same"))
      .withContainerRecords("SIM-A" to "CONTAINER-A")
    val depManifest = moduleManifest("ui", v2Manifest(listOf(Triple("ui.Card()", "new", true))))
      .withAdapterSubjects("ui.Card()")
      .withBaselineShard(mapOf("ui.Card()" to "old")) // the dependency's own shard carries its history
      .withContainerRecords("SIM-A" to "CONTAINER-A")
    // Only the changed `ui.Card()` is carried (the unchanged `demo.Home()` runs its compiled baseline
    // on-device): pushed 1, and the fake's reply mirrors the 1-stream install.
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsInContainer("CONTAINER-A", server.port),
        manifestFile = ownManifest,
        dependencyManifestFiles = listOf(depManifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = File(ownManifest.parentFile, BASELINE_SHARD_FILE_NAME),
        udid = "SIM-A",
      )
      server.awaitDone()
      assertEquals(
        "the dependency's shard must be part of the baseline — otherwise `ui.Card()` reads as `added`",
        OpStreamPushResult.Applied(installedCount = 1, port = server.port, pushedCount = 1),
        result,
      )
    }
  }

  @Test(timeout = 10_000)
  fun `a dependency shard seeded under a DEAD container still refuses (the check is not weakened)`() {
    // The conservative direction must survive: `:ui`'s shard names a container this simulator does not have
    // (one from a different simulator), so the shard is dropped, `ui.Card()` reads as `added`, and the reload
    // takes the warm restart that re-seeds it.
    val uiManifest = moduleManifest("ui", v2Manifest(listOf(Triple("ui.Card()", "new", true))))
      .withAdapterSubjects("ui.Card()")
      .withBaselineShard(mapOf("ui.Card()" to "old"))
      .withContainerRecords("SIM-OTHER" to "CONTAINER-FROM-ANOTHER-SIM")
    val result = pushOpStreamReloadOverSocket(
      documents = documentsInContainer("CONTAINER-A", deadPort()),
      manifestFile = uiManifest,
      buildId = "b",
      pluginVersion = "v",
      baselineFile = File(uiManifest.parentFile, BASELINE_SHARD_FILE_NAME),
      udid = "SIM-A",
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
    )
    assertTrue("a shard from another install must be dropped, got $result", result is OpStreamPushResult.NotApplicable)
    assertTrue(
      "…and the gate must be the refuser, got: ${(result as OpStreamPushResult.NotApplicable).reason}",
      result.reason.contains("no reloadable site for this declaration") && result.reason.contains("ui.Card()"),
    )
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // Promote with retry ("seed from delivered, retry until consumed"). The full task's baseline promote runs
  // even for a delivery nothing will load (a container-less app, the `delivery NOT consumed` report),
  // because it is the gate's only seeding point; suppressing it would jam the fast path on generated
  // resource accessors. The delivery outcome is recorded per simulator in the shard's `.unconsumed`
  // sidecar, and while it stands the nothing-changed instant success (`Applied(0 update(s))` over a
  // never-loaded baseline) is refused ([IOS_UNCONSUMED_RETRY_REASON]) so the full task re-delivers. A
  // changed reloadable edit is not blocked: the socket works container-less and must keep engaging off the
  // seeded shard. The record is per-UDID, like the container records.
  // ─────────────────────────────────────────────────────────────────────────────

  /** That shard's unconsumed-delivery retry record, as an unconsumed promote writes it. */
  private fun File.withUnconsumedRecord(vararg udids: String): File = apply {
    var text: String? = null
    for (udid in udids) text = mergeUnconsumedRecord(text, udid)
    File(parentFile, "$BASELINE_SHARD_FILE_NAME$BASELINE_UNCONSUMED_SUFFIX").writeText(text.orEmpty())
  }

  @Test(timeout = 10_000)
  fun `an unconsumed prior delivery refuses the nothing-changed instant success so the full task re-delivers`() {
    // Fingerprints unchanged (current == shard), but with SIM-A recorded unconsumed it must refuse without
    // dialling the socket, so the full task copies (the re-delivery) and the fast task falls back to it.
    val manifest = moduleManifest("shared", v2Manifest(listOf(Triple("demo.Home()", "h1", true))))
      .withAdapterSubjects("demo.Home()")
      .withBaselineShard(mapOf("demo.Home()" to "h1"))
      .withContainerRecords("SIM-A" to "CONTAINER-A")
      .withUnconsumedRecord("SIM-A")
    val result = pushOpStreamReloadOverSocket(
      documents = documentsInContainer("CONTAINER-A", deadPort()), // refused before any connect
      manifestFile = manifest,
      buildId = "b",
      pluginVersion = "v",
      baselineFile = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME),
      udid = "SIM-A",
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
    )
    assertEquals(OpStreamPushResult.NotApplicable(IOS_UNCONSUMED_RETRY_REASON), result)
    assertEquals(FastDecision.COPY, fastPathDecision(result, fastPathOnly = false))
    assertEquals(FastDecision.FALLBACK, fastPathDecision(result, fastPathOnly = true))
  }

  @Test(timeout = 15_000)
  fun `the unconsumed record does not block a changed covered edit - the socket still engages off the seeded shard`() {
    // The no-regression half (and the reason the promote is not suppressed): the shard the unconsumed delivery
    // seeded must keep the socket fast path alive for a genuinely reloadable edit, even while the retry record
    // stands.
    val manifest = moduleManifest("shared", v2Manifest(listOf(Triple("demo.Home()", "new", true))))
      .withAdapterSubjects("demo.Home()")
      .withBaselineShard(mapOf("demo.Home()" to "old")) // seeded by the (unconsumed) delivery
      .withContainerRecords("SIM-A" to "CONTAINER-A")
      .withUnconsumedRecord("SIM-A")
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsInContainer("CONTAINER-A", server.port),
        manifestFile = manifest,
        buildId = "b",
        pluginVersion = "v",
        baselineFile = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME),
        udid = "SIM-A",
      )
      server.awaitDone()
      assertEquals(OpStreamPushResult.Applied(installedCount = 1, port = server.port), result)
    }
  }

  @Test(timeout = 10_000)
  fun `another simulator's unconsumed record does not force this simulator into the full reload`() {
    // Per-UDID keying: SIM-B never loaded its delivery, but SIM-A (whose container consumed everything) must
    // keep the byte-identical no-op instant success; one container-less sibling must not degrade a healthy
    // simulator to warm restarts.
    val manifest = moduleManifest("shared", v2Manifest(listOf(Triple("demo.Home()", "h1", true))))
      .withAdapterSubjects("demo.Home()")
      .withBaselineShard(mapOf("demo.Home()" to "h1"))
      .withContainerRecords("SIM-A" to "CONTAINER-A")
      .withUnconsumedRecord("SIM-B")
    val port = deadPort() // nothing is pushed; [liveApp] stands in for the device-contact probe
    val documents = documentsInContainer("CONTAINER-A", port)
    val result = pushOpStreamReloadOverSocket(
      documents = documents,
      manifestFile = manifest,
      buildId = "b",
      pluginVersion = "v",
      baselineFile = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME),
      udid = "SIM-A",
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
      instantProbe = liveApp,
    )
    assertEquals(OpStreamPushResult.Applied(installedCount = 0, port = port, pushedCount = 0, noOpProven = true), result)
  }

  // ── a proven no-op and the literal patches the app still holds ─────────────────────────────────────────────

  /** The installed build's kept sidecars: one literal manifest per source, recording its installed text's hash. */
  private fun installedSnapshot(vararg sources: Triple<File, String, List<String>>): File {
    val sidecars = tmp.newFolder()
    val keys = File(sidecars, LITERAL_KEYS_DIR_NAME).apply { mkdirs() }
    for ((source, installedText, literalKeys) in sources) {
      File(keys, "${source.name}-1.keys")
        .writeText(LiteralKeysText.render(source.path, LiteralKeysText.sourceHash(installedText), literalKeys))
    }
    return sidecars
  }

  private var t20Module = 0

  /** The proven no-op of [the other-simulator test][HotReloadIosSocketPushTest], with the snapshot and uninstall given. */
  private fun provenNoOp(
    installedSidecars: File?,
    notes: MutableList<String> = mutableListOf(),
    uninstall: (Int, String?, IntArray, List<String>) -> IosUninstallOutcome,
  ): Pair<OpStreamPushResult, Int> {
    // One container per call: a test may ask twice, and each container is a folder of its own.
    val container = "CONTAINER-DROP-$t20Module"
    val manifest = moduleManifest("drop-${t20Module++}", v2Manifest(listOf(Triple("demo.Home()", "h1", true))))
      .withAdapterSubjects("demo.Home()")
      .withBaselineShard(mapOf("demo.Home()" to "h1"))
      .withContainerRecords("SIM-A" to container)
    val port = deadPort()
    val result = pushOpStreamReloadOverSocket(
      documents = documentsInContainer(container, port),
      manifestFile = manifest,
      buildId = "b",
      pluginVersion = "v",
      baselineFile = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME),
      udid = "SIM-A",
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
      instantProbe = liveApp,
      note = { notes += it },
      uninstall = uninstall,
      installedSidecars = installedSidecars,
    )
    return result to port
  }

  private fun dropped(n: Int?) = IosUninstallOutcome.Done(null, emptyList(), emptyList(), emptyList(), literalsDropped = n)

  @Test(timeout = 10_000)
  fun `a proven no-op has the app drop the patches of files back on the installed text, and only those`() {
    val same = File(tmp.newFolder(), "Same.kt").apply { writeText("installed") }
    val edited = File(tmp.newFolder(), "Edited.kt").apply { writeText("edited since") }
    val gone = File(tmp.root, "Gone.kt")
    val snapshot = installedSnapshot(
      Triple(same, "installed", listOf("Same.kt:10", "Same.kt:20")),
      Triple(edited, "installed", listOf("Edited.kt:5")),
      Triple(gone, "installed", listOf("Gone.kt:7")),
    )
    val calls = mutableListOf<Pair<IntArray, List<String>>>()
    val (result, port) = provenNoOp(snapshot) { _, _, keys, literals ->
      calls += keys to literals
      dropped(1)
    }
    assertEquals("one ask, with no block keys", 1, calls.size)
    assertEquals(0, calls.single().first.size)
    assertEquals(listOf("Same.kt:10", "Same.kt:20"), calls.single().second)
    assertEquals(
      OpStreamPushResult.Applied(installedCount = 0, port = port, pushedCount = 0, noOpProven = true, literalPatchesDropped = 1),
      result,
    )
  }

  @Test(timeout = 10_000)
  fun `nothing back on the installed text sends nothing, and no snapshot says the patches went unchecked`() {
    val edited = File(tmp.newFolder(), "Edited.kt").apply { writeText("edited since") }
    val (none, _) = provenNoOp(installedSnapshot(Triple(edited, "installed", listOf("Edited.kt:5")))) { _, _, _, _ ->
      throw AssertionError("nothing to drop, so nothing is asked")
    }
    assertEquals(0, (none as OpStreamPushResult.Applied).literalPatchesDropped)
    val notes = mutableListOf<String>()
    val (unchecked, _) = provenNoOp(null, notes) { _, _, _, _ -> throw AssertionError("no snapshot, so nothing is asked") }
    assertTrue(unchecked is OpStreamPushResult.Applied && unchecked.noOpProven)
    assertTrue(notes.toString(), notes.any { it.startsWith(IOS_DIAGNOSTIC_NOTE_HEAD) && it.contains("were not checked") })
  }

  @Test(timeout = 10_000)
  fun `an app that cannot drop keeps the no-op and says so, and the switch off asks nothing`() {
    val same = File(tmp.newFolder(), "Same.kt").apply { writeText("installed") }
    val snapshot = installedSnapshot(Triple(same, "installed", listOf("Same.kt:10")))
    val notes = mutableListOf<String>()
    val (old, _) = provenNoOp(snapshot, notes) { _, _, _, _ -> dropped(null) }
    assertEquals(0, (old as OpStreamPushResult.Applied).literalPatchesDropped)
    assertTrue(notes.toString(), notes.any { it.contains("cannot drop literal patches") })
    System.setProperty("hotswan.test.iosNoOpLiteralDrop", "false")
    try {
      val (off, _) = provenNoOp(snapshot) { _, _, _, _ -> throw AssertionError("switched off, so nothing is asked") }
      assertEquals(0, (off as OpStreamPushResult.Applied).literalPatchesDropped)
    } finally {
      System.clearProperty("hotswan.test.iosNoOpLiteralDrop")
    }
  }

  @Test fun `a manifest another checkout's build left in the snapshot drops nothing`() {
    // The module whose build wrote the snapshot, and its file back on the installed text.
    val module = tmp.newFolder("app")
    File(module, "build.gradle.kts").writeText("plugins { id(\"x\") }")
    val own = File(File(module, "src").apply { mkdirs() }, "Same.kt").apply { writeText("installed") }
    // A second checkout's copy of the same file, also on the installed text, whose manifest a shared build cache
    // restored into this module: its keys carry this file's name.
    val other = File(tmp.newFolder("checkout2", "app", "src"), "Same.kt").apply { writeText("installed") }
    val sidecars = File(module, "build/hotswan-ios-dyncache/iosSimulatorArm64/installed-klib/App.app/.hotswan-sidecars")
    val keys = File(sidecars, LITERAL_KEYS_DIR_NAME).apply { mkdirs() }
    File(keys, "Same.kt-own.keys").writeText(LiteralKeysText.render(own.path, LiteralKeysText.sourceHash("installed"), listOf("Same.kt:10")))
    File(keys, "Same.kt-other.keys")
      .writeText(LiteralKeysText.render(other.path, LiteralKeysText.sourceHash("installed"), listOf("Same.kt:20")))
    assertEquals(listOf("Same.kt:10"), iosNoOpLiteralKeys(sidecars) { runCatching { File(it).readText() }.getOrNull() })
  }

  @Test fun `the no-op's sentence says what the drop changed, and only when it changed something`() {
    val dropped = iosZeroUpdateNote(proven = true, literalPatchesDropped = 2)
    assertTrue(dropped, dropped.contains("2 literal patch(es)"))
    assertFalse(dropped, dropped.contains("already shows this source"))
    assertEquals(iosZeroUpdateNote(proven = true), iosZeroUpdateNote(proven = true, literalPatchesDropped = 0))
    assertEquals(iosZeroUpdateNote(proven = false), iosZeroUpdateNote(proven = false, literalPatchesDropped = 3))
  }

  @Test fun `the installed snapshot under a cache root is the one module there`() {
    assertNull(iosInstalledSidecarsUnder(null))
    val root = tmp.newFolder()
    assertNull(iosInstalledSidecarsUnder(root))
    val one = File(root, "${IosDynamicCacheDriver.INSTALLED_KLIB_DIR}/App.shared/${IosDynamicCacheDriver.INSTALLED_SIDECARS_DIR}")
      .apply { mkdirs() }
    assertEquals(one, iosInstalledSidecarsUnder(root))
    File(root, "${IosDynamicCacheDriver.INSTALLED_KLIB_DIR}/Other/${IosDynamicCacheDriver.INSTALLED_SIDECARS_DIR}").mkdirs()
    assertNull("two modules: which one this reload installed is not known", iosInstalledSidecarsUnder(root))
  }

  @Test(timeout = 5_000)
  fun `unconsumed-record helpers - merge and clear round-trip, deterministic, per-udid, null-udid conservative`() {
    // merge: sorted, newline-terminated, idempotent (a re-record rewrites identical bytes).
    assertEquals("SIM-A\n", mergeUnconsumedRecord(null, "SIM-A"))
    assertEquals("SIM-A\nSIM-B\n", mergeUnconsumedRecord(mergeUnconsumedRecord(null, "SIM-B"), "SIM-A"))
    assertEquals("SIM-A\n", mergeUnconsumedRecord(mergeUnconsumedRecord(null, "SIM-A"), "SIM-A"))
    // read: only the recorded simulator is owed a re-delivery; absent/blank/comment-only records mean
    // "nothing pending"...
    val record = mergeUnconsumedRecord(mergeUnconsumedRecord(null, "SIM-A"), "SIM-B")
    assertTrue(deliveryUnconsumedForSim(record, "SIM-A"))
    assertFalse(deliveryUnconsumedForSim(record, "SIM-C"))
    assertFalse(deliveryUnconsumedForSim(null, "SIM-A"))
    assertFalse(deliveryUnconsumedForSim("# note\n\n", "SIM-A"))
    // ...and a caller that cannot identify its simulator reads any record as pending: the conservative
    // direction is one extra framework copy, never an instant success over a payload nothing loaded (the same
    // posture baselineTrustedForContainer takes for an unidentifiable simulator).
    assertTrue(deliveryUnconsumedForSim(record, null))
    // clear: per-udid; the last simulator cleared returns null so the caller deletes the sidecar; an
    // unrecorded udid clears to the identical bytes (the consumed path touches nothing it doesn't have to).
    assertEquals("SIM-B\n", clearedUnconsumedRecord(record, "SIM-A"))
    assertEquals(null, clearedUnconsumedRecord("SIM-A\n", "SIM-A"))
    assertEquals(record, clearedUnconsumedRecord(record, "SIM-Z"))
  }

  @Test(timeout = 5_000)
  fun `every const kind the writer emits still round-trips (the refusal is not over-broad)`() {
    // The guard must reject only what it genuinely cannot encode: all eight known kinds still map.
    val json =
      """
      {"schemaVersion": 1, "count": 1, "composables": [{"funKey": 7, "valueParamCount": 0, "ops": [0],
        "consts": [
          {"type": "I", "value": 1}, {"type": "B", "value": true}, {"type": "S", "value": "s"},
          {"type": "VC", "kind": 1, "bits": 4279967547}, {"type": "FL", "bits": 1065353216},
          {"type": "LN", "value": 9}, {"type": "DB", "bits": 4607182418800017408},
          {"type": "NESTED", "stream": {"ops": [1], "consts": [], "valueParamCount": 0}}
        ]}]}
      """.trimIndent()
    val request = buildOpStreamReloadRequest(listOf(json), "b", "v")
    assertEquals(8, request!!.streams.getValue(7).consts.size)
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // Why a composable was declined, not just which.
  //
  // `rejectedFunKeys` names the composable; the device also computes a reason (an op index plus a
  // sentence, recorded by `IosReloadRejectionRecorder` and drained into the `Ok` reply's extended
  // trailer), so a user whose edit did not appear learns what was wrong with it.
  // ─────────────────────────────────────────────────────────────────────────────

  @Test(timeout = 5_000)
  fun `verifyPushLanded surfaces the device's reason for the composable it blocked on`() {
    val reason = verifyPushLanded(
      installedCount = 0,
      pushedCount = 1,
      rejectedFunKeys = listOf(101),
      requiredFunKeys = setOf(101),
      nameOf = { if (it == 101) "demo.Home()" else null },
      reasonOf = { if (it == 101) "op #4: unregistered EXIT id 8812" else null },
    )
    assertTrue("must still reject", reason != null)
    assertTrue("must still NAME the edit, got: $reason", reason!!.contains("demo.Home()"))
    assertTrue(
      "must carry the device's own WHY — naming the composable alone leaves nothing to act on, got: $reason",
      reason.contains("op #4: unregistered EXIT id 8812"),
    )
  }

  @Test(timeout = 5_000)
  fun `a device that reports no reason produces the reasonless message byte for byte`() {
    // The reason trailer is optional on the wire; a message that assumed it would degrade into a dangling
    // sentence on every app without it. Absence must change nothing at all.
    val args = { r: (Int) -> String? ->
      verifyPushLanded(0, 1, listOf(101), setOf(101), nameOf = { "demo.Home()" }, reasonOf = r)
    }
    assertEquals(args { null }, args { "" }) // blank is skipped, not rendered as an empty clause
    assertEquals(
      "the reasonless wording must survive verbatim when nothing was reported",
      "the app declined the edited composable(s) [demo.Home()] — their update could not be applied, " +
        "so the edit would have stayed stale",
      args { null },
    )
  }

  @Test(timeout = 5_000)
  fun `only the BLOCKING keys' reasons are rendered, sorted, and truncation is disclosed`() {
    val keys = (1..(NAMED_REJECTION_LIMIT + 3)).toList()
    val rendered = deviceRejectionReasons(
      blocking = keys,
      nameOf = { "demo.C%02d()".format(it) },
      reasonOf = { "why-$it" },
    )
    assertTrue("names and reasons are paired, got: $rendered", rendered.contains("demo.C01(): why-1"))
    assertTrue("must disclose the cut, got: $rendered", rendered.contains("(+3 more)"))
    // Sorted by declaration name, the same order `verifyPushLanded` names them in, so the two halves of the
    // message do not disagree about which composable is which.
    assertTrue(rendered.indexOf("demo.C01()") < rendered.indexOf("demo.C02()"))
    // A key the device explained but which is not blocking must not appear (it is a latent coverage note,
    // not something the user is being asked to fix now).
    assertEquals("", deviceRejectionReasons(emptyList(), nameOf = { "x" }, reasonOf = { "why" }))
  }

  @Test(timeout = 15_000)
  fun `the device's rejection reason travels the wire into the refusal the user sees`() {
    // End to end over the loopback device: the reply carries the extended trailer, and the reason it
    // holds must appear in the `Failed` reason the Gradle task prints.
    val baseline = baselineOf(mapOf("demo.Home()" to "old"))
    val manifest = v2Manifest(listOf(Triple("demo.Home()", "new", true)))
    writeAdapterSubjects("demo.Home()")
    val funKey = declKeyToFunKey("demo.Home()")
    val declined = Messages.OpStreamReloadResponse.Ok(
      installedCount = 0,
      rejectedFunKeys = listOf(funKey),
      imageId = "0x7f8e04@Example.debug.dylib",
      rejectionReasons = mapOf(funKey to "op #4: unregistered EXIT id 8812"),
    )
    FakeReloadServer(declined).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(manifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      server.awaitDone()
      assertTrue("a refused edit must NOT be Applied, got $result", result is OpStreamPushResult.Failed)
      val reason = (result as OpStreamPushResult.Failed).reason
      assertTrue("names the composable, got: $reason", reason.contains("demo.Home()"))
      assertTrue("…and says WHY, got: $reason", reason.contains("op #4: unregistered EXIT id 8812"))
    }
  }

  @Test(timeout = 15_000)
  fun `an INCIDENTAL decline carries the device's reason too, not just the name`() {
    // The mirror image of the test above: the refused stream is not part of this edit, so the push is a
    // genuine `Applied`, and the user must still learn why that composable is un-reloadable.
    // `incidentallyRejected` names them; `incidentallyRejectedReasons` explains them.
    val baseline = baselineOf(mapOf("demo.Home()" to "old", "ui.Chart()" to "same"))
    val manifest = v2Manifest(
      listOf(Triple("demo.Home()", "new", true), Triple("ui.Chart()", "same", true)),
    )
    writeAdapterSubjects("demo.Home()", "ui.Chart()")
    val chartKey = declKeyToFunKey("ui.Chart()")
    val reply = Messages.OpStreamReloadResponse.Ok(
      installedCount = 1,
      rejectedFunKeys = listOf(chartKey),
      rejectionReasons = mapOf(chartKey to "op #9: unregistered EXIT id 4410"),
    )
    FakeReloadServer(reply).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(manifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      server.awaitDone()
      assertTrue("the edit itself landed, so this is a success: got $result", result is OpStreamPushResult.Applied)
      val applied = result as OpStreamPushResult.Applied
      assertEquals(listOf("ui.Chart()"), applied.incidentallyRejected)
      assertTrue(
        "the declined composable's own WHY must travel with it, got: ${applied.incidentallyRejectedReasons}",
        applied.incidentallyRejectedReasons.contains("ui.Chart(): op #9: unregistered EXIT id 4410"),
      )
      // …and it must compose into the log sentence without a double period: the sentence already ends in
      // one, so the clause's own leading "." is stripped at the producer.
      assertTrue(
        "the clause must not re-open with a period, got: ${applied.incidentallyRejectedReasons}",
        applied.incidentallyRejectedReasons.startsWith(" The app's reason(s): "),
      )
    }
  }

  @Test(timeout = 5_000)
  fun `a device with no reason trailer leaves the incidental-decline line byte-identical`() {
    // The trailer is optional on the wire. An app that reports none must render the sentence without any
    // reason clause: the empty string appends nothing.
    assertEquals(
      "",
      OpStreamPushResult.Applied(
        installedCount = 1,
        port = 8601,
        pushedCount = 2,
        incidentallyRejected = listOf("ui.Chart()"),
      ).incidentallyRejectedReasons,
    )
  }

  // ─────────────────────────────────────────────────────────────────────────────
  // The host-side image-identity check.
  //
  // A warm restart `dlopen`s a second, complete Kotlin world with its own registries and its own socket;
  // last-writer-wins on the port file decides which one a host reaches. This task is the only side holding
  // both tokens: the port file it read and the reply it got.
  // ─────────────────────────────────────────────────────────────────────────────

  /**
   * A live app that reports no image identity: contact proven, identity unknown. The shape of every runtime
   * without the `image=` line, and the one the zero-update instant success may still stand on.
   */
  private val liveApp: (Int) -> IosInstantProbe = { IosInstantProbe(reachable = true, imageId = null) }

  // ─────────────────────────────────────────────────────────────────────────────
  // The zero-update instant success pushes nothing, so no `Ok` trailer can carry its image and no install
  // count can back it. A `Documents/hotswan_v2_port` file outlives the process that wrote it, so the port
  // file alone is not evidence of a live app.
  // ─────────────────────────────────────────────────────────────────────────────

  @Test(timeout = 5_000)
  fun `iosZeroUpdateRefusalOrNull refuses an app that is not listening at all`() {
    val reason = iosZeroUpdateRefusalOrNull("0xaaa@base", IosInstantProbe(reachable = false, imageId = null))
    assertTrue("an unreachable port cannot back an instant success, got: $reason", reason != null)
    assertTrue("the reason must say what could not be checked, got: $reason", reason!!.contains("not listening"))
  }

  @Test(timeout = 5_000)
  fun `iosZeroUpdateRefusalOrNull refuses when a DIFFERENT image answers`() {
    val reason = iosZeroUpdateRefusalOrNull(
      "0xaaa@base",
      IosInstantProbe(reachable = true, imageId = "0xbbb@hotswanreload3"),
    )
    assertTrue("a superseded image cannot back an instant success, got: $reason", reason != null)
    assertTrue("names the expected image, got: $reason", reason!!.contains("0xaaa@base"))
    assertTrue("names the image that answered, got: $reason", reason.contains("0xbbb@hotswanreload3"))
  }

  @Test(timeout = 5_000)
  fun `iosZeroUpdateRefusalOrNull fails OPEN on identity while still requiring contact`() {
    // Same fail-open rule as `iosImageMismatchOrNull`: an absent token is unknown, never a mismatch. What is
    // not optional is that something answered.
    assertNull(iosZeroUpdateRefusalOrNull(null, IosInstantProbe(reachable = true, imageId = null)))
    assertNull(iosZeroUpdateRefusalOrNull("0xaaa@base", IosInstantProbe(reachable = true, imageId = null)))
    assertNull(iosZeroUpdateRefusalOrNull(null, IosInstantProbe(reachable = true, imageId = "0xaaa@base")))
    assertNull(iosZeroUpdateRefusalOrNull("0xaaa@base", IosInstantProbe(reachable = true, imageId = "0xaaa@base")))
  }

  @Test(timeout = 15_000)
  fun `a zero-update instant success is refused when the app behind the port file is gone`() {
    // The port file is stale (the simulator app was closed). Without the contact probe this would report
    // `Applied(0, port, 0)` and the IDE would print `reloaded instantly (0 update(s))` over a dead app.
    val manifest = moduleManifest("shared", v2Manifest(listOf(Triple("demo.Home()", "h1", true))))
      .withAdapterSubjects("demo.Home()")
      .withBaselineShard(mapOf("demo.Home()" to "h1"))
    val result = pushOpStreamReloadOverSocket(
      documents = documentsInContainer("CONTAINER-A", deadPort()),
      manifestFile = manifest,
      buildId = "b",
      pluginVersion = "v",
      baselineFile = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME),
      udid = "SIM-A",
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
      instantProbe = { IosInstantProbe(reachable = false, imageId = null) },
    )
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
    assertTrue(
      "the refusal must say the app was not there, got: ${(result as OpStreamPushResult.NotApplicable).reason}",
      result.reason.contains("not listening"),
    )
    // ...and it must be recorded as silence, not as a payload some live app declined: on a container that
    // came from the daemon memo this is the one signal left that can mean "the simulator went away", and
    // `deliverToSimulator` spends its `simctl` state query on exactly this flag ([iosMemoNeedsStateQuestion]).
    assertTrue("nothing listening is silence — the shape a shut-down simulator produces", result.appUnreachable)
    // ...and it must route to the full reload on both legs, which is the automatic remedy.
    assertEquals(FastDecision.FALLBACK, fastPathDecision(result, fastPathOnly = true))
    assertEquals(FastDecision.COPY, fastPathDecision(result, fastPathOnly = false))
  }

  @Test(timeout = 15_000)
  fun `a zero-update instant success is refused when a superseded image answers`() {
    val manifest = moduleManifest("shared", v2Manifest(listOf(Triple("demo.Home()", "h1", true))))
      .withAdapterSubjects("demo.Home()")
      .withBaselineShard(mapOf("demo.Home()" to "h1"))
    val port = deadPort()
    val result = pushOpStreamReloadOverSocket(
      documents = documentsWithPortAndImage(port, "0xaaa@base"),
      manifestFile = manifest,
      buildId = "b",
      pluginVersion = "v",
      baselineFile = File(manifest.parentFile, BASELINE_SHARD_FILE_NAME),
      udid = "SIM-A",
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
      instantProbe = { IosInstantProbe(reachable = true, imageId = "0xbbb@hotswanreload3") },
    )
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
    assertTrue(
      "the refusal must name the image that answered, got: " +
        (result as OpStreamPushResult.NotApplicable).reason,
      result.reason.contains("0xbbb@hotswanreload3"),
    )
    // The twin of the assertion above: an image answered, so the simulator is running and this refusal must
    // never buy a `simctl` state query. The flag is read from the probe rather than inferred from the prose
    // so these two refusals (both `not applicable` in the log) cannot be conflated.
    assertFalse("a wrong-image reply is a LIVE app, not silence", result.appUnreachable)
  }

  @Test(timeout = 5_000)
  fun `iosImageMismatchOrNull fails OPEN on every kind of missing information`() {
    // A reload must never start refusing pushes because it could not read a diagnostic: an app without the
    // `image=` line, an unreadable port file, or a reply with no extended trailer are all unknown.
    assertNull(iosImageMismatchOrNull(null, null))
    assertNull(iosImageMismatchOrNull("0xabc@img", null))
    assertNull(iosImageMismatchOrNull(null, "0xabc@img"))
    assertNull(iosImageMismatchOrNull("0xabc@img", "0xabc@img"))
  }

  @Test(timeout = 5_000)
  fun `iosImageMismatchOrNull names BOTH images so the report is diagnosable`() {
    val reason = iosImageMismatchOrNull("0xaaa@base", "0xbbb@reload3")
    assertTrue("two present, different tokens are a refusal", reason != null)
    assertTrue("names the expected image, got: $reason", reason!!.contains("0xaaa@base"))
    assertTrue("names the image that answered, got: $reason", reason.contains("0xbbb@reload3"))
  }

  @Test(timeout = 15_000)
  fun `an Ok from a SUPERSEDED image is refused instead of reported as an instant reload`() {
    // The stale image decodes the push, installs it into its own registry and answers `Ok(installedCount=1)`,
    // every step succeeding while the screen does not change because that composition was swapped out. The
    // image comparison must catch it.
    val baseline = baselineOf(mapOf("demo.Home()" to "old"))
    val manifest = v2Manifest(listOf(Triple("demo.Home()", "new", true)))
    writeAdapterSubjects("demo.Home()")
    val staleReply = Messages.OpStreamReloadResponse.Ok(
      installedCount = 1,
      rejectedFunKeys = emptyList(),
      imageId = "0xbbb@hotswanreload3", // …but the port file names 0xaaa@base
    )
    FakeReloadServer(staleReply).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPortAndImage(server.port, "0xaaa@base"),
        manifestFile = manifestFile(manifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      server.awaitDone()
      assertTrue("a reply from the wrong image must NOT be Applied, got $result", result is OpStreamPushResult.Failed)
      val reason = (result as OpStreamPushResult.Failed).reason
      assertTrue("names both images, got: $reason", reason.contains("0xaaa@base") && reason.contains("0xbbb@hotswanreload3"))
      // ...and routes to the remedy that actually re-delivers: the full task copies the framework, the
      // link-free fast task signals the fall-back the IDE runs phase 2 on.
      assertEquals(FastDecision.COPY, fastPathDecision(result, fastPathOnly = false))
      assertEquals(FastDecision.FALLBACK, fastPathDecision(result, fastPathOnly = true))
    }
  }

  @Test(timeout = 15_000)
  fun `the host PUBLISHES its expectation so the device can refuse before installing`() {
    // Comparing the reply catches the mismatch only after the stale image installed the push. The device
    // can refuse first, but only if the host tells it which image it meant, which is what the request's
    // optional `expectedImageId` is for. Without this the device-side guard is dead code.
    val baseline = baselineOf(mapOf("demo.Home()" to "old"))
    val manifest = v2Manifest(listOf(Triple("demo.Home()", "new", true)))
    writeAdapterSubjects("demo.Home()")
    val ok = Messages.OpStreamReloadResponse.Ok(installedCount = 1, imageId = "0xaaa@base")
    FakeReloadServer(ok).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPortAndImage(server.port, "0xaaa@base"),
        manifestFile = manifestFile(manifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      server.awaitDone()
      assertEquals(
        "the matching image must still Apply — the check may not cost a correct reload",
        OpStreamPushResult.Applied(installedCount = 1, port = server.port, pushedCount = 1),
        result,
      )
      assertEquals(
        "the request must carry the token the port file named",
        "0xaaa@base",
        server.received.get()!!.expectedImageId,
      )
    }
  }

  @Test(timeout = 15_000)
  fun `a port file with no image line publishes no expectation and changes nothing`() {
    // Every app without the `image=` line: no expectation on the request, no comparison of the reply, and the
    // push bytes are unaffected.
    val baseline = baselineOf(mapOf("demo.Home()" to "old"))
    val manifest = v2Manifest(listOf(Triple("demo.Home()", "new", true)))
    writeAdapterSubjects("demo.Home()")
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = manifestFile(manifest),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      server.awaitDone()
      assertEquals(
        OpStreamPushResult.Applied(installedCount = 1, port = server.port, pushedCount = 1),
        result,
      )
      assertNull("no expectation may be published", server.received.get()!!.expectedImageId)
    }
  }
}
