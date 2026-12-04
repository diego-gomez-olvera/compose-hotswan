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

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **HotSwan reloads exactly one Android device per save, and must say so.**
 *
 * The mechanism is single-device by design:
 *  - `androidLocalForwardPort(devicePort, deviceSlot = 0)` takes a slot for a real fan-out and both
 *    production call sites pass nothing, so every selected device derives the same host port and each
 *    `adb forward` silently rebinds the previous one;
 *  - [primaryAndroidEndpoint] spends `discoveredDevicePorts.first()`, slot 0 and nothing else;
 *  - one Gradle child is spawned with one `ANDROID_SERIAL` (`primaryAndroidSerial()`).
 *
 * Without a notice the user sees `Using 2 device(s): A, B`, two device chips and two `adb forward` log
 * lines that look like both were wired, then one result marker carrying no serial, while the second
 * phone keeps showing the code it was last installed with.
 *
 * ### What is pinned here
 *  1. **the target list**: [androidReloadTargets] is the push order [HotReloadService.adbForward] already
 *     walks, so the notice names the reloaded device by construction rather than by a second,
 *     separately-maintained guess;
 *  2. **the trigger**: 2+ real adb serials ⇒ a notice that names who got the reload and who did not;
 *  3. **the non-triggers**: one Android, zero Android, Desktop, and N iOS simulators. N simulators
 *     genuinely do all reload in the same save, so a warning there would be a false alarm. This section
 *     is the larger half of the test on purpose;
 *  4. **the severity**: the sentence is invisible to [classifyLogColor]'s keyword pass (it would render
 *     neutral grey, like the `not-rendered` case in `HonestSurfaceTest`), so the stated severity is
 *     load-bearing and is pinned as such;
 *  5. **the cadence**: once per situation, never once per save. A permanent condition re-announced on
 *     every save is the defect `IosSkipNoteSaidOnceTest` exists to stop;
 *  6. **the wiring**, structurally against both services: a pure function pinned while its caller
 *     ignores it is a green gate over a dead leg;
 *  7. **the Settings surface**: nothing the user can read may claim that a save reaches every device.
 *
 * Nothing here changes the single-device reload itself. The reload reaching one device is correct
 * behaviour; silence about it would be the defect.
 */
class AndroidSingleDeviceReachTest {

  private companion object {
    const val PHONE: String = "PHONE000001"
    const val EMU: String = "emulator-5554"
    const val TABLET: String = "TABLET00001"
    const val SIM_A: String = "0F0F0F0F-0000-4000-8000-000000000001"
    const val SIM_B: String = "A1B2C3D4-0000-4000-8000-000000000002"

    fun sim(udid: String): String = IOS_SERIAL_PREFIX + udid

    /** The whole pipeline, as `HotSwanService` drives it: selection + `adb devices` ⇒ the notice or null. */
    fun notice(selected: List<String>, online: List<String>): String? =
      singleAndroidTargetNotice(androidReloadTargets(selected, online))
  }

  // ── 1. the target list: the push order, not a re-derivation of it ────────────────────────────────

  @Test fun `targets are the selection intersected with adb devices, in SELECTION order`() {
    assertEquals(
      listOf(PHONE, EMU),
      androidReloadTargets(listOf(PHONE, EMU, TABLET), listOf(EMU, PHONE)),
    )
  }

  @Test fun `slot 0 is the first SELECTED device, never the first ONLINE one`() {
    // `adb devices` order is adb's business and changes between runs; the push order is the user's
    // selection. Getting this backwards would name the wrong phone in a notice whose entire value is
    // naming the right one.
    assertEquals(PHONE, androidReloadTargets(listOf(PHONE, EMU), listOf(EMU, PHONE)).first())
    assertEquals(EMU, androidReloadTargets(listOf(EMU, PHONE), listOf(PHONE, EMU)).first())
  }

  @Test fun `both pseudo-device families are dropped, and a disconnected selection with them`() {
    assertEquals(
      listOf(PHONE),
      androidReloadTargets(
        listOf(DESKTOP_DEVICE_SERIAL, sim(SIM_A), PHONE, sim(SIM_B), TABLET),
        listOf(PHONE),
      ),
    )
  }

  @Test fun `duplicates and padding cannot manufacture a second device`() {
    // `deviceSerials` is a hand-editable comma-separated field: `PHONE000001, PHONE000001 ` is one phone
    // written twice, and a notice fired on it would be a pure false alarm.
    assertEquals(listOf(PHONE), androidReloadTargets(listOf(PHONE, " $PHONE ", PHONE), listOf(PHONE)))
    assertNull(notice(listOf(PHONE, " $PHONE "), listOf(PHONE)))
  }

