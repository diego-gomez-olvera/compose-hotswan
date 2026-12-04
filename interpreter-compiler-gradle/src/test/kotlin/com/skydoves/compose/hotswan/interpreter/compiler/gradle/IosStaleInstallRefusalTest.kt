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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * A revert must not report a no-op reload. Edit a colour blue to red and save: the socket push lands and the
 * screen turns red. Undo it back to blue and save, and a gate that only compares against the baseline would
 * report `reloaded instantly (0 update(s))` while the screen stays red.
 *
 * The gate compares the freshly compiled manifest against the install-time baseline, but the device is
 * ```
 *     device = baseline + every block ever installed into this app image (op-stream or native delta)
 * ```
 * and `HotSwanBlocks` has `install`/`installNative` but only a global `clear()`, so an individually installed
 * block must be tracked to be accounted for. After a revert the two halves the gate can see agree.
 *
 * These tests pin that second term and, just as hard, pin that it stays out of the way:
 *  - [iosUnaccountedInstallRefusalOrNull]: the decision, both directions;
 *  - [parseIosInstalledBlocks]: including the two payloads that would silently disarm it;
 *  - the `DaemonState` record's image scoping and self-heal;
 *  - and the whole [pushOpStreamReloadOverSocket] round trip against a loopback stand-in for the device:
 *    edit then revert, two edits then revert, partial revert, and app restarted in between.
 */
class IosStaleInstallRefusalTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  /**
   * A cold daemon, exactly as [HotReloadSessionCacheTest] and [IosContainerMemoTest] demand: `DaemonState`
   * is a JVM static, so without this one test's installed-block record is the next one's fixture.
   */
  @Before
  fun cold() {
    resetHotReloadDaemonStateForTesting()
  }

  private val home = "demo.Home()"
  private val detail = "demo.Detail()"

  // ───────────────────────────────────────────────────────────────────────────────────────────────────
  // 1. The decision: iosUnaccountedInstallRefusalOrNull
  // ───────────────────────────────────────────────────────────────────────────────────────────────────

  private fun nameOf(funKey: Int): String? =
    listOf(home, detail).firstOrNull { declKeyToFunKey(it) == funKey }

  @Test(timeout = 5_000)
  fun `a reverted key that is still installed refuses the zero-update fast path`() {
    val reason = iosUnaccountedInstallRefusalOrNull(
      live = IosInstalledBlocks(installedStreams = 1, distinctKeys = 1, topFunKeys = listOf(declKeyToFunKey(home))),
      remembered = setOf(home),
      changedReloadable = emptySet(),
      nameOfFunKey = ::nameOf,
    )
    assertNotNull("a revert over an installed block cannot be reported as up to date", reason)
    assertTrue("the refusal must NAME the composable still on screen, got: $reason", reason!!.contains(home))
    assertTrue("…and carry the stable head, got: $reason", reason.startsWith(IOS_STALE_INSTALL_REASON_HEAD))
  }

  @Test(timeout = 5_000)
  fun `the ordinary zero-update save with NOTHING installed stays the fast quiet no-op`() {
    // The over-refusal direction, and the one that would fail silently: it hands back the whole fast path
    // and nothing anywhere goes red. Pinned for every shape of "nothing is installed" there is.
    assertNull(
      "an app that reports an empty registry must keep the fast path",
      iosUnaccountedInstallRefusalOrNull(
        live = IosInstalledBlocks(installedStreams = 0, distinctKeys = 0),
        remembered = emptySet(),
        changedReloadable = emptySet(),
        nameOfFunKey = ::nameOf,
      ),
    )
    assertNull(
      "an app too old to answer 0x13, with this host having installed nothing, must keep the fast path",
      iosUnaccountedInstallRefusalOrNull(
        live = null,
        remembered = emptySet(),
        changedReloadable = emptySet(),
        nameOfFunKey = ::nameOf,
      ),
    )
  }

  @Test(timeout = 5_000)
  fun `the app's own EMPTY registry outranks anything this host remembers - the process scope`() {
    // The app restarted between the edit and the revert: the blocks went with the process, so a refusal
    // here would be pure cost: a relink buying a screen that is already correct. The app's count is
    // authoritative in this direction precisely because it is a fact about the image that is answering now.
    assertNull(
      iosUnaccountedInstallRefusalOrNull(
        live = IosInstalledBlocks(installedStreams = 0, distinctKeys = 0),
        remembered = setOf(home, detail),
        changedReloadable = emptySet(),
        nameOfFunKey = ::nameOf,
      ),
    )
  }

  @Test(timeout = 5_000)
  fun `an ordinary edit loop is never refused, however many keys are installed`() {
    // `changedReloadable` is measured against the install-time baseline, not the previous save, so every
    // still-edited declaration is in it on every save. That is why `installed - changed` is empty for the
    // whole of a normal session and non-empty for exactly one reason: a key went back to the baseline.
    assertNull(
      iosUnaccountedInstallRefusalOrNull(
        live = IosInstalledBlocks(
          installedStreams = 9,
          distinctKeys = 2,
          topFunKeys = listOf(declKeyToFunKey(home), declKeyToFunKey(detail)),
        ),
        remembered = setOf(home, detail),
        changedReloadable = setOf(home, detail),
        nameOfFunKey = ::nameOf,
      ),
    )
  }

  @Test(timeout = 5_000)
  fun `a PARTIAL revert is refused although the save still has something to push`() {
    val reason = iosUnaccountedInstallRefusalOrNull(
      live = IosInstalledBlocks(
        installedStreams = 4,
        distinctKeys = 2,
        topFunKeys = listOf(declKeyToFunKey(home), declKeyToFunKey(detail)),
      ),
      remembered = setOf(home, detail),
      changedReloadable = setOf(detail), // `home` was undone; this save reports `1 update(s)` and is green
      nameOfFunKey = ::nameOf,
    )
    assertNotNull("one of two edits undone still strands a block", reason)
    assertTrue("names the UNDONE key, got: $reason", reason!!.contains(home))
    assertFalse("must not accuse the key it IS re-sending, got: $reason", reason.contains(detail))
  }

  /**
   * A key the device has attested it is running at exactly this compile's fingerprint is accounted for,
   * even though this build is not re-sending it.
   *
   * The session overlay stops a still-live declaration from entering `changedReloadable`, so a repeated
   * edit does not re-push a body the app is already running. But `accountable ⊆ changed` is the invariant
   * both revert refusals rest on, so without this every overlay save would look like a revert and be
   * routed to a full leg.
   *
   * Arm 1 is the control: without it, simply never refusing would pass. No session proof means still a
   * revert; session proof means silent.
   *
   * It must hold for the device half too. `home` is in `topFunKeys`, so the second filter (over the keys
   * the app itself named) is exercised by the same call; a subtraction applied at the call sites would
   * leave that half firing.
   */
  @Test(timeout = 5_000)
  fun `a key proven live this session is accounted for, and without that proof the revert still refuses`() {
    val live = IosInstalledBlocks(
      installedStreams = 4,
      distinctKeys = 2,
      topFunKeys = listOf(declKeyToFunKey(home), declKeyToFunKey(detail)),
    )
    assertNotNull(
      "arm 1 — with no proof `home` is live this is the partial revert above, and it must still refuse",
      iosUnaccountedInstallRefusalOrNull(
        live = live,
        remembered = setOf(home, detail),
        changedReloadable = setOf(detail),
        nameOfFunKey = ::nameOf,
      ),
    )
    assertNull(
      "arm 2 — `home` is device-attested live at exactly this compile's fingerprint, so nothing is " +
        "stranded and nothing is being undone",
      iosUnaccountedInstallRefusalOrNull(
        live = live,
        remembered = setOf(home, detail),
        changedReloadable = setOf(detail),
        nameOfFunKey = ::nameOf,
        sessionLive = setOf(home),
      ),
    )
  }

  @Test(timeout = 5_000)
  fun `the DEVICE's own key list refuses a key this host never recorded`() {
    // The daemon died, or another session did the pushing: the host record is empty and only the app knows.
    val reason = iosUnaccountedInstallRefusalOrNull(
      live = IosInstalledBlocks(installedStreams = 3, distinctKeys = 1, topFunKeys = listOf(declKeyToFunKey(home))),
      remembered = emptySet(),
      changedReloadable = emptySet(),
      nameOfFunKey = ::nameOf,
    )
    assertNotNull("the app's own count is evidence even with no host record", reason)
    assertTrue("and it is still NAMED, got: $reason", reason!!.contains(home))
  }

  @Test(timeout = 5_000)
  fun `a key the DEVICE names is acted on even when its list is truncated`() {
    // The device truncates `installedTopN` at 10, which withholds keys; it does not cast doubt on the
    // ones it gave. Requiring a complete list before believing any of it would have discarded the app's
    // own evidence on exactly the sessions that have the most of it.
    val reason = iosUnaccountedInstallRefusalOrNull(
      live = IosInstalledBlocks(
        installedStreams = 40,
        distinctKeys = 12, // ...so ten more exist that the reply did not name
        topFunKeys = listOf(declKeyToFunKey(home)) + (1..9).toList(),
      ),
      remembered = emptySet(),
      changedReloadable = setOf(detail), // a save that is pushing, so only a named key can decide it
      nameOfFunKey = ::nameOf,
    )
    assertNotNull("a named key the save is not re-sending is stranded, truncation or not", reason)
    assertTrue("named, got: $reason", reason!!.contains(home))
  }

  @Test(timeout = 5_000)
  fun `a TRUNCATED device list still refuses a zero-update decision, by count`() {
    // The device truncates `installedTopN` at 10. A zero-update decision asserts that every declaration
    // equals the baseline, so an installed block it cannot name is still an installed block nothing in the
    // source justifies.
    val reason = iosUnaccountedInstallRefusalOrNull(
      live = IosInstalledBlocks(installedStreams = 30, distinctKeys = 12, topFunKeys = (1..10).toList()),
      remembered = emptySet(),
      changedReloadable = emptySet(),
      nameOfFunKey = ::nameOf,
    )
    assertNotNull("a count with no name is still decisive when nothing is being sent", reason)
    assertTrue("the reason must quote what the app reported, got: $reason", reason!!.contains("12"))
  }

  @Test(timeout = 5_000)
  fun `a device that NAMED every key it counted cannot accuse a task those keys are invisible to`() {
    // A reload task sees its own module plus its transitive dependencies and never the modules that
    // depend on it, so an upstream module's installed block is un-nameable here, and un-nameable is not
    // the same as unexplained. The device listed everything it counted (2 of 2), so the count is fully
    // accounted for by keys this manifest set does not declare, and the module those keys do belong to
    // is the one the IDE routes their revert to. Refusing here would relink on an ordinary module switch.
    assertNull(
      iosUnaccountedInstallRefusalOrNull(
        live = IosInstalledBlocks(
          installedStreams = 5,
          distinctKeys = 2,
          topFunKeys = listOf(declKeyToFunKey("other.Upstream()"), declKeyToFunKey("other.Sibling()")),
        ),
        remembered = emptySet(), // already restricted to accountable keys by the caller
        changedReloadable = emptySet(),
        nameOfFunKey = ::nameOf,
      ),
    )
    // ...and the boundary is the withholding, not the naming: one key short of a full list still refuses.
    assertNotNull(
      "a key the device counted but did not name is still un-explained",
      iosUnaccountedInstallRefusalOrNull(
        live = IosInstalledBlocks(
          installedStreams = 5,
          distinctKeys = 3,
          topFunKeys = listOf(declKeyToFunKey("other.Upstream()"), declKeyToFunKey("other.Sibling()")),
        ),
        remembered = emptySet(),
        changedReloadable = emptySet(),
        nameOfFunKey = ::nameOf,
      ),
    )
  }

  @Test(timeout = 5_000)
  fun `a TRUNCATED device list does NOT ground a save that is pushing`() {
    // The fail-open boundary, stated: on a reload that is delivering, an un-nameable key is not evidence
    // this reload can act on, and refusing there would ground the fast path over an undiagnosable count.
    assertNull(
      iosUnaccountedInstallRefusalOrNull(
        live = IosInstalledBlocks(installedStreams = 30, distinctKeys = 12, topFunKeys = (1..10).toList()),
        remembered = emptySet(),
        changedReloadable = setOf(home),
        nameOfFunKey = ::nameOf,
      ),
    )
  }

  // ───────────────────────────────────────────────────────────────────────────────────────────────────
  // 2. The read: parseIosInstalledBlocks, and the two payloads that would silently disarm the gate
  // ───────────────────────────────────────────────────────────────────────────────────────────────────

  /**
   * A `0x14` payload captured from a live simulator app. The shipped runtime already answers this frame,
   * which is why the host learns the installed set with no `hotswan-ios` change.
   */
  private val liveDevicePayload =
    """{"total":0,"tracked":0,"topN":[],"platform":"ios","reloadGeneration":43,"installedStreams":42,""" +
      """"installedKeys":2,"installedTopN":[{"funKey":-1999335974,"count":29},""" +
      """{"funKey":168400825,"count":13}],"containedCount":0}"""

  @Test(timeout = 5_000)
  fun `the real device payload parses into the installed set`() {
    val blocks = parseIosInstalledBlocks(liveDevicePayload)!!
    assertEquals(42L, blocks.installedStreams)
    assertEquals(2, blocks.distinctKeys)
    assertEquals(listOf(-1999335974, 168400825), blocks.topFunKeys)
  }

  @Test(timeout = 5_000)
  fun `reloadGeneration is NOT the installed signal - a fresh warm-restart image reports generation 1`() {
    // `IosReloadCrashBackstop.markReloadApplied()` is called by the warm-restart root restore
    // (`HotSwanReloadableRoot.kt`) as well as by every socket install. So a freshly warm-restarted app,
    // the state every full reload leaves behind, reports `reloadGeneration: 1` with an empty registry.
    // Keying the refusal on generation would refuse the honest zero-update after every full reload.
    val freshImage = """{"total":0,"tracked":0,"topN":[],"platform":"ios","reloadGeneration":1,""" +
      """"installedStreams":0,"installedKeys":0,"installedTopN":[],"containedCount":0}"""
    val blocks = parseIosInstalledBlocks(freshImage)!!
    assertEquals("the counter that matters counts INSTALLS", 0L, blocks.installedStreams)
    assertEquals(0, blocks.distinctKeys)
    assertNull(
      "a fresh warm-restart image must keep the fast path",
      iosUnaccountedInstallRefusalOrNull(blocks, setOf(home), emptySet(), ::nameOf),
    )
  }

  @Test(timeout = 5_000)
  fun `a runtime too old to carry the counters is UNKNOWN, never nothing-installed`() {
    // The `0x14` reply of a runtime that predates the iOS counters carries only the JVM schema. Defaulting
    // its absent `installedStreams` to 0 would turn "this app cannot tell me" into "this app says nothing
    // is installed", a fabricated all-clear that hands the silent-stale screen straight back.
    assertNull(parseIosInstalledBlocks("""{"total":0,"tracked":0,"topN":[]}"""))
    assertNull(parseIosInstalledBlocks("not json at all"))
    assertNull(parseIosInstalledBlocks("[1,2,3]"))
    // ...and an unknown answer must let the host record decide alone.
    assertNotNull(iosUnaccountedInstallRefusalOrNull(null, setOf(home), emptySet(), ::nameOf))
  }

  // ───────────────────────────────────────────────────────────────────────────────────────────────────
  // 3. The record: image scoping (the app-process half) and the self-heal
  // ───────────────────────────────────────────────────────────────────────────────────────────────────

  @Test(timeout = 5_000)
  fun `the record UNIONS across pushes, because installing one key leaves every other block alone`() {
    keepIosInstalledBlocks("/c", "0xaaa@base", setOf(home))
    keepIosInstalledBlocks("/c", "0xaaa@base", setOf(detail))
    assertEquals(setOf(home, detail), readIosInstalledBlocks("/c", "0xaaa@base"))
  }

  @Test(timeout = 5_000)
  fun `a record taken against a DIFFERENT image says nothing about the one now answering`() {
    // A reload image is a complete second Kotlin world with its own `HotSwanBlocks`. This is the scoping a
    // full reload self-heals through: it relinks, the app comes back on a new image, the record is silent.
    keepIosInstalledBlocks("/c", "0xaaa@base", setOf(home))
    assertEquals(emptySet<String>(), readIosInstalledBlocks("/c", "0xbbb@hotswanreload3"))
    // ...and a fresh push into that new image starts over rather than inheriting the old world's keys.
    keepIosInstalledBlocks("/c", "0xbbb@hotswanreload3", setOf(detail))
    assertEquals(setOf(detail), readIosInstalledBlocks("/c", "0xbbb@hotswanreload3"))
  }

  @Test(timeout = 5_000)
  fun `an absent image token is UNKNOWN, and keeps the record rather than discarding it`() {
    // The opposite fail direction from `iosImageMismatchOrNull`, deliberately: an unnecessary answer costs
    // one slow-but-correct reload, a missing one costs the silent-stale screen.
    keepIosInstalledBlocks("/c", null, setOf(home))
    assertEquals(setOf(home), readIosInstalledBlocks("/c", "0xaaa@base"))
    keepIosInstalledBlocks("/d", "0xaaa@base", setOf(home))
    assertEquals(setOf(home), readIosInstalledBlocks("/d", null))
  }

  @Test(timeout = 5_000)
  fun `each simulator's container is its own record`() {
    keepIosInstalledBlocks("/sim-a/Documents", "0xaaa@base", setOf(home))
    assertEquals(emptySet<String>(), readIosInstalledBlocks("/sim-b/Documents", "0xaaa@base"))
    assertEquals(setOf(home), readIosInstalledBlocks("/sim-a/Documents", "0xaaa@base"))
  }

  @Test(timeout = 5_000)
  fun `forget is the self-heal that bounds a stale record to ONE slow reload`() {
    keepIosInstalledBlocks("/c", "0xaaa@base", setOf(home))
    forgetIosInstalledBlocks("/c")
    assertEquals(emptySet<String>(), readIosInstalledBlocks("/c", "0xaaa@base"))
  }

  @Test(timeout = 5_000)
  fun `a proof that installed nothing writes nothing`() {
    keepIosInstalledBlocks("/c", "0xaaa@base", emptySet())
    keepIosInstalledBlocks("", "0xaaa@base", setOf(home))
    assertEquals(emptySet<String>(), readIosInstalledBlocks("/c", "0xaaa@base"))
  }

  // ───────────────────────────────────────────────────────────────────────────────────────────────────
  // 4. The whole round trip: pushOpStreamReloadOverSocket, edit then revert, against a loopback device
  // ───────────────────────────────────────────────────────────────────────────────────────────────────

  /**
   * A loopback stand-in for the KN device server that answers all three frame pairs the fast path uses:
   * `0x1B` push, `0x1D` health, and (the one these tests need) `0x13` stats. [statsJson] is swappable so a
   * test can model the app restarting between two reloads without restarting a thread.
   */
  private class FakeDevice(
    @Volatile var response: Messages.OpStreamReloadResponse,
    @Volatile var statsJson: String? = statsPayload(installedStreams = 0, installedKeys = 0),
    private val healthJson: String = CLEAN_HEALTH_JSON,
  ) : AutoCloseable {
    val server: ServerSocket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val statsReads = AtomicInteger(0)
    val port: Int get() = server.localPort

    /**
     * The `0x23` uninstall, answered only when a test sets it: requested funKeys to the `0x24` JSON. Null
     * models a runtime older than the frame, which every other test in this class is.
     */
    @Volatile var uninstall: ((IntArray) -> String)? = null

    @Volatile var lastUninstallPayload: ByteArray? = null
    val uninstallRequests = AtomicInteger(0)

    fun start() {
      thread(isDaemon = true, name = "fake-ios-device") {
        runCatching {
          while (!server.isClosed) {
            server.accept().use { socket ->
              val input = DataInputStream(socket.getInputStream())
              val type = input.readByte()
              val payload = ByteArray(input.readInt()).also { input.readFully(it) }
              val reply = when (type) {
                Protocol.FRAME_TYPE_OPSTREAM_RELOAD_REQUEST -> Protocol.encodeOpStreamReloadResponse(response)
                Protocol.FRAME_TYPE_IOS_UNINSTALL_REQUEST -> uninstall?.let { handler ->
                  uninstallRequests.incrementAndGet()
                  lastUninstallPayload = payload
                  uninstallResponseFrame(handler(uninstallKeysOf(payload)))
                }
                Protocol.FRAME_TYPE_IOS_RELOAD_HEALTH_REQUEST -> healthResponseFrame(healthJson)
                Protocol.FRAME_TYPE_STATS_REQUEST -> {
                  statsReads.incrementAndGet()
                  statsJson?.let(::statsResponseFrame)
                }

                else -> null
              }
              reply?.let {
                socket.getOutputStream().apply {
                  write(it)
                  flush()
                }
              }
            }
          }
        }
      }
    }

    override fun close() {
      runCatching { server.close() }
    }
  }

  private fun documentsFor(port: Int, image: String, name: String = "Documents"): File =
    File(tmp.newFolder(name), "Documents").apply {
      mkdirs()
      File(this, HOTSWAN_PORT_FILE_NAME).writeText("$port\n$IOS_PORT_FILE_IMAGE_PREFIX$image\n")
    }

  private fun sigOf(key: String): String = "sig-$key"

  private val stampSource: File by lazy { ManifestStampTestSupport.sourceFile(tmp.newFolder("stamp-src")) }

  /** A schema-v4 manifest: `key -> fingerprint`, every declaration covered and adapter-eligible. */
  private fun manifestOf(fingerprints: Map<String, String>): String {
    val comps = fingerprints.keys.joinToString(", ") {
      """{"funKey": ${declKeyToFunKey(it)}, "valueParamCount": 0, "ops": [1], "consts": []}"""
    }
    val rows = fingerprints.entries.joinToString(", ") { (key, fp) ->
      """{"key": "$key", "fp": "$fp", "covered": true, "sigFp": "${sigOf(key)}"}"""
    }
    val stamp = ManifestStampTestSupport.stampJson(listOf(stampSource))
    return """{"schemaVersion": 4, "count": ${fingerprints.size}, "build": $stamp, """ +
      """"composables": [$comps], "reloadableDecls": [$rows]}"""
  }

  /** The module dir a reload reads: manifest + adapter-subjects sibling + baseline shard. */
  private class Module(val manifest: File, val baseline: File)

  private var moduleSeq = 0

  private fun module(current: Map<String, String>, baseline: Map<String, String>): Module {
    val dir = tmp.newFolder("shared-${moduleSeq++}")
    val manifest = File(dir, "op-stream-manifest.json").apply { writeText(manifestOf(current)) }
    File(dir, ADAPTER_SUBJECTS_FILE_NAME)
      .writeText(current.keys.joinToString(prefix = "[", postfix = "]") { "\"$it\"" })
    val rows = LinkedHashMap<String, String>(baseline).apply {
      for (key in baseline.keys) put(BASELINE_SIGNATURE_KEY_PREFIX + key, sigOf(key))
    }
    val shard = File(dir, BASELINE_SHARD_FILE_NAME).apply { writeText(EmittedClassFingerprint.serialize(rows)) }
    return Module(manifest, shard)
  }

  /**
   * A module directory whose manifest and baseline shard are rewritten in place, so one module can be
   * edited across several saves the way a real one is, which is what the cross-module tests need (a
   * fresh folder per save would give each save its own module).
   */
  private inner class LiveModule(name: String) {
    val dir: File = tmp.newFolder(name)
    val manifest: File = File(dir, "op-stream-manifest.json")
    val baseline: File = File(dir, BASELINE_SHARD_FILE_NAME)

    fun write(current: Map<String, String>, baselineFingerprints: Map<String, String>): LiveModule {
      manifest.writeText(manifestOf(current))
      File(dir, ADAPTER_SUBJECTS_FILE_NAME)
        .writeText(current.keys.joinToString(prefix = "[", postfix = "]") { "\"$it\"" })
      val rows = LinkedHashMap<String, String>(baselineFingerprints).apply {
        for (key in baselineFingerprints.keys) put(BASELINE_SIGNATURE_KEY_PREFIX + key, sigOf(key))
      }
      baseline.writeText(EmittedClassFingerprint.serialize(rows))
      return this
    }
  }

  private fun reload(module: Module, documents: File, note: (String) -> Unit = {}): OpStreamPushResult =
    reload(module.manifest, module.baseline, documents, note = note)

  private fun reload(
    manifest: File,
    baseline: File,
    documents: File,
    dependencyManifests: List<File> = emptyList(),
    note: (String) -> Unit = {},
  ): OpStreamPushResult =
    pushOpStreamReloadOverSocket(
      documents = documents,
      manifestFile = manifest,
      dependencyManifestFiles = dependencyManifests,
      buildId = "b",
      pluginVersion = "v",
      baselineFile = baseline,
      udid = "SIM-A",
      connectTimeoutMs = 800,
      readTimeoutMs = 1500,
      note = note,
    )

  /** Rewrite the port file this container publishes: the app coming back on a new Kotlin image. */
  private fun File.publish(port: Int, image: String) {
    File(this, HOTSWAN_PORT_FILE_NAME).writeText("$port\n$IOS_PORT_FILE_IMAGE_PREFIX$image\n")
  }

  @Test(timeout = 30_000)
  fun `edit then revert does not report reloaded instantly over the abandoned edit`() {
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")

      // 1. Blue to red. The manifest moves away from the baseline, the push lands, the screen turns red.
      val edited = reload(module(mapOf(home to "red"), mapOf(home to "blue")), documents)
      assertTrue("the edit must take the socket fast path, got $edited", edited is OpStreamPushResult.Applied)
      device.statsJson = statsPayload(installedStreams = 1, installedKeys = 1, topFunKeys = listOf(declKeyToFunKey(home)))

      // 2. Red to blue. Manifest == baseline again, so the gate has nothing to send, yet the installed
      //    block keeps the screen red.
      val reverted = reload(module(mapOf(home to "blue"), mapOf(home to "blue")), documents)
      assertTrue("a revert must NOT be reported as instantly reloaded, got $reverted", reverted is OpStreamPushResult.NotApplicable)
      val reason = (reverted as OpStreamPushResult.NotApplicable).reason
      assertTrue("the refusal must name the composable still on screen, got: $reason", reason.contains(home))
      assertTrue("…with the stable head, got: $reason", reason.startsWith(IOS_STALE_INSTALL_REASON_HEAD))
      // A live app that answered is not silence: this must never buy a `simctl` state query.
      assertFalse("the app replied; this is not an unreachable simulator", reverted.appUnreachable)
      // ...and it must route to the full reload on both legs, which is the automatic remedy: the relink
      // re-delivers the framework, so the compiled (blue) body is what renders again.
      assertEquals(FastDecision.FALLBACK, fastPathDecision(reverted, fastPathOnly = true))
      assertEquals(FastDecision.COPY, fastPathDecision(reverted, fastPathOnly = false))
    }
  }

  @Test(timeout = 30_000)
  fun `the refusal costs exactly ONE reload - the next save is the quiet fast path again`() {
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      reload(module(mapOf(home to "red"), mapOf(home to "blue")), documents)
      device.statsJson = statsPayload(installedStreams = 1, installedKeys = 1, topFunKeys = listOf(declKeyToFunKey(home)))
      assertTrue(reload(module(mapOf(home to "blue"), mapOf(home to "blue")), documents) is OpStreamPushResult.NotApplicable)

      // The full reload the refusal bought has now relinked and re-delivered: the app is back on a fresh
      // image with an empty registry. Nothing may accuse the next save.
      device.statsJson = statsPayload(installedStreams = 0, installedKeys = 0)
      val next = reload(module(mapOf(home to "blue"), mapOf(home to "blue")), documentsFor(device.port, "0xccc@reload1", name = "after"))
      assertEquals(OpStreamPushResult.Applied(installedCount = 0, port = device.port, pushedCount = 0), next)
    }
  }

  @Test(timeout = 30_000)
  fun `the record is dropped AT the refusal, so an app that cannot be asked is accused only once`() {
    // The bound that does not depend on the device answering anything. With a runtime too old for `0x13`
    // the host record is the only witness, so unless the refusal retires it, every later save in the
    // session would relink again over a screen the first full reload already put right.
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1), statsJson = null).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      reload(module(mapOf(home to "red"), mapOf(home to "blue")), documents)
      assertTrue(reload(module(mapOf(home to "blue"), mapOf(home to "blue")), documents) is OpStreamPushResult.NotApplicable)
      assertEquals(
        "the second save must be the quiet fast path — same app, same image, nothing new to say",
        OpStreamPushResult.Applied(installedCount = 0, port = device.port, pushedCount = 0),
        reload(module(mapOf(home to "blue"), mapOf(home to "blue")), documents),
      )
    }
  }

  @Test(timeout = 30_000)
  fun `a key installed TWO edits ago is still refused when everything is reverted`() {
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      // Edit 1: Home only. Edit 2: Home and Detail. `changedReloadable` is measured against the baseline,
      // so Home rides along again and the record must union rather than replace.
      reload(module(mapOf(home to "red", detail to "d0"), mapOf(home to "blue", detail to "d0")), documents)
      reload(module(mapOf(home to "red", detail to "d1"), mapOf(home to "blue", detail to "d0")), documents)
      device.statsJson = statsPayload(
        installedStreams = 3,
        installedKeys = 2,
        topFunKeys = listOf(declKeyToFunKey(home), declKeyToFunKey(detail)),
      )

      val reverted = reload(module(mapOf(home to "blue", detail to "d0"), mapOf(home to "blue", detail to "d0")), documents)
      assertTrue("both keys are stranded, got $reverted", reverted is OpStreamPushResult.NotApplicable)
      val reason = (reverted as OpStreamPushResult.NotApplicable).reason
      assertTrue("names the key from the FIRST edit, got: $reason", reason.contains(home))
      assertTrue("…and the key from the second, got: $reason", reason.contains(detail))
    }
  }

  @Test(timeout = 30_000)
  fun `a PARTIAL revert is refused on the push path, which the zero-update branch never reaches`() {
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 2)).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      reload(module(mapOf(home to "red", detail to "d1"), mapOf(home to "blue", detail to "d0")), documents)
      device.statsJson = statsPayload(
        installedStreams = 2,
        installedKeys = 2,
        topFunKeys = listOf(declKeyToFunKey(home), declKeyToFunKey(detail)),
      )

      // Undo Home, keep Detail. The gate still has Detail to push, so this save would report `1 update(s)`
      // and be green, while Home's block stays installed and Home's screen stays wrong.
      val partial = reload(module(mapOf(home to "blue", detail to "d1"), mapOf(home to "blue", detail to "d0")), documents)
      assertTrue("a partial revert strands a block too, got $partial", partial is OpStreamPushResult.NotApplicable)
      assertTrue(
        "names the UNDONE key, got: ${(partial as OpStreamPushResult.NotApplicable).reason}",
        partial.reason.contains(home),
      )
    }
  }

  @Test(timeout = 30_000)
  fun `an install the DEVICE reverted is never recorded, so it cannot accuse a later save`() {
    // `IosHealthVerdict.Reverted` means the app accepted the install and then threw it away: the compiled
    // body is what renders, so the screen already agrees with a source that is back at the baseline. That
    // push became a `Failed` and relinked; recording it would make the next honest zero-update pay again.
    val revertedLedger = """{"containedCount":0,"reloadGeneration":4,"revertedCount":1,""" +
      """"lastRevertedAt":${System.currentTimeMillis() + 60_000},"lastRevertedKey":"funKey=1"}"""
    FakeDevice(
      Messages.OpStreamReloadResponse.Ok(installedCount = 1),
      statsJson = null, // an app that cannot be asked, so only the host record could speak
      healthJson = revertedLedger,
    ).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      val push = reload(module(mapOf(home to "red"), mapOf(home to "blue")), documents)
      assertTrue("a device-side revert must be a failure, got $push", push is OpStreamPushResult.Failed)
      assertEquals(
        "nothing is installed, so the next save must stay the quiet no-op",
        OpStreamPushResult.Applied(installedCount = 0, port = device.port, pushedCount = 0),
        reload(module(mapOf(home to "blue"), mapOf(home to "blue")), documents),
      )
    }
  }

  @Test(timeout = 30_000)
  fun `an app RESTARTED between the edit and the revert keeps the fast path - a refusal would be pure cost`() {
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      reload(module(mapOf(home to "red"), mapOf(home to "blue")), documents)
      // The app was killed and relaunched: same image token in its port file, but a brand new process whose
      // `HotSwanBlocks` holds nothing. The app's own zero is what says so.
      device.statsJson = statsPayload(installedStreams = 0, installedKeys = 0)

      val reverted = reload(module(mapOf(home to "blue"), mapOf(home to "blue")), documents)
      assertEquals(
        "nothing is installed, so the revert is already on screen — this must stay the quiet no-op",
        OpStreamPushResult.Applied(installedCount = 0, port = device.port, pushedCount = 0),
        reverted,
      )
    }
  }

  @Test(timeout = 30_000)
  fun `the ORDINARY zero-update save spends the read but never refuses`() {
    // A save that genuinely changes nothing against an app that has never been instant-reloaded stays
    // the quiet no-op.
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { device ->
      device.start()
      val result = reload(
        module(mapOf(home to "blue"), mapOf(home to "blue")),
        documentsFor(device.port, "0xaaa@base"),
      )
      assertEquals(OpStreamPushResult.Applied(installedCount = 0, port = device.port, pushedCount = 0), result)
    }
  }

  @Test(timeout = 30_000)
  fun `an ordinary EDIT LOOP buys no stats round trip - only the first save, whose record is empty, asks`() {
    // The push path's cost contract, both halves. A daemon with no record cannot speak, so its first save
    // asks the device once (without it, a partial revert that predates this daemon goes out green; see
    // the daemon-restart test below). From then on `accountable ⊆ changed` holds for the whole edit loop,
    // because `changedReloadable` is measured against the baseline and a still-edited key is in it every
    // time, so no further socket is opened. Pinned, because a regression in either direction is silent.
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      reload(module(mapOf(home to "red"), mapOf(home to "blue")), documents)
      assertEquals("the first save, with an empty record, asks the device exactly once", 1, device.statsReads.get())
      reload(module(mapOf(home to "crimson"), mapOf(home to "blue")), documents)
      reload(module(mapOf(home to "scarlet"), mapOf(home to "blue")), documents)
      assertEquals("…and the edit loop after it pays nothing", 1, device.statsReads.get())
    }
  }

  // ───────────────────────────────────────────────────────────────────────────────────────────────────
  // 5. What this task can see: the record is per app container, the task is per module
  // ───────────────────────────────────────────────────────────────────────────────────────────────────

  @Test(timeout = 30_000)
  fun `an edit in ANOTHER module is not a revert, however much the shared record remembers`() {
    // A two-module app: `:app:shared` depends on `:app:ui-components`, the IDE routes each save to the
    // owning module of the edited file, and both tasks reload the same app container. `ui-components`'
    // manifest set cannot contain `shared`'s declarations, so `shared`'s installed block is permanently
    // absent from its `changedReloadable`, and that must not read as a revert.
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      val components = LiveModule("ui-components")
      val shared = LiveModule("shared")

      // 1. Edit the screen in `shared` (its task also carries the dependency's manifest).
      components.write(mapOf(detail to "d0"), mapOf(detail to "d0"))
      shared.write(mapOf(home to "red"), mapOf(home to "blue"))
      val screen = reload(shared.manifest, shared.baseline, documents, listOf(components.manifest))
      assertTrue("the screen edit takes the fast path, got $screen", screen is OpStreamPushResult.Applied)
      device.statsJson = statsPayload(
        installedStreams = 1,
        installedKeys = 1,
        topFunKeys = listOf(declKeyToFunKey(home)),
      )
      val readsAfterFirst = device.statsReads.get()

      // 2. ...then edit a component in `ui-components`, which the IDE routes to its task. `Home` is invisible
      //    here: not in this manifest set, so not in this gate's changed set, and not this task's to judge.
      components.write(mapOf(detail to "d1"), mapOf(detail to "d0"))
      val component = reload(components.manifest, components.baseline, documents)
      assertTrue(
        "an upstream module's live edit must not be read as this module's revert, got $component",
        component is OpStreamPushResult.Applied,
      )
      assertEquals(
        "…and it must not even buy the round trip that would have to be interpreted",
        readsAfterFirst,
        device.statsReads.get(),
      )

      // 3. ...and switching back is free too: `changedReloadable` is baseline-relative, so the component's
      //    still-live edit rides along in `shared`'s set and accounts for the block its own task installed.
      //    (Two keys ride along, so the fake must acknowledge two; `verifyPushLanded` counts them.)
      device.response = Messages.OpStreamReloadResponse.Ok(installedCount = 2)
      shared.write(mapOf(home to "crimson"), mapOf(home to "blue"))
      val back = reload(shared.manifest, shared.baseline, documents, listOf(components.manifest))
      assertTrue("switching back must stay on the fast path, got $back", back is OpStreamPushResult.Applied)
      assertEquals(readsAfterFirst, device.statsReads.get())
    }
  }

  @Test(timeout = 30_000)
  fun `a module that CAN see the key still refuses its revert - the narrowing gives up nothing that routes here`() {
    // The other side, and the reason the intersection is not a hole: the IDE routes a file's revert to the
    // file's own module, whose manifest set declares it by construction. So the save that undoes an edit is
    // always judged by a task that can name it, even when a different module's task did the push.
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      val components = LiveModule("ui-components")
      val shared = LiveModule("shared")

      // `shared`'s task pushes the component's key, because its set is transitively closed over it.
      components.write(mapOf(detail to "d1"), mapOf(detail to "d0"))
      shared.write(mapOf(home to "blue"), mapOf(home to "blue"))
      assertTrue(reload(shared.manifest, shared.baseline, documents, listOf(components.manifest)) is OpStreamPushResult.Applied)
      device.statsJson = statsPayload(
        installedStreams = 1,
        installedKeys = 1,
        topFunKeys = listOf(declKeyToFunKey(detail)),
      )

      // The user undoes the component and saves; the IDE routes that to `ui-components`, which declares it.
      components.write(mapOf(detail to "d0"), mapOf(detail to "d0"))
      val reverted = reload(components.manifest, components.baseline, documents)
      assertTrue("a revert must be caught by the module that owns the file, got $reverted", reverted is OpStreamPushResult.NotApplicable)
      assertTrue(
        "…and named, got: ${(reverted as OpStreamPushResult.NotApplicable).reason}",
        reverted.reason.contains(detail),
      )
    }
  }

  @Test(timeout = 30_000)
  fun `a DEAD app on the PUSH path keeps appUnreachable, because the record may not answer for silence`() {
    // The unreachable-app property, on the branch that has no liveness probe of its own. `installedBlocks`
    // is the first wire contact here and a dead app answers it with null. The host record alone would then
    // claim "...but the app is still running" about an app that is not, and without `appUnreachable` the
    // caller cannot ask `simctl` whether the simulator is Shutdown and name "boot it".
    val dead = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
    val documents = documentsFor(dead, "0xaaa@base", name = "dead-push")
    keepIosInstalledBlocks(documents.absolutePath, "0xaaa@base", setOf(home))
    // `home` is reverted (== baseline) while `detail` is still edited, so this save does push (the push
    // path, not the zero-update branch) and the record names a key it is not re-sending.
    val result = reload(
      module(mapOf(home to "blue", detail to "d1"), mapOf(home to "blue", detail to "d0")),
      documents,
    )
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
    val reason = (result as OpStreamPushResult.NotApplicable).reason
    assertFalse(
      "a silent device must not be described as a running one, got: $reason",
      reason.startsWith(IOS_STALE_INSTALL_REASON_HEAD),
    )
    assertTrue("…it is silence, and the caller must be able to ask about the simulator, got: $reason", result.appUnreachable)
  }

  @Test(timeout = 30_000)
  fun `a daemon that RESTARTED still catches a partial revert - an empty record asks the device`() {
    // Without the empty-record read the push path would never contact the device, so a revert that
    // predates this daemon would go out green while the reverted screen kept the abandoned edit.
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      reload(module(mapOf(home to "red", detail to "d1"), mapOf(home to "blue", detail to "d0")), documents)
      device.statsJson = statsPayload(
        installedStreams = 2,
        installedKeys = 2,
        topFunKeys = listOf(declKeyToFunKey(home), declKeyToFunKey(detail)),
      )
      // The Gradle daemon restarts: `DaemonState` is a JVM static, so the record goes with it.
      resetHotReloadDaemonStateForTesting()

      // Undo `home`, keep `detail`. Only the device can say that `home`'s block is still installed.
      val partial = reload(
        module(mapOf(home to "blue", detail to "d1"), mapOf(home to "blue", detail to "d0")),
        documents,
      )
      assertTrue("a record-less daemon must ask the device, got $partial", partial is OpStreamPushResult.NotApplicable)
      assertTrue(
        "names the UNDONE key, got: ${(partial as OpStreamPushResult.NotApplicable).reason}",
        partial.reason.contains(home),
      )
    }
  }

  @Test(timeout = 30_000)
  fun `the record cannot accuse the IMAGE that replaced the one it was taken against`() {
    // Image scoping, driven through the production call sites rather than the two `DaemonState`
    // functions directly, so nulling the `imageId` argument at either site fails here. A reload image is
    // a complete second Kotlin world with its own `HotSwanBlocks`, so keys installed into the old one
    // describe a registry that no longer exists.
    FakeDevice(
      Messages.OpStreamReloadResponse.Ok(installedCount = 1),
      statsJson = null, // an app too old to answer 0x13, so only the record could speak
    ).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      assertTrue(reload(module(mapOf(home to "red"), mapOf(home to "blue")), documents) is OpStreamPushResult.Applied)

      // The full reload relinked and the app came back on a new image: same container, new Kotlin world.
      documents.publish(device.port, "0xbbb@hotswanreload1")
      assertEquals(
        "a record taken against the previous image must not refuse the one now answering",
        OpStreamPushResult.Applied(installedCount = 0, port = device.port, pushedCount = 0),
        reload(module(mapOf(home to "blue"), mapOf(home to "blue")), documents),
      )
    }
  }

  @Test(timeout = 30_000)
  fun `one module's ordinary save must not erase another module's evidence`() {
    // Why the drop is conditional. The record is keyed per app container while accountability is per
    // module, so a task that passes the zero-update branch has not established that nothing is installed,
    // only that nothing it can account for is. Dropping unconditionally would let an upstream module's
    // ordinary save wipe the downstream key, and the owning module's later revert would pass silently.
    //
    // Driven with a runtime too old to answer `0x13`, because that is where it bites: current runtimes
    // self-heal (the unconditional stats read re-derives the keys from the app), and the host record
    // exists precisely to speak for the ones that cannot.
    FakeDevice(
      Messages.OpStreamReloadResponse.Ok(installedCount = 1),
      statsJson = null,
    ).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")

      // The owning module installs its key.
      assertTrue(reload(module(mapOf(home to "red"), mapOf(home to "blue")), documents) is OpStreamPushResult.Applied)
      assertEquals(setOf(home), readIosInstalledBlocks(documents.absolutePath, "0xaaa@base"))

      // A different module now takes an ordinary zero-update save. It declares none of the installed
      // keys, so it passes - and must leave the record alone.
      val otherModule = module(mapOf(detail to "x"), mapOf(detail to "x"))
      assertEquals(
        OpStreamPushResult.Applied(installedCount = 0, port = device.port, pushedCount = 0),
        reload(otherModule, documents),
      )
      assertEquals(
        "an unaccountable pass is not proof that nothing is installed - the record must survive",
        setOf(home),
        readIosInstalledBlocks(documents.absolutePath, "0xaaa@base"),
      )

      // ...so the owning module's revert is still caught, by name, instead of passing silently.
      val refusal = reload(module(mapOf(home to "blue"), mapOf(home to "blue")), documents)
      assertTrue(
        "the revert must still be refused after the other module's save, got $refusal",
        refusal is OpStreamPushResult.NotApplicable && refusal.reason.startsWith(IOS_STALE_INSTALL_REASON_HEAD),
      )
    }
  }

  @Test(timeout = 30_000)
  fun `the PRODUCTION default performs the 0x13 read - no test injects it`() {
    // Production calls `pushOpStreamReloadOverSocket` with the default `installedBlocks`, so replacing that
    // default with `{ null }` must not stay green. Every test in this class drives the shipped default;
    // this one makes the dependency explicit by flipping only the app's answer and requiring the outcome
    // to follow it.
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      // No host record at all: the decision can only come from the wire.
      device.statsJson = statsPayload(installedStreams = 4, installedKeys = 1, topFunKeys = listOf(declKeyToFunKey(home)))
      val refused = reload(module(mapOf(home to "blue"), mapOf(home to "blue")), documents)
      assertTrue("the app said a block is installed, got $refused", refused is OpStreamPushResult.NotApplicable)
      assertTrue("the read really happened", device.statsReads.get() > 0)

      device.statsJson = statsPayload(installedStreams = 0, installedKeys = 0)
      val allowed = reload(module(mapOf(home to "blue"), mapOf(home to "blue")), documentsFor(device.port, "0xaaa@base", name = "clean"))
      assertEquals(OpStreamPushResult.Applied(installedCount = 0, port = device.port, pushedCount = 0), allowed)
    }
  }

  @Test(timeout = 30_000)
  fun `a runtime that does not answer 0x13 still has the revert caught by the host record`() {
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1), statsJson = null).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      reload(module(mapOf(home to "red"), mapOf(home to "blue")), documents)
      val reverted = reload(module(mapOf(home to "blue"), mapOf(home to "blue")), documents)
      assertTrue("the host record is the fall-back witness, got $reverted", reverted is OpStreamPushResult.NotApplicable)
      assertTrue(
        "still named, got: ${(reverted as OpStreamPushResult.NotApplicable).reason}",
        reverted.reason.contains(home),
      )
    }
  }

  @Test(timeout = 30_000)
  fun `a DEAD app is reported as a dead app, not as a stale install`() {
    // Ordering: the contact probe runs before this refusal on purpose. A stale port file over a closed
    // app must keep saying so; mis-reporting it as a revert would send the user hunting an edit,
    // and it would lose `appUnreachable`, the one flag the caller spends its `simctl` state query on.
    val dead = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
    val documents = documentsFor(dead, "0xaaa@base", name = "gone")
    keepIosInstalledBlocks(documents.absolutePath, "0xaaa@base", setOf(home))
    val result = reload(module(mapOf(home to "blue"), mapOf(home to "blue")), documents)
    assertTrue("expected NotApplicable, got $result", result is OpStreamPushResult.NotApplicable)
    assertTrue(
      "a dead app must be named as one, got: ${(result as OpStreamPushResult.NotApplicable).reason}",
      result.reason.contains("not listening"),
    )
    assertTrue("…and recorded as silence, so the caller can ask about the simulator", result.appUnreachable)
  }

  // ───────────────────────────────────────────────────────────────────────────────────────────────────
  // 6. The uninstall: the revert settled on the device instead of by the full reload
  // ───────────────────────────────────────────────────────────────────────────────────────────────────

  /** A device registry that drops what it is asked to and reports what is left, like `HotSwanBlocks`. */
  private fun FakeDevice.withRegistry(vararg installed: Int, literalsDropped: Int? = null): LinkedHashSet<Int> {
    val registry = LinkedHashSet(installed.toList())
    val drop = literalsDropped?.let { ",\"literalsDropped\":$it" }.orEmpty()
    uninstall = { keys ->
      val gone = keys.filter { registry.remove(it) }
      """{"ok":true,"imageId":"0xaaa@base","uninstalled":$gone,"discarded":[],"live":${registry.toList()}$drop}"""
    }
    return registry
  }

  @Test(timeout = 30_000)
  fun `edit then revert puts the compiled body back on the device, with no full reload`() {
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      assertTrue(reload(module(mapOf(home to "red"), mapOf(home to "blue")), documents) is OpStreamPushResult.Applied)
      val registry = device.withRegistry(declKeyToFunKey(home))
      device.statsJson = statsPayload(installedStreams = 1, installedKeys = 1, topFunKeys = listOf(declKeyToFunKey(home)))

      val notes = ArrayList<String>()
      val reverted = reload(module(mapOf(home to "blue"), mapOf(home to "blue")), documents, note = { notes += it })
      assertTrue("a settled revert is an instant reload, got $reverted", reverted is OpStreamPushResult.Applied)
      assertEquals("one composable changed on screen", 1, (reverted as OpStreamPushResult.Applied).installedCount)
      assertTrue("…by an uninstall, which the success line must not report as an unconfirmed install", reverted.settledByUninstall)
      assertTrue("the device dropped the block", registry.isEmpty())
      assertTrue("the note names what went back, got $notes", notes.any { "back on their compiled bodies" in it && home in it })
      assertTrue(
        "the host's record no longer claims the key",
        home !in readIosInstalledBlocks(documents.absolutePath, "0xaaa@base"),
      )

      // The stats counters only grow, so they still name `home`. The complete registry answers for them: the
      // next zero-update save is the quiet no-op, not a refusal.
      val again = reload(module(mapOf(home to "blue"), mapOf(home to "blue")), documents)
      assertTrue("the next save must not be refused over history, got $again", again is OpStreamPushResult.Applied)
      assertEquals(0, (again as OpStreamPushResult.Applied).installedCount)
      assertFalse("nothing moved, so this is the ordinary zero-update result", again.settledByUninstall)
    }
  }

  @Test(timeout = 30_000)
  fun `a key an uninstall already put back no longer refuses the next edit's push`() {
    // After a revert settled by uninstall, the stats frame still names the key (its counters only grow); the push
    // path must not take that as a block the app runs and refuse the next edit of another composable.
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      val edited = reload(module(mapOf(home to "red", detail to "d0"), mapOf(home to "blue", detail to "d0")), documents)
      assertTrue("the first edit takes the push, got $edited", edited is OpStreamPushResult.Applied)
      val registry = device.withRegistry(declKeyToFunKey(home))
      device.statsJson = statsPayload(installedStreams = 1, installedKeys = 1, topFunKeys = listOf(declKeyToFunKey(home)))
      val reverted = reload(module(mapOf(home to "blue", detail to "d0"), mapOf(home to "blue", detail to "d0")), documents)
      assertTrue("the revert settles by uninstall, got $reverted", (reverted as? OpStreamPushResult.Applied)?.settledByUninstall == true)
      assertTrue(registry.isEmpty())

      val asked = device.uninstallRequests.get()
      val next = reload(module(mapOf(home to "blue", detail to "d1"), mapOf(home to "blue", detail to "d0")), documents)
      assertTrue("an edit after a settled revert takes the push, got $next", next is OpStreamPushResult.Applied)
      assertEquals(1, (next as OpStreamPushResult.Applied).installedCount)
      assertEquals("the registry is read once", asked + 1, device.uninstallRequests.get())
      assertEquals("and asked to drop nothing", 0, uninstallKeysOf(checkNotNull(device.lastUninstallPayload)).size)
    }
  }

  @Test(timeout = 30_000)
  fun `a remembered key the registry does not run leaves the record and the push goes on`() {
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      reload(module(mapOf(home to "red", detail to "d0"), mapOf(home to "blue", detail to "d0")), documents)
      assertTrue(home in readIosInstalledBlocks(documents.absolutePath, "0xaaa@base"))
      // The app no longer runs home's block; its stats still name it.
      device.withRegistry()
      device.statsJson = statsPayload(installedStreams = 1, installedKeys = 1, topFunKeys = listOf(declKeyToFunKey(home)))
      val next = reload(module(mapOf(home to "blue", detail to "d1"), mapOf(home to "blue", detail to "d0")), documents)
      assertTrue("got $next", next is OpStreamPushResult.Applied)
      assertEquals("the registry was read", 1, device.uninstallRequests.get())
      assertFalse("the record stops claiming it", home in readIosInstalledBlocks(documents.absolutePath, "0xaaa@base"))
    }
  }

  @Test(timeout = 30_000)
  fun `with the uninstall off, the registry is not asked and the refusal stays`() {
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      reload(module(mapOf(home to "red", detail to "d0"), mapOf(home to "blue", detail to "d0")), documents)
      device.withRegistry()
      device.statsJson = statsPayload(installedStreams = 1, installedKeys = 1, topFunKeys = listOf(declKeyToFunKey(home)))
      System.setProperty("hotswan.test.iosUninstall", "false")
      try {
        val next = reload(module(mapOf(home to "blue", detail to "d1"), mapOf(home to "blue", detail to "d0")), documents)
        assertTrue("got $next", next is OpStreamPushResult.NotApplicable)
        assertEquals(0, device.uninstallRequests.get())
      } finally {
        System.clearProperty("hotswan.test.iosUninstall")
      }
    }
  }

  @Test(timeout = 30_000)
  fun `a key the registry still runs keeps the push path's refusal`() {
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 2)).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      reload(module(mapOf(home to "red", detail to "d1"), mapOf(home to "blue", detail to "d0")), documents)
      val registry = device.withRegistry(declKeyToFunKey(home), declKeyToFunKey(detail))
      device.statsJson = statsPayload(
        installedStreams = 2,
        installedKeys = 2,
        topFunKeys = listOf(declKeyToFunKey(home), declKeyToFunKey(detail)),
      )
      val partial = reload(module(mapOf(home to "blue", detail to "d1"), mapOf(home to "blue", detail to "d0")), documents)
      assertTrue("home still runs its block, got $partial", partial is OpStreamPushResult.NotApplicable)
      assertTrue((partial as OpStreamPushResult.NotApplicable).reason.contains(home))
      assertEquals("the read dropped nothing", setOf(declKeyToFunKey(home), declKeyToFunKey(detail)), registry)
    }
  }

  @Test(timeout = 30_000)
  fun `a registry that still names the key keeps the full reload`() {
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      assertTrue(reload(module(mapOf(home to "red"), mapOf(home to "blue")), documents) is OpStreamPushResult.Applied)
      device.uninstall = { """{"ok":true,"imageId":"0xaaa@base","uninstalled":[],"discarded":[],"live":[${declKeyToFunKey(home)}]}""" }
      device.statsJson = statsPayload(installedStreams = 1, installedKeys = 1, topFunKeys = listOf(declKeyToFunKey(home)))
      val reverted = reload(module(mapOf(home to "blue"), mapOf(home to "blue")), documents)
      assertTrue("an unproven uninstall must not skip the full reload, got $reverted", reverted is OpStreamPushResult.NotApplicable)
      assertTrue((reverted as OpStreamPushResult.NotApplicable).reason.startsWith(IOS_STALE_INSTALL_REASON_HEAD))
    }
  }

  @Test(timeout = 30_000)
  fun `the OFF arm never sends the uninstall and keeps the refusal`() {
    System.setProperty("hotswan.test.iosUninstall", "false")
    try {
      FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { device ->
        device.start()
        val documents = documentsFor(device.port, "0xaaa@base")
        assertTrue(reload(module(mapOf(home to "red"), mapOf(home to "blue")), documents) is OpStreamPushResult.Applied)
        device.withRegistry(declKeyToFunKey(home))
        device.statsJson = statsPayload(installedStreams = 1, installedKeys = 1, topFunKeys = listOf(declKeyToFunKey(home)))
        val reverted = reload(module(mapOf(home to "blue"), mapOf(home to "blue")), documents)
        assertTrue(reverted is OpStreamPushResult.NotApplicable)
        assertEquals("the kill switch must not reach the wire", 0, device.uninstallRequests.get())
      }
    } finally {
      System.clearProperty("hotswan.test.iosUninstall")
    }
  }

  private companion object {

    /** A `0x24` reply frame around [json]. */
    fun uninstallResponseFrame(json: String): ByteArray {
      val payload = json.toByteArray(Charsets.UTF_8)
      return java.nio.ByteBuffer.allocate(5 + payload.size)
        .put(Protocol.FRAME_TYPE_IOS_UNINSTALL_RESPONSE).putInt(payload.size).put(payload).array()
    }

    /** The funKeys of a `0x23` payload: `[imageLen:2][image][count:4][funKey:4]*`. */
    fun uninstallKeysOf(payload: ByteArray): IntArray {
      val buffer = java.nio.ByteBuffer.wrap(payload)
      buffer.position(2 + buffer.getShort().toInt())
      return IntArray(buffer.getInt()) { buffer.getInt() }
    }

    /** A `0x14` payload in the KN `IosAgentDrivingHandler.buildStatsJson` shape. */
    fun statsPayload(installedStreams: Long, installedKeys: Int, topFunKeys: List<Int> = emptyList()): String {
      val top = topFunKeys.joinToString(",") { """{"funKey":$it,"count":1}""" }
      return """{"total":0,"tracked":0,"topN":[],"platform":"ios","reloadGeneration":${installedStreams + 1},""" +
        """"installedStreams":$installedStreams,"installedKeys":$installedKeys,""" +
        """"installedTopN":[$top],"containedCount":0}"""
    }
  }

  // ───────────────────────────────────────────────────────────────────────────────────────────────────
  // 7. The refused path: a save the gate refuses still ships a delta, which installs only what it carries
  // ───────────────────────────────────────────────────────────────────────────────────────────────────

  /** `home` covered and back at its baseline fingerprint; `detail` modified and not covered, so the gate refuses. */
  private fun refusedSave(): Module {
    val dir = tmp.newFolder("refused-${moduleSeq++}")
    val stamp = ManifestStampTestSupport.stampJson(listOf(stampSource))
    val manifest = File(dir, "op-stream-manifest.json").apply {
      writeText(
        """{"schemaVersion": 4, "count": 2, "build": $stamp, "composables": [""" +
          """{"funKey": ${declKeyToFunKey(home)}, "valueParamCount": 0, "ops": [1], "consts": []}], """ +
          """"reloadableDecls": [{"key": "$home", "fp": "h1", "covered": true, "sigFp": "${sigOf(home)}"}, """ +
          """{"key": "$detail", "fp": "d2", "covered": false}]}""",
      )
    }
    File(dir, ADAPTER_SUBJECTS_FILE_NAME).writeText("[\"$home\", \"$detail\"]")
    val rows = linkedMapOf(home to "h1", detail to "d1", BASELINE_SIGNATURE_KEY_PREFIX + home to sigOf(home))
    val shard = File(dir, BASELINE_SHARD_FILE_NAME).apply { writeText(EmittedClassFingerprint.serialize(rows)) }
    return Module(manifest, shard)
  }

  private fun refusedPush(live: IosInstalledBlocks?): OpStreamPushResult.NotApplicable {
    val m = refusedSave()
    val push = pushOpStreamReloadOverSocket(
      documents = documentsFor(port = 1, image = "img"),
      manifestFile = m.manifest,
      baselineFile = m.baseline,
      buildId = "b",
      pluginVersion = "v",
      installedBlocks = { live },
    )
    assertTrue("the gate must refuse this save: $push", push is OpStreamPushResult.NotApplicable)
    return push as OpStreamPushResult.NotApplicable
  }

  @Test(timeout = 5_000)
  fun `a refused save hands its delta the install it reverted, and the delta ships only after sending it back`() {
    // `home` edited instantly, then one save reverting it and editing an uncovered `detail`. A delta that shipped
    // only `detail` would say applied while `home` stays at its edited state, so the delta ships with `home`
    // dropped on the device first.
    val live = IosInstalledBlocks(installedStreams = 1, distinctKeys = 1, topFunKeys = listOf(declKeyToFunKey(home)))
    val candidate = refusedPush(live).deltaCandidate!!
    assertEquals(listOf(detail), candidate.modified)
    assertEquals(listOf(home), candidate.staleInstalls)
    val built = File("revert-delta.dylib")
    val route = iosDeltaRouteFor(
      candidate = candidate,
      carried = candidate.modified,
      delta = built,
      containerPresent = true,
      warmRestartedImage = null,
      build = { IosDeltaBuildOutcome(delta = built, producedBytes = 1, absence = null, staleInput = null) },
    )
    assertTrue("$route", route is IosDeltaRoute.Ship)
    assertEquals("nothing ships without `home` going back first", listOf(home), (route as IosDeltaRoute.Ship).uninstallFirst)
  }

  @Test(timeout = 5_000)
  fun `with the uninstall off, a delta over a reverted install is refused and never built`() {
    val live = IosInstalledBlocks(installedStreams = 1, distinctKeys = 1, topFunKeys = listOf(declKeyToFunKey(home)))
    val candidate = refusedPush(live).deltaCandidate!!
    System.setProperty("hotswan.test.iosUninstall", "false")
    try {
      val route = iosDeltaRouteFor(
        candidate = candidate,
        carried = candidate.modified,
        delta = File("revert-delta.dylib"),
        containerPresent = true,
        warmRestartedImage = null,
        build = { error("a delta over a reverted install must not be built") },
      )
      assertTrue("$route", route is IosDeltaRoute.Fallback && route.reason.contains("which this save reverted"))
    } finally {
      System.clearProperty("hotswan.test.iosUninstall")
    }
  }

  @Test(timeout = 5_000)
  fun `a stale install the delta carries again is installed at this source, so the delta ships`() {
    // A delta carries every adapted declaration of a changed file, so an unchanged neighbour an earlier delta
    // installed is carried again, and re-installed at this save's source. Refusing on it would force the full
    // reload.
    val live = IosInstalledBlocks(installedStreams = 1, distinctKeys = 1, topFunKeys = listOf(declKeyToFunKey(home)))
    val candidate = refusedPush(live).deltaCandidate!!
    assertEquals(listOf(home), candidate.staleInstalls)
    val built = File("revert-carried.dylib")
    var buildAsked = false
    val route = iosDeltaRouteFor(
      candidate = candidate,
      carried = listOf(home, detail),
      delta = built,
      containerPresent = true,
      warmRestartedImage = null,
      build = {
        buildAsked = true
        IosDeltaBuildOutcome(delta = built, producedBytes = 1, absence = null, staleInput = null)
      },
    )
    assertTrue(
      "a carried stale install is not a refusal: $route",
      route !is IosDeltaRoute.Fallback ||
        !route.reason.contains("which this save reverted"),
    )
    assertTrue("the delta must have been built", buildAsked)
  }

  @Test(timeout = 5_000)
  fun `the same refused save with nothing installed hands its delta nothing stale`() {
    val none = IosInstalledBlocks(installedStreams = 0, distinctKeys = 0, topFunKeys = emptyList())
    assertEquals(emptyList<String>(), refusedPush(none).deltaCandidate!!.staleInstalls)
  }

  /** [module], with `home` compiled from `/src/Home.kt`, whose literal-key manifest stamps two keys. */
  private fun withLiterals(module: Module): Module {
    val json = module.manifest.readText()
    val row = """{"key": "$home", "fp":"""
    check(row in json) { "no row for $home" }
    module.manifest.writeText(json.replace(row, """{"key": "$home", "source": "/src/Home.kt", "fp":"""))
    val dir = File(module.manifest.parentFile, LITERAL_KEYS_DIR_NAME).apply { mkdirs() }
    File(dir, "Home.kt-1.keys").writeText(
      "# HotSwan v2 literal key manifest\nversion: 1\nsource: /src/Home.kt\nsourceHash: x\ncount: 2\nHome.kt:40\nHome.kt:52\n",
    )
    return module
  }

  /** The literal keys of an uninstall request's trailer, or none. */
  private fun literalKeysOf(payload: ByteArray): List<String> {
    val buffer = java.nio.ByteBuffer.wrap(payload)
    buffer.position(2 + buffer.getShort().toInt())
    val funKeys = buffer.getInt() // read before `position()`, which must include the count's own four bytes
    buffer.position(buffer.position() + 4 * funKeys)
    if (!buffer.hasRemaining()) return emptyList()
    return List(buffer.getInt()) { String(ByteArray(buffer.getInt()).also { buffer.get(it) }, Charsets.UTF_8) }
  }

  @Test(timeout = 30_000)
  fun `a settled revert also drops the literal patches stamped in the reverted body's file`() {
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      assertTrue(reload(withLiterals(module(mapOf(home to "red"), mapOf(home to "blue"))), documents) is OpStreamPushResult.Applied)
      val registry = device.withRegistry(declKeyToFunKey(home), literalsDropped = 1)
      device.statsJson = statsPayload(installedStreams = 1, installedKeys = 1, topFunKeys = listOf(declKeyToFunKey(home)))
      val notes = ArrayList<String>()
      val reverted = reload(withLiterals(module(mapOf(home to "blue"), mapOf(home to "blue"))), documents, note = { notes += it })
      assertTrue("a settled revert, got $reverted", reverted is OpStreamPushResult.Applied && reverted.settledByUninstall)
      assertTrue(registry.isEmpty())
      assertTrue("the note says the patches went, got $notes", notes.any { "1 literal patch(es) they would read dropped" in it })
      assertEquals(listOf("Home.kt:40", "Home.kt:52"), literalKeysOf(device.lastUninstallPayload!!))
    }
  }

  @Test(timeout = 30_000)
  fun `a device that puts the body back without dropping its patches keeps the full reload`() {
    FakeDevice(Messages.OpStreamReloadResponse.Ok(installedCount = 1)).use { device ->
      device.start()
      val documents = documentsFor(device.port, "0xaaa@base")
      assertTrue(reload(withLiterals(module(mapOf(home to "red"), mapOf(home to "blue"))), documents) is OpStreamPushResult.Applied)
      device.withRegistry(declKeyToFunKey(home))
      device.statsJson = statsPayload(installedStreams = 1, installedKeys = 1, topFunKeys = listOf(declKeyToFunKey(home)))
      val notes = ArrayList<String>()
      val reverted = reload(withLiterals(module(mapOf(home to "blue"), mapOf(home to "blue"))), documents, note = { notes += it })
      assertTrue("an undropped patch must not settle, got $reverted", reverted is OpStreamPushResult.NotApplicable)
      assertTrue(notes.toString(), notes.any { "could not drop the literal patches" in it })
    }
  }
}
