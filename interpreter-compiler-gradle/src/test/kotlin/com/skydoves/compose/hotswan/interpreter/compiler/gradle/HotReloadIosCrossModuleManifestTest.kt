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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
 * Cross-module manifests in the iOS socket reload.
 *
 * For an entry module (`:app:shared`), a `@Composable` declared in a dependency module
 * (`:app:ui-components`) must be visible to both halves of the reload:
 *
 *  1. the silent-stale gate, so editing it yields an `added`/`removed`/`modified` row instead of
 *     `fastReloadGate` allowing the reload vacuously and reporting success over an unchanged screen;
 *  2. the pushed [Messages.OpStreamReloadRequest], so a reloadable dependency composable is delivered.
 *
 * Every case drives the real [pushOpStreamReloadOverSocket] with a two-module layout (each module in its
 * own directory, with its own `op-stream-adapter-subjects.json` sibling as on disk).
 */
class HotReloadIosCrossModuleManifestTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  // ── fixtures ────────────────────────────────────────────────────────────────────────────────────

  /**
   * A loopback stand-in for the KN device server: serves the `0x1B` push (replying [response]) and keeps
   * accepting so the post-push `0x1D` health poll is answered too. The real device serves both frame pairs
   * on one port, and a server that stopped listening would make every push here wait out the poll's read
   * timeout.
   */
  private class FakeReloadServer(private val response: Messages.OpStreamReloadResponse) : AutoCloseable {
    val server: ServerSocket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val received: AtomicReference<Messages.OpStreamReloadRequest?> = AtomicReference(null)
    private val done = CountDownLatch(1)
    val port: Int get() = server.localPort

    fun start() {
      thread(isDaemon = true, name = "fake-reload-server-xmodule") {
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

                Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST -> socket.getOutputStream().apply {
                  write(healthResponseFrame(CLEAN_HEALTH_JSON))
                  flush()
                }

                // The third pair the real server answers on this port: a freshly launched app reporting an
                // empty op-stream registry, which the push path asks about once per daemon per container.
                Protocol.FRAME_TYPE_STATS_REQUEST -> socket.getOutputStream().apply {
                  write(statsResponseFrame())
                  flush()
                }

                else -> error("unexpected frame type $type")
              }
            }
          }
        } catch (_: Exception) {
          // Swallowed: the assertions are on `received` and the helper's return value.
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

  /** A dead loopback port: a gate refusal must be decided without ever connecting to it. */
  private fun deadPort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

  /**
   * A manifest built from the [decls] `(key, fp, covered)` gate rows, with a trivial op-stream for every
   * covered row keyed by `declKeyToFunKey(key)`. This is the producer's invariant
   * (`OpStreamManifestExtension` writes `composables[].funKey` and `reloadableDecls[].key` from one
   * derivation, `stableKey(decl).hashCode()`). An uncovered row carries no op-stream, as on a real compile.
   */
  private fun v2Manifest(decls: List<Triple<String, String, Boolean>>): String {
    val comps = decls.filter { it.third }.joinToString(", ") { (k, _, _) ->
      """{"funKey": ${declKeyToFunKey(k)}, "valueParamCount": 0, "ops": [1], "consts": []}"""
    }
    val rd = decls.joinToString(", ") { (k, fp, cov) ->
      // Schema v4: a covered row carries its signature digest too. [sigOf] is stable per key and
      // [baselineOf] seeds the same value, so moving only `fp` models a body edit. Signature edits cannot
      // ride the socket at all; that is pinned in `HotReloadIosSocketPushTest`.
      val sig = if (cov) """, "sigFp": "${sigOf(k)}"""" else ""
      """{"key": "$k", "fp": "$fp", "covered": $cov$sig}"""
    }
    val count = decls.count { it.third }
    return """{"schemaVersion": 4, "count": $count, "composables": [$comps], "reloadableDecls": [$rd]}"""
  }

  /** The stable per-key signature digest these fixtures use; see [v2Manifest]. */
  private fun sigOf(key: String): String = "sig-${key.hashCode()}"

  /**
   * Materializes one module's `build/generated/hotswan-v2/` dir: its `op-stream-manifest.json` plus (when
   * [adapterSubjects] is non-empty) its own `op-stream-adapter-subjects.json` sibling. Returns the manifest
   * file. Separate dirs matter because the adapter's ground truth is per module on disk.
   */
  private fun module(name: String, manifestJson: String, vararg adapterSubjects: String): File {
    val gen = tmp.newFolder(name, "build", "generated", "hotswan-v2")
    if (adapterSubjects.isNotEmpty()) {
      File(gen, ADAPTER_SUBJECTS_FILE_NAME)
        .writeText(adapterSubjects.joinToString(prefix = "[", postfix = "]") { "\"$it\"" })
    }
    return File(gen, "op-stream-manifest.json").apply { writeText(manifestJson) }
  }

  /**
   * A baseline `key -> fp` file in the `EmittedClassFingerprint` on-disk format the gate reads back, plus
   * the `@sig:` signature rows a real promote writes ([baselineShardRows]), seeded with the same [sigOf]
   * the manifests declare so these fixtures model body edits.
   */
  private fun baselineOf(map: Map<String, String>): File =
    tmp.newFile().apply {
      val rows = LinkedHashMap(map)
      for (key in map.keys) rows[BASELINE_SIGNATURE_KEY_PREFIX + key] = sigOf(key)
      writeText(EmittedClassFingerprint.serialize(rows))
    }

  // ── (1) the gate must stop lying ────────────────────────────────────────────────────────────────

  @Test(timeout = 10_000)
  fun `a changed UNCOVERED dependency composable is NAMED and refused, not silently applied`() {
    // `:app:shared` is untouched; the edit is entirely inside `:app:ui-components`, on a composable the
    // producer did not cover. The entry module's gate must see the change and refuse, instead of allowing
    // the reload vacuously and reporting success over a stale screen.
    val own = module("shared", v2Manifest(listOf(Triple("app.Root()", "same", true))), "app.Root()")
    val dep = module("ui-components", v2Manifest(listOf(Triple("ui.TalkCard()", "EDITED", false))))
    val baseline = baselineOf(mapOf("app.Root()" to "same", "ui.TalkCard()" to "old"))

    val result = pushOpStreamReloadOverSocket(
      documents = documentsWithPort(deadPort()), // must never be reached
      manifestFile = own,
      dependencyManifestFiles = listOf(dep),
      buildId = "b",
      pluginVersion = "v",
      baselineFile = baseline,
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
    )

    val notApplicable = result as? OpStreamPushResult.NotApplicable
      ?: error("a changed uncovered DEPENDENCY composable must refuse the fast path, got $result")
    assertTrue(
      "the fallback reason must NAME the offending dependency composable, got: ${notApplicable.reason}",
      notApplicable.reason.contains("ui.TalkCard()"),
    )
  }

  @Test(timeout = 10_000)
  fun `a changed COVERED-but-BAILED dependency composable is refused too, across modules`() {
    // Covered by the producer, but the dependency module's own adapter-subjects sidecar does not list it,
    // so there is no `blockFor` site and pushing it would install and render nothing. Must fall back and
    // name it.
    val own = module("shared", v2Manifest(listOf(Triple("app.Root()", "same", true))), "app.Root()")
    val dep = module(
      "ui-components",
      v2Manifest(listOf(Triple("ui.Card()", "EDITED", true))),
      "ui.SomethingElse()", // sidecar exists but does not contain ui.Card()
    )
    val baseline = baselineOf(mapOf("app.Root()" to "same", "ui.Card()" to "old"))

    val result = pushOpStreamReloadOverSocket(
      documents = documentsWithPort(deadPort()),
      manifestFile = own,
      dependencyManifestFiles = listOf(dep),
      buildId = "b",
      pluginVersion = "v",
      baselineFile = baseline,
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
    )
    val notApplicable = result as? OpStreamPushResult.NotApplicable
      ?: error("a covered-but-BAILED dependency composable must refuse the fast path, got $result")
    assertTrue("reason must name it: ${notApplicable.reason}", notApplicable.reason.contains("ui.Card()"))
  }

  @Test(timeout = 10_000)
  fun `an ADDED or REMOVED dependency declaration also forces the fallback`() {
    val own = module("shared", v2Manifest(listOf(Triple("app.Root()", "same", true))), "app.Root()")
    val dep = module(
      "ui-components",
      v2Manifest(listOf(Triple("ui.BrandNew()", "fp", true))),
      "ui.BrandNew()",
    )
    // Baseline knows a different dependency decl: one added and one removed, both offending.
    val baseline = baselineOf(mapOf("app.Root()" to "same", "ui.Gone()" to "fp"))

    val result = pushOpStreamReloadOverSocket(
      documents = documentsWithPort(deadPort()),
      manifestFile = own,
      dependencyManifestFiles = listOf(dep),
      buildId = "b",
      pluginVersion = "v",
      baselineFile = baseline,
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
    )
    assertTrue("added/removed dependency decls must fall back, got $result", result is OpStreamPushResult.NotApplicable)
  }

  // ── (2) ...and then actually deliver ────────────────────────────────────────────────────────────

  @Test(timeout = 15_000)
  fun `a changed COVERED + ADAPTER-ELIGIBLE dependency composable is pushed and Applied`() {
    // The delivery half: the dependency module covered it and its own sidecar says the adapter made a
    // `blockFor` site, so the fast path is available and the request must carry its op-stream.
    val own = module("shared", v2Manifest(listOf(Triple("app.Root()", "same", true))), "app.Root()")
    val dep = module(
      "ui-components",
      v2Manifest(listOf(Triple("ui.Header()", "EDITED", true))),
      "ui.Header()",
    )
    val baseline = baselineOf(mapOf("app.Root()" to "same", "ui.Header()" to "old"))

    // The unchanged entry decl (`app.Root()`, same fp) is not carried: the changed-only push ships
    // exactly the edited dependency stream, and the device keeps the entry module's compiled baseline.
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = own,
        dependencyManifestFiles = listOf(dep),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      server.awaitDone()
      assertEquals(OpStreamPushResult.Applied(installedCount = 1, port = server.port), result)
      val request = server.received.get() ?: error("the server never received a request")
      assertNotNull("the DEPENDENCY module's op-stream must be carried", request.streams[declKeyToFunKey("ui.Header()")])
      assertEquals("only the CHANGED stream rides the wire", 1, request.streams.size)
    }
  }

  @Test(timeout = 15_000)
  fun `an UN-edited uncovered dependency decl does not block the fast path (not over-conservative)`() {
    // Not over-conservative: a dependency module full of uncovered declarations is fine as long as none
    // of them changed.
    val own = module("shared", v2Manifest(listOf(Triple("app.Root()", "NEW", true))), "app.Root()")
    val dep = module(
      "ui-components",
      v2Manifest(listOf(Triple("ui.Untouched()", "same", false))),
    )
    val baseline = baselineOf(mapOf("app.Root()" to "old", "ui.Untouched()" to "same"))

    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 2)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = own,
        dependencyManifestFiles = listOf(dep),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      server.awaitDone()
      assertTrue("an untouched uncovered dependency decl must not block, got $result", result is OpStreamPushResult.Applied)
    }
  }

  // ── zero-regression + merge mechanics ───────────────────────────────────────────────────────────

  @Test(timeout = 15_000)
  fun `no dependency manifests behaves as a single-module consumer`() {
    val own = module("shared", v2Manifest(listOf(Triple("app.Root()", "NEW", true))), "app.Root()")
    val baseline = baselineOf(mapOf("app.Root()" to "old"))
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = own,
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      server.awaitDone()
      assertEquals(OpStreamPushResult.Applied(installedCount = 1, port = server.port), result)
      assertEquals(setOf(declKeyToFunKey("app.Root()")), server.received.get()?.streams?.keys)
    }
  }

  @Test(timeout = 10_000)
  fun `an ABSENT dependency manifest is skipped gracefully, never a failure`() {
    val own = module("shared", v2Manifest(listOf(Triple("app.Root()", "NEW", true))), "app.Root()")
    val baseline = baselineOf(mapOf("app.Root()" to "old"))
    FakeReloadServer(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { server ->
      server.start()
      val result = pushOpStreamReloadOverSocket(
        documents = documentsWithPort(server.port),
        manifestFile = own,
        dependencyManifestFiles = listOf(File(tmp.root, "never-compiled/op-stream-manifest.json")),
        buildId = "b",
        pluginVersion = "v",
        baselineFile = baseline,
      )
      server.awaitDone()
      assertEquals(OpStreamPushResult.Applied(installedCount = 1, port = server.port), result)
    }
  }

  @Test(timeout = 10_000)
  fun `buildOpStreamReloadRequest merges composables across manifests, later wins on a key clash`() {
    val a = """{"schemaVersion":2,"count":1,"composables":[{"funKey":1,"valueParamCount":0,"ops":[1],"consts":[]}]}"""
    val b = """{"schemaVersion":2,"count":2,"composables":[
      {"funKey":2,"valueParamCount":0,"ops":[2],"consts":[]},
      {"funKey":1,"valueParamCount":0,"ops":[9],"consts":[]}]}"""
    val merged = buildOpStreamReloadRequest(listOf(a, b), "b", "v")
      ?: error("a merge of two non-empty manifests must produce a request")
    assertEquals(setOf(1, 2), merged.streams.keys)
    assertEquals("later manifest wins a funKey clash", 9, merged.streams[1]!!.ops.single())
  }

  @Test(timeout = 10_000)
  fun `a CORRUPT dependency manifest fails SAFE - refused, never pushed as a partial view`() {
    // A present-but-unparseable manifest would degrade to an empty decl list, making its module's edits
    // invisible to the gate. It must refuse, naming the file.
    val own = module("shared", v2Manifest(listOf(Triple("app.Root()", "NEW", true))), "app.Root()")
    val dep = module("ui-components", "{ this is not json")
    val baseline = baselineOf(mapOf("app.Root()" to "old"))
    val result = pushOpStreamReloadOverSocket(
      documents = documentsWithPort(deadPort()),
      manifestFile = own,
      dependencyManifestFiles = listOf(dep),
      buildId = "b",
      pluginVersion = "v",
      baselineFile = baseline,
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
    )
    val notApplicable = result as? OpStreamPushResult.NotApplicable
      ?: error("a corrupt dependency manifest must refuse the fast path, got $result")
    assertTrue(
      "the reason must name the unreadable manifest, got: ${notApplicable.reason}",
      notApplicable.reason.startsWith("unreadable instant-reload data: ") && notApplicable.reason.contains("ui-components"),
    )
  }

  @Test(timeout = 10_000)
  fun `buildOpStreamReloadRequest returns null when no manifest ships a composable`() {
    assertNull(buildOpStreamReloadRequest(emptyList(), "b", "v"))
    assertNull(buildOpStreamReloadRequest(listOf("""{"schemaVersion":2,"count":0,"composables":[]}"""), "b", "v"))
  }

  @Test(timeout = 10_000)
  fun `an UNREADABLE own manifest refuses even when dependency manifests are readable`() {
    // The mirror image: proceeding on the dependency manifests alone would make every entry-module
    // declaration invisible to the gate, so an edit there would be allowed vacuously and reported as
    // success. "No readable own manifest means warm-restart" must hold regardless of dependencies.
    val dep = module("ui-components", v2Manifest(listOf(Triple("ui.Header()", "NEW", true))), "ui.Header()")
    val baseline = baselineOf(mapOf("ui.Header()" to "old"))
    val result = pushOpStreamReloadOverSocket(
      documents = documentsWithPort(deadPort()),
      manifestFile = File(tmp.root, "shared/build/generated/hotswan-v2/op-stream-manifest.json"), // absent
      dependencyManifestFiles = listOf(dep),
      buildId = "b",
      pluginVersion = "v",
      baselineFile = baseline,
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
    )
    assertEquals(OpStreamPushResult.NotApplicable("no instant-reload data (build the app once)"), result)
  }

  @Test(timeout = 10_000)
  fun `a BLANK own manifest refuses too`() {
    val own = module("shared", "   ")
    val dep = module("ui-components", v2Manifest(listOf(Triple("ui.Header()", "NEW", true))), "ui.Header()")
    val result = pushOpStreamReloadOverSocket(
      documents = documentsWithPort(deadPort()),
      manifestFile = own,
      dependencyManifestFiles = listOf(dep),
      buildId = "b",
      pluginVersion = "v",
      baselineFile = baselineOf(mapOf("ui.Header()" to "old")),
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
    )
    assertEquals(OpStreamPushResult.NotApplicable("no instant-reload data (build the app once)"), result)
  }

  // ── cross-manifest key ambiguity (decl keys are not globally unique) ────────────────────────────

  @Test(timeout = 10_000)
  fun `THE SHADOWING TRAP - the same decl key in two modules refuses instead of letting one shadow the other`() {
    // A decl key is `<package>.<simpleName>(<paramTypes>)` with no file-facade class, so two modules that
    // share a package can declare the same key (a `private` top-level fun/val). `fastReloadGate` folds
    // `current` last-wins, so the dependency's unchanged row would shadow the entry module's edited one and
    // the edit would stay stale permanently (the baseline folds identically).
    val own = module("shared", v2Manifest(listOf(Triple("app.Header()", "EDITED", true))), "app.Header()")
    val dep = module("ui-components", v2Manifest(listOf(Triple("app.Header()", "old", true))), "app.Header()")
    val baseline = baselineOf(mapOf("app.Header()" to "old"))
    val result = pushOpStreamReloadOverSocket(
      documents = documentsWithPort(deadPort()),
      manifestFile = own,
      dependencyManifestFiles = listOf(dep),
      buildId = "b",
      pluginVersion = "v",
      baselineFile = baseline,
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
    )
    val notApplicable = result as? OpStreamPushResult.NotApplicable
      ?: error("a cross-module duplicate decl key must refuse the fast path, got $result")
    assertTrue(
      "the reason must name the ambiguous key, got: ${notApplicable.reason}",
      notApplicable.reason.startsWith("declared in more than one module: ") &&
        notApplicable.reason.contains("app.Header()"),
    )
  }

  @Test(timeout = 10_000)
  fun `crossManifestDuplicateKeys ignores duplicates WITHIN one manifest but catches them across`() {
    fun d(k: String) = ReloadableDecl(k, "fp", true)
    // Within one manifest, duplicate keys are normal (the producer emits a few per module) and the gate's
    // last-wins fold handles them, so they must not force a fallback.
    assertEquals(emptyList<String>(), crossManifestDuplicateKeys(listOf(listOf(d("a"), d("a"), d("b")))))
    assertEquals(emptyList<String>(), crossManifestDuplicateKeys(listOf(listOf(d("a")), listOf(d("b")))))
    assertEquals(listOf("a"), crossManifestDuplicateKeys(listOf(listOf(d("a"), d("b")), listOf(d("a")))))
    // Deterministic order, and a key present in three manifests is reported once.
    assertEquals(
      listOf("a", "b"),
      crossManifestDuplicateKeys(listOf(listOf(d("a"), d("b")), listOf(d("a"), d("b")), listOf(d("a")))),
    )
    assertEquals(emptyList<String>(), crossManifestDuplicateKeys(emptyList()))
  }

  @Test(timeout = 10_000)
  fun `no readable manifest anywhere is still NotApplicable`() {
    val result = pushOpStreamReloadOverSocket(
      documents = documentsWithPort(deadPort()),
      manifestFile = File(tmp.root, "absent-own.json"),
      dependencyManifestFiles = listOf(File(tmp.root, "absent-dep.json")),
      buildId = "b",
      pluginVersion = "v",
      connectTimeoutMs = 300,
      readTimeoutMs = 300,
    )
    assertEquals(OpStreamPushResult.NotApplicable("no instant-reload data (build the app once)"), result)
  }
}