  @Test fun `slot 0 is the port the push actually spends — the two must agree by construction`() {
    // [primaryAndroidEndpoint] takes `discoveredDevicePorts.first()`, and `adbForward` fills that list in
    // target order. So "the device the notice names" and "the device the push reaches" are the same index
    // of the same list; this pins the arithmetic half of that, section 6 pins the source half.
    val discovered = listOf(8601, 8602)
    assertEquals(androidLocalForwardPort(8601), primaryAndroidEndpoint(discovered, 8601).hostPort)
    assertEquals(8601, primaryAndroidEndpoint(discovered, 8601).devicePort)
    // …and the collision that makes a fan-out impossible without a slot: two devices, one host port.
    assertEquals(androidLocalForwardPort(8601, 0), androidLocalForwardPort(8601))
  }

  // ── 2. the trigger: 2+ real adb serials ────────────────────────────────────────────────────────

  @Test fun `TWO Android devices — the notice fires and names which one was reloaded`() {
    val out = notice(listOf(PHONE, EMU), listOf(PHONE, EMU))
    assertNotNull("two connected, selected phones is the whole defect — it may not be silent", out)
    assertTrue("names the device that WAS reloaded: $out", out!!.contains("$PHONE gets it"))
    assertTrue("…and names the one that was NOT: $out", out.contains("NOT reloaded: $EMU"))
  }

  @Test fun `a generic 'multiple devices detected' is not good enough — BOTH sides are named`() {
    // The user's next question is always "which one got it". A notice that answers it only halfway sends
    // them to look at the wrong screen.
    val out = notice(listOf(EMU, PHONE, TABLET), listOf(PHONE, EMU, TABLET))!!
    assertTrue("slot 0 is the reloaded one: $out", out.contains("$EMU gets it"))
    assertTrue("every other selected device is listed: $out", out.contains("NOT reloaded: $PHONE, $TABLET"))
  }

  @Test fun `it does not refuse the reload, and it says where the others stand`() {
    val out = notice(listOf(PHONE, EMU), listOf(PHONE, EMU))!!
    for (refusal in listOf("refused", "aborted", "cannot reload", "will not reload", "unsupported")) {
      assertFalse("reloading one device is CORRECT behaviour — this may not read as a refusal: $out",
        out.lowercase().contains(refusal))
    }
    assertTrue(
      "the consequence must be stated, or the user cannot tell what they are looking at: $out",
      out.contains("keeps running the code it was last installed with"),
    )
  }

  @Test fun `it is actionable — both levers the user actually has are named`() {
    val out = notice(listOf(PHONE, EMU), listOf(PHONE, EMU))!!
    assertTrue("the tool-window popup: $out", out.contains("device popup"))
    assertTrue("…and the Settings field: $out", out.contains("Settings → Tools → Compose HotSwan → Device Serials"))
  }

  @Test fun `it says the OTHER two legs are unaffected, which is what stops it reading as a false alarm`() {
    val out = notice(listOf(PHONE, EMU, DESKTOP_DEVICE_SERIAL, sim(SIM_A), sim(SIM_B)), listOf(PHONE, EMU))!!
    assertTrue(
      "Desktop and N simulators genuinely DO all reload together — a notice that let the user infer " +
        "otherwise would be the false alarm this repo refuses to ship: $out",
      out.contains("Desktop and every selected iOS simulator DO reload together in the same save"),
    )
    assertTrue("…and it says which leg the limit belongs to: $out", out.contains("only Android is single-device"))
  }

  // ── 3. the non-triggers: the larger half, on purpose ────────────────────────────────────────────

  @Test fun `ONE Android device — silent`() {
    assertNull(notice(listOf(PHONE), listOf(PHONE)))
    assertNull("the ordinary single-device session may not gain a line", notice(emptyList(), listOf(PHONE)))
  }

  @Test fun `ZERO Android devices — silent`() {
    assertNull(notice(emptyList(), emptyList()))
    assertNull(notice(listOf(PHONE), emptyList()))
  }

  @Test fun `TWO SELECTED but only one CONNECTED — silent, because only one could have been reloaded`() {
    // The stale-selection case ([effectiveReloadSelection]'s whole reason for existing): a phone left in
    // `deviceSerials` from yesterday is not a device that lost a reload today.
    assertNull(notice(listOf(PHONE, EMU), listOf(PHONE)))
    assertNull(notice(listOf(PHONE, EMU, TABLET), listOf(TABLET)))
  }

  @Test fun `Desktop — silent, alone and alongside one phone`() {
    assertNull(notice(listOf(DESKTOP_DEVICE_SERIAL), emptyList()))
    assertNull(notice(listOf(DESKTOP_DEVICE_SERIAL, PHONE), listOf(PHONE)))
  }

  @Test fun `N iOS SIMULATORS — silent at every N, because they really do all reload`() {
    // The false alarm this test exists to prevent. `planIosLiteralLegs` pushes to every selected UDID and
    // `hotswanReloadIosSimulatorArm64` runs per simulator; multiple simulators are not the Android defect.
    val sims = listOf(sim(SIM_A), sim(SIM_B), sim("4C2B7F10-0000-4000-8000-000000000000"))
    for (n in 1..sims.size) {
      assertNull("$n simulator(s) must never warn", notice(sims.take(n), emptyList()))
    }
    assertNull("…nor with one phone in the same session", notice(sims + PHONE, listOf(PHONE)))
    assertNull("…nor with Desktop as well", notice(sims + PHONE + DESKTOP_DEVICE_SERIAL, listOf(PHONE)))
  }

  @Test fun `a pseudo-device can never be counted as the SECOND Android device`() {
    // The arithmetic that would have made this a false alarm: `selected.size >= 2` instead of the real
    // Android target count. Each of these selections has 2+ entries and exactly one Android device.
    for (selection in listOf(
      listOf(PHONE, DESKTOP_DEVICE_SERIAL),
      listOf(PHONE, sim(SIM_A)),
      listOf(DESKTOP_DEVICE_SERIAL, sim(SIM_A), PHONE),
      listOf("Desktop", PHONE),
      listOf(" ${DESKTOP_DEVICE_SERIAL} ", PHONE),
    )) {
      assertNull("selection=$selection", notice(selection, listOf(PHONE)))
    }
  }

  @Test fun `the direct trigger surface is the Android target COUNT and nothing else`() {
    assertNull(singleAndroidTargetNotice(emptyList()))
    assertNull(singleAndroidTargetNotice(listOf(PHONE)))
    assertNotNull(singleAndroidTargetNotice(listOf(PHONE, EMU)))
    assertNotNull(singleAndroidTargetNotice(listOf(PHONE, EMU, TABLET)))
  }

  // ── 4. the severity: stated, because the prose cannot carry it ──────────────────────────────────

  @Test fun `the notice is INVISIBLE to classifyLogColor — which is why the severity must be stated`() {
    val out = singleAndroidTargetNotice(listOf(PHONE, EMU))!!
    assertEquals(
      "an unflagged log(...) would render this NEUTRAL grey — the notice would read as a footnote. " +
        "The severity must be STATED in noteAndroidReloadReach.",
      LogColor.NEUTRAL,
      classifyLogColor(out),
    )
  }

  @Test fun `WARN is the honest colour, and it is the one the support log mirrors`() {
    // `HotSwanPluginLog.mirror` writes ERROR and WARN at `LOG.warn` and everything else at `LOG.info`, so
    // a neutral notice would be absent from the one durable artifact this product has.
    assertEquals("WARN", logExportPrefix(LogEntry(message = "x", severity = LogColor.WARN)))
    assertEquals(
      "INFO",
      logExportPrefix(LogEntry(message = singleAndroidTargetNotice(listOf(PHONE, EMU))!!)),
    )
  }

  @Test fun `the colour cannot be hostage to what a device happens to be called`() {
    // Half of the line is the user's serials. A stated severity makes that irrelevant; this pins that it
    // is irrelevant, for serials that would otherwise trip every branch of the keyword pass.
    for (hostile in listOf("error-9000", "failed-device", "skipped_emu", "partial-01")) {
      val entry = LogEntry(
        message = singleAndroidTargetNotice(listOf(PHONE, hostile))!!,
        severity = LogColor.WARN,
      )
      assertEquals("serial=$hostile", LogColor.WARN, entry.color)
    }
  }

  // ── 5. the cadence: once per situation ──────────────────────────────────────────────────────────

  /**
   * The memo key is the target list itself, so the notice and its cadence cannot disagree about what "the
   * situation" is. Stored even when the notice is null, which is what makes `A,B → A → A,B` say it the
   * second time instead of inheriting the silence; `null` only until the first call, and again after
   * [HotSwanService.stop]. This models the exact guard section 6 pins in the source.
   */
  @Test fun `a permanent situation is stated once, and a CHANGED one promptly`() {
    var said: List<String>? = null
    val heard = mutableListOf<String>()
    fun save(targets: List<String>) {
      if (targets == said) return
      said = targets
      singleAndroidTargetNotice(targets)?.let { heard += it }
    }

    val two = listOf(PHONE, EMU)
    repeat(7) { save(two) } // seven saves in forty seconds
    assertEquals("a permanent condition is stated once, not seven times", 1, heard.size)

    save(listOf(PHONE)) // the user un-ticks one: nothing new to say
    assertEquals(1, heard.size)

    save(two) // …and ticks it back on: the silence may not be inherited
    assertEquals(2, heard.size)

    save(listOf(PHONE, EMU, TABLET)) // a third phone plugged in mid-session: a different situation
    assertEquals(3, heard.size)
    assertTrue(heard[2].contains("NOT reloaded: $EMU, $TABLET"))

    said = null // the session boundary: stop() forgets, start() says it once again
    save(listOf(PHONE, EMU, TABLET))
    assertEquals(4, heard.size)
  }

  @Test fun `reordering the selection re-says it, because the reloaded device CHANGED`() {
    val said: List<String> = listOf(PHONE, EMU)
    val targets = listOf(EMU, PHONE)
    assertTrue("a swap is a different situation — a different phone now gets the reload", targets != said)
    assertTrue(singleAndroidTargetNotice(targets)!!.contains("$EMU gets it"))
  }

  // ── 6. the wiring, which is what actually rots ──────────────────────────────────────────────────

  @Test fun `WIRING — the reload path itself asks, on every save`() {
    val service = pluginSource("HotSwanService.kt")
    val hotReloadAt = service.indexOf("val hotReload = HotReloadService.getInstance(project)")
    assertTrue("the reload coroutine must still resolve the service", hotReloadAt > 0)
    val askAt = service.indexOf("noteAndroidReloadReach(hotReload.androidReloadTargetSerials())", hotReloadAt)
    assertTrue("a reload that runs must say what it reaches", askAt > hotReloadAt)
    val pushAt = service.indexOf("runLiteralPatch", hotReloadAt)
    assertTrue("…before anything is pushed", pushAt < 0 || askAt < pushAt)
  }

  @Test fun `WIRING — start says it, from the list it already has, with no second adb fork`() {
    val service = pluginSource("HotSwanService.kt")
    val startAt = service.indexOf("fun start() {")
    assertTrue("start() must still exist", startAt > 0)
    assertTrue(
      "start() already holds the selection intersected with `adb devices`; asking adb again would bill " +
        "every session for a line the free list can produce",
      service.indexOf("noteAndroidReloadReach(androidSerialsIn(activeDeviceSerials))", startAt) > startAt,
    )
  }

  /**
   * The EDT hook is the one place the notice must not be said, and that is a decision, not an omission.
   *
   * Its only honest input is the selection ∩ `adb devices`, and no poller keeps that memo warm (its five
   * readers are all on the per-save path, behind a 3 s TTL), so asking here would fork `adb devices`
   * (plus a `resolveAdbPath()` that stats the SDK roots) on the UI thread, on every tick of the device
   * popup. `activeDeviceSerials` is not a substitute: it is not intersected with `adb devices`, so a phone
   * left in the persisted selection from yesterday would be named as one that lost a reload today. The
   * next save says it, which is the condition the notice is about.
   */
  @Test fun `WIRING — the EDT selection hook stays fork-free, and its false promise is gone`() {
    val service = pluginSource("HotSwanService.kt")
    val at = service.indexOf("fun onDeviceSelectionChanged() {")
    assertTrue("the mid-session selection hook must still exist", at > 0)
    val end = service.indexOf("\n  fun start() {", at)
    assertTrue("…and still sit before start()", end > at)
    val body = service.substring(at, end)
    assertFalse(
      "a blocking `adb devices` fork on the EDT is a worse defect than the one being fixed",
      body.contains("androidReloadTargetSerials()") || body.contains("connectedAndroidSerialsCached()"),
    )
    assertFalse(
      "`next reload targets: A, B` was the same single-device promise in the future tense",
      body.contains("next reload targets"),
    )
    assertTrue("the line states the SELECTION, which is what is true of it", body.contains("now selected:"))
  }

  @Test fun `WIRING — the severity is STATED at the emit, never guessed back out of the sentence`() {
    val service = pluginSource("HotSwanService.kt")
    assertTrue(
      "classifyLogColor reads this line as NEUTRAL — an unflagged log(...) here silently " +
        "greys out the whole notice",
      service.replace(Regex("""\s+"""), " ").contains(
        "singleAndroidTargetNotice(androidTargets) ?.let { addLogEntry(LogEntry(message = it, severity = LogColor.WARN)) }",
      ),
    )
  }

  @Test fun `WIRING — the cadence guard is the target list, and the session boundary clears it`() {
    val service = pluginSource("HotSwanService.kt")
    assertTrue(
      "a bare emit here is the seven-identical-WARNs defect",
      service.contains("if (androidTargets == androidReachSaidFor) return"),
    )
    assertTrue(
      "…and it must be stored even when the notice is null, or A,B → A → A,B inherits the silence",
      service.replace(Regex("""\s+"""), " ").contains(
        "if (androidTargets == androidReachSaidFor) return androidReachSaidFor = androidTargets",
      ),
    )
    val stopAt = service.indexOf("fun stop()")
    assertTrue("stop() must still exist", stopAt > 0)
    assertTrue(
      "a new session must be allowed to state it once again",
      service.indexOf("androidReachSaidFor = null", stopAt) > stopAt,
    )
  }

  @Test fun `WIRING — the misleading 'Using N devices' claim is GONE`() {
    val service = pluginSource("HotSwanService.kt")
    assertFalse(
      "`Using 2 device(s): A, B` is what made the silence convincing — it reads as 'both are being used'",
      service.contains("Using \${activeDeviceSerials.size} device(s)"),
    )
    assertTrue(
      "the line stays as the session's device INVENTORY, which is true of all N",
      service.contains("Selected \${activeDeviceSerials.size} device(s)"),
    )
    assertFalse(
      "…and the selection hook's `next reload targets: A, B` was the same promise in the future tense",
      service.contains("Device selection changed → next reload targets"),
    )
  }

  @Test fun `WIRING — the notice's device and the push's device are ONE derivation, not two`() {
    val reload = pluginSource("HotReloadService.kt")
    assertTrue(
      "primaryAndroidSerial is the ANDROID_SERIAL exported onto Gradle; deriving it separately is how " +
        "the notice and the push would come to name different phones",
      reload.contains("private fun primaryAndroidSerial(): String? = androidReloadTargetSerials().firstOrNull()"),
    )
    assertTrue(
      "…and the accessor must read the SHARED adb memo, so asking on every save forks nothing",
      reload.replace(Regex("""\s+"""), " ").contains(
        "internal fun androidReloadTargetSerials(): List<String> = androidReloadTargets( " +
          "HotSwanSettings.getInstance(project).getSelectedSerials(), connectedAndroidSerialsCached(), )",
      ),
    )
    assertTrue(
      "and adbForward's own target list must stay the rule androidReloadTargets implements",
      reload.contains("val selected = settings.getSelectedSerials().filter { it in online }"),
    )
  }

  // ── 7. the Settings surface: no broadcast claim ─────────────────────────────────────────────────

  @Test fun `the Device Serials tooltip makes no multi-device broadcast claim`() {
    val configurable = pluginSource("HotSwanConfigurable.kt")
    assertFalse(
      "`multi-device broadcast` / `broadcast to all connected devices` describes a feature HotSwan does " +
        "not have: Android reloads one device per save",
      configurable.lowercase().contains("broadcast"),
    )
    assertTrue("the empty case must say what HotSwan actually does", configurable.contains("<b>Leave empty</b> and Start auto-detects"))
    assertTrue(
      "…and the tooltip must carry the one-device truth too, not only the log",
      configurable.contains("<b>Android reloads ONE device per save</b>"),
    )
    assertTrue("the placeholder goes with it", configurable.contains("auto-detect connected devices on Start"))
  }

  @Test fun `the persisted setting's own documentation is corrected too`() {
    // Comments are stripped by [pluginSource], so this reads the KDoc through the raw file.
    val raw = rawPluginSource("HotSwanSettings.kt")
    assertFalse(
      "`Empty = auto-detect all` / `broadcast to all connected devices` is the same broadcast claim, one layer down",
      Regex("""broadcast to all connected devices|multi-device broadcasting""").containsMatchIn(raw),
    )
    assertTrue("the replacement must name what empty really does", raw.contains("auto-detects the connected ADB"))
  }

  /** `<file>` with comments stripped, so a KDoc quoting a rule can neither satisfy nor trip a scan.
   *  Hard-fails when not found: a pin that silently skips is a false green. */
  private fun pluginSource(relative: String): String = rawPluginSource(relative).lines()
    .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
    .joinToString("\n") { it.substringBefore("//") }

  private fun rawPluginSource(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(
        "src/main/kotlin/com/skydoves/compose/hotswan/$relative",
        "plugin/src/main/kotlin/com/skydoves/compose/hotswan/$relative",
      )) {
        File(dir, candidate).takeIf { it.isFile }?.let { return it.readText() }
      }
      dir = dir.parentFile
    }
    throw AssertionError("$relative not found from user.dir=${System.getProperty("user.dir")}")
  }
}
