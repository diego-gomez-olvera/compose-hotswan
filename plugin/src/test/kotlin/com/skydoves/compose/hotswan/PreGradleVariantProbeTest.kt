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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * **Knowing the variant before Gradle runs.**
 *
 * The IDE guesses the `hotReload<Variant>` task by text-scanning `app/build.gradle.kts` for
 * `productFlavors {}`. A project that declares its flavours as an enum iterated in a `forEach` over
 * `.entries`, inside a convention plugin, defeats the scan: the guess is `:app:hotReloadDebug`, and a
 * cold daemon spends tens of seconds configuring the build only to answer *"hotReloadDebug is
 * ambiguous"*, with zero tasks executed.
 *
 * AGP already wrote the answer: `build/outputs/apk/demo/debug/output-metadata.json` states
 * `applicationId` and `variantName` as a matched pair, and the device will say which of those
 * applicationIds is alive. Reading both costs milliseconds.
 *
 * ### What this file holds
 *
 * The safety argument: every row is either strictly better than the text scan or identical to it, and
 * the only way to a wrong answer would be a lying `output-metadata.json` (or, as the section on
 * incomplete enumeration shows, a missing one). So there is one test per row, fed real AGP bodies
 * (byte-copies of real listings), because a model of a listing would pin the model, not the contract.
 *
 * The rows that decide nothing on their own (1 and 11, precedence) are call-site properties and are
 * pinned against the source, since precedence is exactly what a well-meaning refactor reorders.
 */
class PreGradleVariantProbeTest {

  // ═════════════ real AGP bodies, byte-copies of real listings ═════════════

  /** A flavoured app's `app/build/outputs/apk/demo/debug/output-metadata.json`, verbatim. */
  private val flavoredDemoDebugListing = """
    {
      "version": 3,
      "artifactType": {
        "type": "APK",
        "kind": "Directory"
      },
      "applicationId": "com.example.flavored.demo.debug",
      "variantName": "demoDebug",
      "elements": [
        {
          "type": "SINGLE",
          "filters": [],
          "attributes": [],
          "versionCode": 8,
          "versionName": "0.1.2",
          "outputFile": "app-demo-debug.apk"
        }
      ],
      "elementType": "File",
      "minSdkVersionForDexing": 26
    }
  """.trimIndent()

  /**
   * `…/apk/prod/debug/output-metadata.json`, verbatim.
   *
   * **Note what this pair proves on its own:** `demoDebug` carries an `applicationIdSuffix` and
   * `prodDebug` does not, so the applicationIds are `….demo.debug` and `….debug`. No naming rule
   * composes both; only reading the file does.
   */
  private val flavoredProdDebugListing = """
    {
      "version": 3,
      "artifactType": {
        "type": "APK",
        "kind": "Directory"
      },
      "applicationId": "com.example.flavored.debug",
      "variantName": "prodDebug",
      "elements": [
        {
          "type": "SINGLE",
          "filters": [],
          "attributes": [],
          "versionCode": 8,
          "versionName": "0.1.2",
          "outputFile": "app-prod-debug.apk"
        }
      ],
      "elementType": "File",
      "minSdkVersionForDexing": 26
    }
  """.trimIndent()

  private val flavoredDemoAppId = "com.example.flavored.demo.debug"
  private val flavoredProdAppId = "com.example.flavored.debug"

  /** The two variants HotSwan instrumented (`app/build/hotswan-v2/interp/`). */
  private val flavoredInstrumented = listOf("demoDebug", "prodDebug")

  /**
   * The same schema with `variantName` / `applicationId` / `outputFile` changed to a release build, the
   * row-4 shape with no assembled copy to take verbatim. Everything else is the real file.
   */
  private val flavoredProdReleaseListing = flavoredProdDebugListing
    .replace("\"prodDebug\"", "\"prodRelease\"")
    .replace("flavored.debug", "flavored")
    .replace("app-prod-debug.apk", "app-prod-release.apk")

  /** A flavourless app's `app/build/outputs/apk/debug/output-metadata.json`, verbatim. */
  private val plainDebugListing = """
    {
      "version": 3,
      "artifactType": {
        "type": "APK",
        "kind": "Directory"
      },
      "applicationId": "com.example.plain",
      "variantName": "debug",
      "elements": [
        {
          "type": "SINGLE",
          "filters": [],
          "attributes": [],
          "versionCode": 1,
          "versionName": "0.2.0-SNAPSHOT",
          "outputFile": "app-debug.apk"
        }
      ],
      "elementType": "File",
      "minSdkVersionForDexing": 26
    }
  """.trimIndent()

  /** An oracle that fails the test if the device is consulted at all. */
  private val deviceMustNotBeAsked: (Set<String>) -> Set<String> = {
    fail("the device was consulted for an answer that could not depend on it: $it")
    emptySet()
  }

  private fun running(vararg applicationIds: String): (Set<String>) -> Set<String> =
    { applicationIds.toSet() }

  /**
   * The rows all describe a project whose `build/outputs` enumeration is complete: every listing found,
   * read and parsed. That is the normal case; what happens when the enumeration is partial has its own
   * section below, because there a wrong answer needs no lying file.
   */
  private fun resolveComplete(
    outputListings: List<String>,
    instrumentedVariants: Collection<String>,
    runningApplicationIds: (Set<String>) -> Set<String>,
  ): String? = resolveVariantFromDeviceAndDisk(
    outputListings, instrumentedVariants, enumerationComplete = true, runningApplicationIds,
  )

  // ═════════════ one test per row ═════════════

  @Test fun `row 1 — an explicit Settings Build Variant means the probe never runs at all`() {
    // A call-site property: the probe is gated on the same `isBlank()` the memo is, so the user's field
    // stays the one knob that ends every argument, and costs no fork to honour.
    val src = normalize(pluginSource("HotReloadService.kt"))
    assertTrue(
      "the probe must be skipped, not merely outranked, when the user has set the variant",
      src.contains(
        "val probedSuffix: String? = if (settings.buildVariant.isBlank()) " +
          "probeVariantSuffix(modulePath, androidSerials) else null",
      ),
    )
    assertTrue(
      "…and the serial list must not be computed for a probe that will not run",
      src.contains(
        "val androidSerials = if (settings.buildVariant.isBlank()) androidSerialsIn(liveSerials) else emptyList()",
      ),
    )
  }

  @Test fun `row 2 — the app is running and its applicationId is a candidate — exact suffix`() {
    // The common case: cold daemon and app running. Milliseconds instead of a cold configuration, from
    // the very first save of the very first session.
    assertEquals(
      "DemoDebug",
      resolveComplete(
        listOf(flavoredDemoDebugListing, flavoredProdDebugListing),
        flavoredInstrumented,
        running(flavoredDemoAppId),
      ),
    )
  }

  @Test fun `row 3 — something else is in the foreground — decline, do not guess`() {
    // Launcher focused, or an APK installed from CI under a third applicationId. Two candidates, neither
    // alive: there is nothing to prefer, so this must cost exactly the text-scan path and no more.
    assertNull(
      resolveComplete(
        listOf(flavoredDemoDebugListing, flavoredProdDebugListing),
        flavoredInstrumented,
        running("com.android.launcher3"),
      ),
    )
  }

  @Test fun `row 4 — a listing for a variant HotSwan never instrumented is rejected`() {
    // The `build/hotswan-v2/interp/` intersection is the only thing standing between a stale `release`
    // listing and a task name that exists nowhere. With it, the release row cannot even become a
    // candidate, which is why this resolves from a single candidate and never reaches the device.
    assertEquals(
      "DemoDebug",
      resolveComplete(
        listOf(flavoredDemoDebugListing, flavoredProdReleaseListing),
        listOf("demoDebug"),
        deviceMustNotBeAsked,
      ),
    )
    // …and the sharper form: the rejected variant's app is the one running. It must not win.
    assertNull(
      "a running app whose variant HotSwan never instrumented cannot name a task",
      resolveComplete(
        listOf(flavoredDemoDebugListing, flavoredProdDebugListing, flavoredProdReleaseListing),
        flavoredInstrumented,
        running("com.example.flavored"),
      ),
    )
  }

  @Test fun `row 5 — one applicationId claimed by two variants is dropped, not arbitrated`() {
    // Flavours that do not change the applicationId: the device cannot distinguish them even in
    // principle, so any tie-break here would be a coin flip dressed as a measurement.
    val sharedIdDemo = flavoredDemoDebugListing.replace(flavoredDemoAppId, "com.example.app.debug")
    val sharedIdProd = flavoredProdDebugListing.replace(flavoredProdAppId, "com.example.app.debug")
    assertNull(
      resolveComplete(
        listOf(sharedIdDemo, sharedIdProd),
        flavoredInstrumented,
        running("com.example.app.debug"),
      ),
    )
  }

  @Test fun `row 5b — only the CONTRADICTED applicationId is dropped, not the whole map`() {
    // Dropping the map would turn one odd flavour pair into a permanent decline for the project.
    //
    // But dropping the entry shrinks |C| exactly as a lost file does, so the survivor may not be taken
    // on the strength of being alone: the device has to confirm it. With `free` running, that is the
    // same answer; with `free` not running it is a decline.
    val sharedIdDemo = flavoredDemoDebugListing.replace(flavoredDemoAppId, "com.example.app.debug")
    val sharedIdProd = flavoredProdDebugListing.replace(flavoredProdAppId, "com.example.app.debug")
    val freeDebug = flavoredDemoDebugListing
      .replace("\"demoDebug\"", "\"freeDebug\"")
      .replace(flavoredDemoAppId, "com.example.app.free.debug")
    val listings = listOf(sharedIdDemo, sharedIdProd, freeDebug)
    val instrumented = flavoredInstrumented + "freeDebug"
    assertEquals(
      "FreeDebug",
      resolveComplete(listings, instrumented, running("com.example.app.free.debug")),
    )
    assertNull(
      "the survivor of a contradiction is not confirmed by being alone",
      resolveComplete(listings, instrumented, running("com.example.app.debug")),
    )
  }

  @Test fun `row 6 — one live candidate and nothing running — take it, without a fork`() {
    // The large majority of real projects. This is a correctness fix as well as a speed-up:
    // `hotReloadDebug` is right there only because there happen to be no flavours.
    assertEquals(
      "Debug",
      resolveComplete(
        listOf(plainDebugListing),
        listOf("debug"),
        deviceMustNotBeAsked,
      ),
    )
  }

  @Test fun `row 7 — two candidates and nothing running — decline, and do NOT error out early`() {
    // A deliberate refusal of a tempting saving. An instant "set Settings → Build Variant, candidates
    // are demoDebug/prodDebug" would be right whenever `build/outputs` is complete, and would convert a
    // stale or partial one into a refused reload that would have worked. Declining costs exactly the
    // text-scan path.
    assertNull(
      resolveComplete(
        listOf(flavoredDemoDebugListing, flavoredProdDebugListing),
        flavoredInstrumented,
        running(),
      ),
    )
    val body = topLevelBody("HotReloadService.kt", "internal fun resolveVariantFromDeviceAndDisk(")
    assertFalse(
      "the resolver must decline by returning null — never by minting an actionable refusal of its own",
      body.contains("Ambiguous") || body.contains("throw "),
    )
    assertTrue("the slice must really be the resolver's body", body.contains("contradicted.forEach"))
  }

  @Test fun `row 8 — a cleaned or never-assembled build declines`() {
    assertNull(resolveComplete(emptyList(), flavoredInstrumented, deviceMustNotBeAsked))
    assertNull(
      "…and so does an assembled app HotSwan has not instrumented",
      resolveComplete(listOf(flavoredDemoDebugListing), emptyList(), deviceMustNotBeAsked),
    )
  }

  @Test fun `row 9 — the developer switched demo to prod without restarting the IDE`() {
    // The silent residual `VariantMemo.kt` documents: the memo still names a task that exists, so its
    // self-heal never fires, and `expectedApplicationIds` (the union over every variant, by design)
    // cannot reject the push either: the prod process accepts demo's classes under a green `applied`
    // line and a prod-only edit simply never lands. The probe re-derives from the live process on every
    // reload, so the switch is caught on the very next save, before Gradle runs.
    assertEquals(
      "ProdDebug",
      resolveComplete(
        listOf(flavoredDemoDebugListing, flavoredProdDebugListing),
        flavoredInstrumented,
        running(flavoredProdAppId),
      ),
    )
  }

  @Test fun `row 9b — the match is EXACT, not the substring score the recovery path uses`() {
    // A `….debug` (prod) and `….demo.debug` (demo) pair is real, and a "contains" match would let one
    // shadow the other. The map is keyed by the exact applicationId AGP wrote, so a running prod can
    // never resolve to demo.
    val prodOnly = resolveComplete(
      listOf(flavoredDemoDebugListing, flavoredProdDebugListing),
      flavoredInstrumented,
      running(flavoredProdAppId),
    )
    assertNotEquals("DemoDebug", prodOnly)
    assertEquals("ProdDebug", prodOnly)
  }

  @Test fun `row 10 — two devices running different flavours — decline`() {
    // "Exactly one running" is counted over distinct applicationIds across all target serials, so two
    // devices on two flavours is a disagreement the probe refuses to resolve rather than a race it wins.
    assertNull(
      resolveComplete(
        listOf(flavoredDemoDebugListing, flavoredProdDebugListing),
        flavoredInstrumented,
        running(flavoredDemoAppId, flavoredProdAppId),
      ),
    )
  }

  @Test fun `row 11 — the probe OUTRANKS the memo, and overwrites it`() {
    // The load-bearing half of the precedence. The memo is history; the probe is what is alive now.
    // Ranking them the other way (the natural "cache first, it's cheaper" refactor) silently restores
    // the residual row 9 exists to close, and every pure test in this file stays green while it does.
    val src = normalize(pluginSource("HotReloadService.kt"))
    val probeBranch = src.indexOf("probedSuffix != null && scanned == HotReloadTaskSuffix.Resolved(buildTypeCap) ->")
    val memoBranch = src.indexOf("cached != null -> {")
    assertNotEquals("the probe branch must exist", -1, probeBranch)
    assertNotEquals("the memo branch must exist", -1, memoBranch)
    assertTrue(
      "settings.buildVariant > PROBE > memo > text scan — the probe branch must be matched first",
      probeBranch < memoBranch,
    )
    assertTrue(
      "…and a probe hit must OVERWRITE the memo, or the next declined probe reads the stale answer back",
      src.contains("resolvedSuffixCache[modulePath] = probedSuffix"),
    )
  }

  // ═══ incomplete enumeration: a wrong answer needs no lying file, only a missing one ═══

  @Test fun `an UNREADABLE sibling listing must not promote the survivor to a sole candidate`() {
    // The counterexample to "the only way to a wrong answer is a lying output-metadata.json". Two
    // flavours, both instrumented, and prod's listing merely fails to read (a concurrent
    // `assembleProdDebug` rewriting it, an IO error, a permission blip). |C| collapses to 1 and an
    // ungated single-candidate rule would answer `DemoDebug` without asking the device while prod is the
    // running app. That task exists, so the push lands: a silent wrong-flavour reload under a green
    // `applied`, the exact residual the probe exists to close, created by the probe.
    val survivorOnly = listOf(flavoredDemoDebugListing)
    assertNull(
      "a partial enumeration may not answer from |C| == 1",
      resolveVariantFromDeviceAndDisk(
        survivorOnly, flavoredInstrumented, enumerationComplete = false, running(flavoredProdAppId),
      ),
    )
    // …and the device is still allowed to prove it, which is the non-harmful half.
    assertEquals(
      "DemoDebug",
      resolveVariantFromDeviceAndDisk(
        survivorOnly, flavoredInstrumented, enumerationComplete = false, running(flavoredDemoAppId),
      ),
    )
    // The same input with a complete enumeration is the row-6 case and still answers without a fork.
    assertEquals("DemoDebug", resolveComplete(survivorOnly, listOf("demoDebug"), deviceMustNotBeAsked))
  }

  @Test fun `an UNPARSEABLE sibling listing is incompleteness, not merely a skipped row`() {
    // Same shape, reached from inside: the file read fine and would not parse. Truncated by a writer we
    // caught mid-flight is the realistic trigger, and it is indistinguishable from "there is no prod".
    val torn = """{ "version": 3, "applic"""
    assertNull(
      resolveVariantFromDeviceAndDisk(
        listOf(flavoredDemoDebugListing, torn), flavoredInstrumented, enumerationComplete = true, running(flavoredProdAppId),
      ),
    )
    assertEquals(
      "…and a device-confirmed answer is still permitted",
      "DemoDebug",
      resolveVariantFromDeviceAndDisk(
        listOf(flavoredDemoDebugListing, torn), flavoredInstrumented, enumerationComplete = true, running(flavoredDemoAppId),
      ),
    )
  }

  @Test fun `a listing file that will not READ is loss — proven through the real disk leg`() {
    // Driven end-to-end rather than via the parameter: two flavours on disk and prod's listing
    // unreadable, so the code that computes `enumerationComplete` from a real file is exercised.
    val module = tempModule()
    listing(module, "build/outputs/apk/demo/debug", flavoredDemoDebugListing)
    listing(module, "build/outputs/apk/prod/debug", flavoredProdDebugListing)
    File(module, "build/hotswan-v2/interp/demoDebug").mkdirs()
    File(module, "build/hotswan-v2/interp/prodDebug").mkdirs()
    assertEquals("both readable ⇒ prod running resolves prod", "ProdDebug", probeVariantSuffixIn(module, running(flavoredProdAppId)))

    val prodListing = File(module, "build/outputs/apk/prod/debug/output-metadata.json")
    check(prodListing.setReadable(false, false)) { "could not make the fixture unreadable" }
    if (prodListing.canRead()) return // running as root: the fixture cannot be made unreadable here

    assertNull(
      "an unreadable sibling must not promote demo to a sole candidate while PROD is the running app",
      probeVariantSuffixIn(module, running(flavoredProdAppId)),
    )
    assertEquals(
      "…and the device may still prove demo",
      "DemoDebug",
      probeVariantSuffixIn(module, running(flavoredDemoAppId)),
    )

    // Pinned independently of the missing-listing guard. With both variants instrumented, that guard
    // also fires (prodDebug ∈ I but ∉ M.values) and would mask this one. Here only demoDebug is
    // instrumented, so `I ⊆ M.values` holds and the unreadable file is the only evidence that the
    // enumeration is partial.
    val demoOnlyInterp = tempModule()
    listing(demoOnlyInterp, "build/outputs/apk/demo/debug", flavoredDemoDebugListing)
    listing(demoOnlyInterp, "build/outputs/apk/prod/debug", flavoredProdDebugListing)
    File(demoOnlyInterp, "build/hotswan-v2/interp/demoDebug").mkdirs()
    val torn = File(demoOnlyInterp, "build/outputs/apk/prod/debug/output-metadata.json")
    check(torn.setReadable(false, false))
    if (torn.canRead()) return
    assertNull(
      "a file we could not read is a candidate we cannot rule out, whatever interp/ says",
      probeVariantSuffixIn(demoOnlyInterp, running(flavoredProdAppId)),
    )
  }

  @Test fun `an instrumented variant with NO listing at all is loss too`() {
    // The fourth trigger, and the one no read/parse/cap check can see: prod's listing is not torn, it is
    // gone (a `clean` of one variant's outputs, a partial sync). Nothing failed, so the enumeration looks
    // complete and |C| is quietly 1, while `interp/prodDebug` is still on disk saying prodDebug exists.
    val module = tempModule()
    listing(module, "build/outputs/apk/demo/debug", flavoredDemoDebugListing)
    File(module, "build/hotswan-v2/interp/demoDebug").mkdirs()
    File(module, "build/hotswan-v2/interp/prodDebug").mkdirs()
    assertNull(
      "interp/ knows about prodDebug even when build/outputs no longer does",
      probeVariantSuffixIn(module, running(flavoredProdAppId)),
    )
    assertEquals("DemoDebug", probeVariantSuffixIn(module, running(flavoredDemoAppId)))
    // …and with interp/ and the listings agreeing, it is row 6 again: no fork.
    File(module, "build/hotswan-v2/interp/prodDebug").delete()
    assertEquals("Debug".let { "DemoDebug" }, probeVariantSuffixIn(module, deviceMustNotBeAsked))
  }

  @Test fun `the disk leg is re-read every save — a rebuild changes the answer immediately`() {
    // Memoising the listings would make a fresh `assembleProdDebug` invisible for the life of the memo.
    // A source scan alone cannot pin this: a memo declared outside the function body would pass it.
    val module = tempModule()
    listing(module, "build/outputs/apk/demo/debug", flavoredDemoDebugListing)
    File(module, "build/hotswan-v2/interp/demoDebug").mkdirs()
    assertEquals("DemoDebug", probeVariantSuffixIn(module, deviceMustNotBeAsked))

    listing(module, "build/outputs/apk/prod/debug", flavoredProdDebugListing)
    File(module, "build/hotswan-v2/interp/prodDebug").mkdirs()
    assertEquals(
      "the very next probe must see the new variant, not a remembered single candidate",
      "ProdDebug",
      probeVariantSuffixIn(module, running(flavoredProdAppId)),
    )
  }

  @Test fun `the file-count cap is an ANSWER input, and hitting it is observable`() {
    // `.take(MAX_FILES)` runs before the interp intersection and in filesystem order, so a project with
    // more listings than the cap would have its candidate set truncated deterministically and silently.
    // The walk probes at MAX+1 so truncation is detectable, and detection withholds the no-device rule.
    val module = tempModule()
    for (i in 0 until AGP_OUTPUT_LISTING_MAX_FILES + 4) {
      listing(
        module,
        "build/outputs/apk/f$i/debug",
        flavoredDemoDebugListing.replace("\"demoDebug\"", "\"f${i}Debug\"").replace(flavoredDemoAppId, "com.example.f$i"),
      )
    }
    // Exactly one of them is instrumented, so an untruncated enumeration would be a clean |C| == 1.
    File(module, "build/hotswan-v2/interp/f0Debug").mkdirs()
    val answered = probeVariantSuffixIn(module) { emptySet() }
    assertNull(
      "a truncated enumeration must not answer from |C| == 1 — it cannot know what it did not read",
      answered,
    )
    assertEquals(
      "…and the device may still prove it",
      "F0Debug",
      probeVariantSuffixIn(module) { setOf("com.example.f0") },
    )
  }

  // ═══ the probe's self-heal: without it a wrong answer fails every save, forever ═══

  @Test fun `a task Gradle says does not exist is recorded so the probe stops re-minting it`() {
    // `forgetUnbuildableRememberedVariants` heals the memo by removing the entry the answer came from.
    // The probe does not read that map at all (its inputs are the listing files, `interp/` and `pidof`),
    // and it is matched before the memo branch, so the forget clears exactly the value the probe re-mints
    // byte-for-byte on the next save. Recovery cannot rescue it either (`task 'X' not found` is not the
    // ambiguous output `recoverFromAmbiguousVariant` requires). Without this the steady state is
    // fail → forget → identical failure, forever, announcing itself twice per save.
    val body = memberBody("HotReloadService.kt", "private fun forgetUnbuildableRememberedVariants(")
    assertTrue(
      "the forget must ALSO suppress the probe, or it is an infinite loop rather than a self-heal",
      body.contains("rejectedProbeSuffixes += rejectedProbeKey(modulePath, suffix)"),
    )
    val probe = memberBody("HotReloadService.kt", "private fun probeVariantSuffix(")
    assertTrue(
      "…and the probe must consult it",
      probe.contains("rejectedProbeKey(moduleGradlePath, suffix) !in rejectedProbeSuffixes"),
    )
  }

  @Test fun `the suppression is per module AND per suffix, so one wrong answer costs one wrong answer`() {
    // Suppressing the module would disable the probe there for the session; suppressing the suffix
    // globally would disable it for a sibling module that legitimately builds the same variant name.
    val app = rejectedProbeKey(":app", "DemoDebug")
    assertNotEquals(rejectedProbeKey(":app", "ProdDebug"), app)
    assertNotEquals(rejectedProbeKey(":app-catalog", "DemoDebug"), app)
    assertEquals(app, rejectedProbeKey(":app", "DemoDebug"))
    // No pair of distinct inputs may collide on one key: a plain concatenation would let
    // (":a", "bC") and (":ab", "C") share one.
    assertNotEquals(rejectedProbeKey(":a", "bC"), rejectedProbeKey(":ab", "C"))
  }

  // ═══ cross-module contamination ═══

  @Test fun `the probe is resolved PER MODULE, never once for the batch`() {
    // `moduleGradlePaths` can hold two Android application modules, e.g. `:app` (demo/prod) and a
    // catalog app with no flavours (`interp/debug` on disk). Computing one `probedSuffix` with
    // `firstNotNullOfOrNull {}` and applying it to every module whose scan is a bare build type would
    // emit `:catalog:hotReloadDemoDebug`, a task that does not exist. The memo never had this failure
    // mode because it is keyed per module.
    val src = normalize(pluginSource("HotReloadService.kt"))
    assertTrue(
      "the probe must be asked inside the per-module map, with that module's own path",
      src.contains(
        "val probedSuffix: String? = if (settings.buildVariant.isBlank()) " +
          "probeVariantSuffix(modulePath, androidSerials) else null",
      ),
    )
    assertFalse(
      "a batch-wide probe contaminates every other application module in the same reload",
      src.contains("moduleGradlePaths.firstNotNullOfOrNull { probeVariantSuffix("),
    )
  }

  @Test fun `two application modules in one batch resolve independently from their own directories`() {
    // The behavioural half of the pin above, on real directory trees: a flavoured app and a flavourless
    // one, probed with the same oracle, must not borrow each other's answer.
    val app = tempModule()
    listing(app, "build/outputs/apk/demo/debug", flavoredDemoDebugListing)
    listing(app, "build/outputs/apk/prod/debug", flavoredProdDebugListing)
    File(app, "build/hotswan-v2/interp/demoDebug").mkdirs()
    File(app, "build/hotswan-v2/interp/prodDebug").mkdirs()

    val catalog = tempModule()
    listing(
      catalog,
      "build/outputs/apk/debug",
      flavoredDemoDebugListing.replace("\"demoDebug\"", "\"debug\"")
        .replace(flavoredDemoAppId, "com.example.flavored.catalog"),
    )
    File(catalog, "build/hotswan-v2/interp/debug").mkdirs()

    val oracle = running(flavoredDemoAppId)
    assertEquals("DemoDebug", probeVariantSuffixIn(app, oracle))
    assertEquals(
      "the catalog module must answer from ITS OWN listing, not from :app's",
      "Debug",
      probeVariantSuffixIn(catalog, oracle),
    )
  }

  // ═══ the device primitive, driven for real against a stub `adb` ═══

  @Test fun `androidProcessIsAlive requires BOTH a zero exit AND a numeric pid — driven, not scanned`() {
    // A source scan that only asserts both literals are present passes `&&` → `||` and an exit check
    // computed into an unused val. Driving the real function against a stub `adb` is immune to how the
    // predicate is spelled.
    if (System.getProperty("os.name").orEmpty().lowercase().contains("win")) return

    assertTrue("a pid on a zero exit is alive", androidProcessIsAlive(stubAdb("echo 22343", 0), null, "pkg"))
    assertFalse(
      "a pid printed by a FAILING adb is not a live app — `&&` must not become `||`",
      androidProcessIsAlive(stubAdb("echo 22343", 1), null, "pkg"),
    )
    assertFalse(
      "adb chatter on the merged stream is not a pid, even on a zero exit",
      androidProcessIsAlive(stubAdb("echo \"error: device 'emulator-5554' not found\"", 0), null, "pkg"),
    )
    assertFalse("silence on a zero exit is not a pid", androidProcessIsAlive(stubAdb("true", 0), null, "pkg"))
    assertFalse("a non-numeric token is not a pid", androidProcessIsAlive(stubAdb("echo notapid", 0), null, "pkg"))
  }

  @Test fun `androidProcessIsAlive is really bounded — a hanging adb returns false, it does not wedge`() {
    if (System.getProperty("os.name").orEmpty().lowercase().contains("win")) return
    val started = System.currentTimeMillis()
    // Prints a pid and then hangs. `readText`-before-`waitFor` blocks here until the child is reaped;
    // `waitFor`-before-`readText` returns at the timeout, which is the whole point of the ordering.
    assertFalse(androidProcessIsAlive(stubAdb("echo 22343; sleep 30", 0), null, "pkg"))
    val elapsed = System.currentTimeMillis() - started
    assertTrue("must return at the bound, not at the child's convenience (took ${elapsed}ms)", elapsed < 10_000)
  }

  /** A throwaway executable that impersonates `adb`: runs [script], then exits [exitCode]. */
  private fun stubAdb(script: String, exitCode: Int): String {
    val f = File.createTempFile("hotswan-stub-adb-", ".sh")
    f.writeText("#!/bin/sh\n$script\nexit $exitCode\n")
    f.setExecutable(true)
    f.deleteOnExit()
    return f.absolutePath
  }

  // ═════════════ the disk glob, on a real directory tree ═════════════

  @Test fun `the glob finds AGP's listings at their real depth and resolves from them`() {
    val module = tempModule()
    listing(module, "build/outputs/apk/demo/debug", flavoredDemoDebugListing)
    listing(module, "build/outputs/apk/prod/debug", flavoredProdDebugListing)
    File(module, "build/hotswan-v2/interp/demoDebug").mkdirs()
    File(module, "build/hotswan-v2/interp/prodDebug").mkdirs()
    assertEquals("DemoDebug", probeVariantSuffixIn(module, running(flavoredDemoAppId)))
    assertNull("…and it still declines when nothing is running", probeVariantSuffixIn(module, running()))
  }

  @Test fun `build-intermediates listings are NOT in the glob, and that is a correctness line`() {
    // Every AGP library writes `build/intermediates/aapt_friendly_merged_manifests/<variant>/…/
    // output-metadata.json`, `"version": 3`, well-formed, carrying the library's own namespace as its
    // `applicationId`. Widening the glob by one directory turns every library in a reload into a
    // phantom candidate for a package no device is running.
    val library = tempModule()
    listing(
      library,
      "build/intermediates/aapt_friendly_merged_manifests/demoDebug/processDemoDebugManifest/aapt",
      flavoredDemoDebugListing.replace(flavoredDemoAppId, "com.example.flavored.feature.home.impl"),
    )
    File(library, "build/hotswan-v2/interp/demoDebug").mkdirs()
    File(library, "build/outputs/logs").mkdirs()
    assertNull(
      "a library's intermediates must never become a candidate",
      probeVariantSuffixIn(library, deviceMustNotBeAsked),
    )
    // And correctness must not rest on a library's `build/outputs/` being empty: assembling androidTest
    // puts a real listing there, with the test applicationId and `variantName` `debugAndroidTest`. What
    // rejects it is the `interp/` intersection (`debugAndroidTest` is not a variant HotSwan
    // instrumented), not its absence.
    listing(
      library,
      "build/outputs/apk/androidTest/demo/debug",
      flavoredDemoDebugListing
        .replace("\"demoDebug\"", "\"demoDebugAndroidTest\"")
        .replace(flavoredDemoAppId, "com.example.flavored.feature.home.impl.test"),
    )
    assertNull(
      "an androidTest listing is not a reloadable variant either",
      probeVariantSuffixIn(library, deviceMustNotBeAsked),
    )
  }

  @Test fun `a module with no build directory at all declines without touching the device`() {
    assertNull(probeVariantSuffixIn(tempModule(), deviceMustNotBeAsked))
  }

  @Test fun `an assembled module HotSwan has not instrumented declines`() {
    val module = tempModule()
    listing(module, "build/outputs/apk/demo/debug", flavoredDemoDebugListing)
    assertNull("no build/hotswan-v2/interp ⇒ no task to name", probeVariantSuffixIn(module, deviceMustNotBeAsked))
    File(module, "build/hotswan-v2/interp").mkdirs() // present but empty
    assertNull(probeVariantSuffixIn(module, deviceMustNotBeAsked))
  }

  private fun tempModule(): File =
    File.createTempFile("hotswan-probe-", "").let {
      it.delete()
      it.mkdirs()
      it.deleteOnExit()
      it
    }

  private fun listing(module: File, relativeDir: String, body: String) {
    val dir = File(module, relativeDir)
    dir.mkdirs()
    File(dir, "output-metadata.json").writeText(body)
  }

  // ═════════════ the parser: it is the only thing standing between us and a wrong answer ═════════════

  @Test fun `the real AGP bodies parse to the exact pair AGP computed`() {
    assertEquals(flavoredDemoAppId to "demoDebug", parseAgpOutputListing(flavoredDemoDebugListing))
    assertEquals(flavoredProdAppId to "prodDebug", parseAgpOutputListing(flavoredProdDebugListing))
    assertEquals("com.example.plain" to "debug", parseAgpOutputListing(plainDebugListing))
  }

  @Test fun `versionCode and versionName must not be read as the schema version`() {
    // Both live inside `elements` in every real body. A `"version"` pattern without its closing quote
    // reads `"versionCode": 8` first and refuses every listing AGP ever wrote: a silent, total decline
    // that no other test in this file would notice, because declining is always "safe".
    assertEquals(flavoredDemoAppId to "demoDebug", parseAgpOutputListing(flavoredDemoDebugListing))
    assertTrue("the fixture must actually contain the decoys", flavoredDemoDebugListing.contains("\"versionCode\": 8"))
    assertTrue(flavoredDemoDebugListing.contains("\"versionName\": \"0.1.2\""))
  }

  @Test fun `an unrecognised schema version is refused rather than read anyway`() {
    // A future AGP may move or re-mean these keys. Reading them regardless is how a probe starts
    // producing confident wrong answers; refusing costs only the text scan.
    assertNull(parseAgpOutputListing(flavoredDemoDebugListing.replace("\"version\": 3", "\"version\": 4")))
    assertNull(parseAgpOutputListing("{}"))
    assertNull(parseAgpOutputListing("not json at all"))
  }

  @Test fun `a listing missing either key is refused`() {
    assertNull(parseAgpOutputListing(flavoredDemoDebugListing.replace("\"applicationId\": \"$flavoredDemoAppId\"", "\"applicationId\": \"\"")))
    assertNull(parseAgpOutputListing(flavoredDemoDebugListing.replace("\"variantName\": \"demoDebug\"", "\"variantName\": \"  \"")))
  }

  @Test fun `capitalize matches the suffix the task name is actually built from`() {
    assertEquals("DemoDebug", capitalizeVariantName("demoDebug"))
    assertEquals("Debug", capitalizeVariantName("debug"))
    assertEquals("Main", capitalizeVariantName("Main"))
    assertEquals("", capitalizeVariantName(""))
  }

  // ═════════════ the cost properties, pinned ═════════════

  @Test fun `the probe is PRE-Gradle, so it must not fork its own adb devices`() {
    // `IdleAndPerSaveCostTest` pins the count of raw `listAdbDeviceSerials(` call sites at four. This is
    // the same line drawn from the other side: the probe's serials arrive from the caller, which took
    // them from the memo microseconds earlier, and a fresher list here could only let the two disagree.
    for (member in listOf(
      "private fun probeVariantSuffix(",
      "private fun runningApplicationIds(",
    )) {
      val body = memberBody("HotReloadService.kt", member)
      assertFalse("$member is pre-Gradle and must not enumerate devices itself", body.contains("listAdbDeviceSerials("))
      assertFalse("$member must take the device list from its caller", body.contains("connectedAndroidSerialsCached("))
    }
    // These two are declared at column 0, and `IdleAndPerSaveCostTest.declarationHead` requires two
    // leading spaces, so a raw fork added inside either is still counted by its `== 4` budget (which is
    // per occurrence and independent of attribution) but would be blamed on the nearest preceding
    // indented declaration in the message. The count still bites; only the diagnostic misleads. Pinned
    // here directly so the two functions are checked by name regardless.
    for (fn in listOf("internal fun probeVariantSuffixIn(", "internal fun androidProcessIsAlive(")) {
      val body = topLevelBody("HotReloadService.kt", fn)
      assertFalse("$fn is pre-Gradle and must not enumerate devices itself", body.contains("listAdbDeviceSerials("))
      assertFalse("$fn must take the device list from its caller", body.contains("connectedAndroidSerialsCached("))
    }
    assertTrue(
      "…and the caller's list is the memo-backed one the leg plan was built from",
      normalize(pluginSource("HotReloadService.kt")).contains("val liveSerials = liveSelectedSerials(settings) val plan = planReloadTargets(liveSerials)"),
    )
  }

  @Test fun `every pidof is bounded, with waitFor BEFORE readText`() {
    // `detectForegroundPackageOn` reads first and waits second, so its declared 5 s is not a bound at
    // all: a wedged adb blocks in `readText` forever. That is survivable on a post-Gradle recovery path
    // and would hang every save here.
    val body = topLevelBody("HotReloadService.kt", "internal fun androidProcessIsAlive(")
    val wait = body.indexOf("waitFor(PIDOF_PROBE_TIMEOUT_MS")
    val read = body.indexOf("readText()")
    assertNotEquals("the per-fork bound must read the named constant", -1, wait)
    assertNotEquals(-1, read)
    assertTrue("waitFor must come BEFORE readText, or the bound is decorative", wait < read)
    assertTrue("a timed-out fork must be reaped, not leaked", body.contains("destroyForcibly()"))
    // …and the whole fan-out needs its own ceiling, or `|candidates| x |serials|` forks are unbounded.
    // Both halves are pinned: a deadline that is computed but never consulted is not a budget.
    val fanOut = memberBody("HotReloadService.kt", "private fun runningApplicationIds(")
    assertTrue("the budget must be computed", fanOut.contains("System.currentTimeMillis() + PIDOF_PROBE_BUDGET_MS"))
    assertTrue(
      "…and it must be ENFORCED inside the loop, as a decline",
      fanOut.contains("if (System.currentTimeMillis() >= deadline) return running"),
    )
  }

  @Test fun `adb chatter on stderr must not be read as a running process`() {
    // `redirectErrorStream(true)` puts `error: device 'emulator-5554' not found` on the same stream as
    // the PIDs. "Output is non-empty" would read a dead device as a running app and hand the caller a
    // confident wrong variant, the one failure mode this design has no other defence against.
    // Asserting that both literals are present is not enough (`&&` → `||`, or an exit check computed
    // into an unused val, would pass), so the whole predicate is pinned here; the behavioural proof is
    // `androidProcessIsAlive requires BOTH …` above, which is immune to how it is spelled.
    val body = topLevelBody("HotReloadService.kt", "internal fun androidProcessIsAlive(")
    assertTrue(
      "the exit check and the pid check must be ONE conjunction, not two neighbouring mentions",
      body.contains(
        "p.exitValue() == 0 && out.trim().split(Regex(\"\\\\s+\")).any { it.toIntOrNull() != null }",
      ),
    )
  }

  @Test fun `a sole candidate must not cost a process fork`() {
    // Answer-identical by construction: with one candidate, "exactly one running" returns that same
    // variant and "zero running" falls to the single-candidate rule, which returns it too. So the fork
    // could not change the answer, and it would land on every save of every single-flavour project,
    // which is most of them. `deviceMustNotBeAsked` fails the test if the branch is reordered.
    assertEquals("Debug", resolveComplete(listOf(plainDebugListing), listOf("debug"), deviceMustNotBeAsked))
  }

  @Test fun `the probe only upgrades a BARE build type, never a resolved flavour or Main`() {
    // The probe answers for the app module. A library whose own scan produced `Main` (AGP-KMP) or a real
    // flavoured variant is already right, and overwriting it would be the probe inventing a task name for
    // a module it never looked at.
    val src = normalize(pluginSource("HotReloadService.kt"))
    assertTrue(
      "the upgrade must be gated on the scan having produced exactly the bare build type",
      src.contains("probedSuffix != null && scanned == HotReloadTaskSuffix.Resolved(buildTypeCap) ->"),
    )
    // And the gate is meaningful only because those other outcomes are structurally unequal to it.
    assertNotEquals(HotReloadTaskSuffix.Resolved("Debug"), HotReloadTaskSuffix.Resolved("Main"))
    assertNotEquals(HotReloadTaskSuffix.Resolved("Debug"), HotReloadTaskSuffix.Resolved("DevDebug"))
    assertEquals(HotReloadTaskSuffix.Resolved("Debug"), HotReloadTaskSuffix.Resolved("Debug"))
  }

  @Test fun `pidof is memoised per (serial, applicationId), and the disk leg is NOT`() {
    // The disk leg is ~0.1 ms; the whole per-save cost is the forks (tens of ms with two candidates,
    // near zero with one). Because the probe deliberately outranks the memo it re-derives on every
    // save, so a save burst would pay that fork count each time for an answer that cannot change between
    // two keystrokes. This is TTL-on-the-fork, not memo-first ordering, which would restore the residual.
    val fanOut = memberBody("HotReloadService.kt", "private fun runningApplicationIds(")
    assertTrue("the fan-out must go through the memo", fanOut.contains("androidProcessIsAliveCached(adb, serial, applicationId)"))
    val memo = memberBody("HotReloadService.kt", "private fun androidProcessIsAliveCached(")
    assertTrue("keyed by BOTH serial and applicationId", memo.contains("\"\${serial.orEmpty()}\\u0000\$applicationId\""))
    assertTrue("…and it must read the shared freshness rule", memo.contains("memoIsFresh(stamp, now, PIDOF_MEMO_TTL_MS)"))
    // The window must not silently outlive a flavour switch: it is bounded by an app launch, so it has to
    // stay in the same order as the device memo it is named after.
    assertEquals(CONNECTED_ANDROID_MEMO_TTL_MS, 3_000L)
    // …and the disk leg stays unmemoised, so a rebuild is picked up on the very next save.
    val disk = topLevelBody("HotReloadService.kt", "internal fun probeVariantSuffixIn(")
    assertFalse("the listings must be re-read every save", disk.contains("Memo") || disk.contains("memoIsFresh"))
  }

  @Test fun `one build-script read per module, not two`() {
    // `moduleIsAgpKmpLibrary` must not re-read the file `readModuleBuildScript` has just read: a probe
    // hit must evaluate `scanned` to test its gate, which would put two full reads per module on the
    // hot path.
    val src = normalize(pluginSource("HotReloadService.kt"))
    assertTrue(
      "the scan must reuse the text already read",
      src.contains("val buildScriptText = readModuleBuildScript(modulePath).orEmpty()") &&
        src.contains("isAgpKmpLibrary = scriptIsAgpKmpLibrary(buildScriptText)"),
    )
    assertFalse(
      "the file-reading variant must be gone, not merely unused",
      src.contains("moduleIsAgpKmpLibrary"),
    )
    // …and the extracted predicate must still be the same predicate. A catalog key in camelCase stays one word in
    // the accessor, while a kebab-case key (`android-kotlin-multiplatform-library`) becomes a dotted accessor
    // (#37: missing it sent a library to a `hotReloadDebug` that does not exist).
    assertTrue("canonical camelCase alias", scriptIsAgpKmpLibrary("""alias(libs.plugins.androidMultiplatformLibrary)"""))
    assertTrue("kebab-case catalog key", scriptIsAgpKmpLibrary("""alias(libs.plugins.android.kotlin.multiplatform.library)"""))
    assertTrue("snake_case catalog key", scriptIsAgpKmpLibrary("""alias(libs.plugins.android_kotlin_multiplatform_library)"""))
    assertFalse("the Kotlin Multiplatform plugin alone is not", scriptIsAgpKmpLibrary("""alias(libs.plugins.kotlin.multiplatform)"""))
    assertTrue("all-lowercase alias — deliberately also accepted", scriptIsAgpKmpLibrary("""alias(libs.plugins.multiplatformlibrary)"""))
    assertTrue("direct plugin id", scriptIsAgpKmpLibrary("""id("com.android.kotlin.multiplatform.library")"""))
    assertFalse("an unreadable/absent build script is not an AGP-KMP library", scriptIsAgpKmpLibrary(""))
    assertFalse("a plain AGP library is not", scriptIsAgpKmpLibrary("""id("com.android.library")"""))
  }

  @Test fun `a memoised reload still reads no build script when no probe is in hand`() {
    // The memo's whole point is to skip work. Making the scan eager to feed the new gate would put a
    // build-script read (and an AGP-KMP detection read) back on every memoised save.
    val src = normalize(pluginSource("HotReloadService.kt"))
    assertTrue(
      "the scan must stay lazy, or the memo path pays for a gate it does not use",
      src.contains("val scanned: HotReloadTaskSuffix by lazy(LazyThreadSafetyMode.NONE) {"),
    )
  }

  @Test fun `a probe-supplied task name is forgettable, exactly like a remembered one`() {
    // The probe writes the memo, so a task name it got wrong would otherwise sit there being read back
    // by every save on which the probe declines, with nothing able to drop it: the self-heal only forgets
    // modules that rode on the memo. Recording the probe's modules there closes that loop.
    val src = normalize(pluginSource("HotReloadService.kt"))
    val probeWrite = src.indexOf("resolvedSuffixCache[modulePath] = probedSuffix")
    assertNotEquals(-1, probeWrite)
    val forgetRegistration = src.indexOf("memoisedModules += modulePath", probeWrite)
    assertNotEquals("a probe hit must register for the self-heal too", -1, forgetRegistration)
    assertTrue(
      "…within the same branch",
      forgetRegistration - probeWrite < 200,
    )
  }

  @Test fun `only Android serials are probed`() {
    // A simultaneous Android+iOS selection carries `ios:<udid>` entries and the Desktop pseudo-device.
    // Handing those to `adb -s` is a guaranteed-failing fork per save, per candidate.
    assertEquals(
      listOf("emulator-5554"),
      androidSerialsIn(listOf("emulator-5554", DESKTOP_DEVICE_SERIAL, IOS_SERIAL_PREFIX + "ABC-123", "  ")),
    )
    assertEquals(
      emptyList<String>(),
      androidSerialsIn(listOf(DESKTOP_DEVICE_SERIAL, IOS_SERIAL_PREFIX + "ABC-123")),
    )
    // Read from the constants, and pinned against them: a literal `ios:` in the filter would pass a
    // hand-written fixture and let every real `iossim:<udid>` through to `adb -s`.
    assertEquals("iossim:", IOS_SERIAL_PREFIX)
    assertEquals("desktop", DESKTOP_DEVICE_SERIAL)
    assertEquals(listOf("emulator-5554", "R5CT31"), androidSerialsIn(listOf("emulator-5554", "R5CT31")))
  }

  @Test fun `the probe's notice names the module, the task, the provenance and the override`() {
    val line = probedVariantNotice(":app", "DemoDebug")
    assertTrue(line.contains(":app"))
    assertTrue(line.contains("hotReloadDemoDebug"))
    assertTrue("the user must be able to disbelieve it — say where it came from", line.contains("device"))
    assertTrue(line.contains("Build Variant"))
    assertNotEquals(
      "routine, not a failure — classifyLogColor paints `failed`/`error` red",
      LogColor.ERROR,
      classifyLogColor(line),
    )
    assertEquals(
      "…and the sibling notice must classify identically, or one provenance looks scarier than the other",
      classifyLogColor(rememberedVariantNotice(":app", "DemoDebug")),
      classifyLogColor(line),
    )
    assertFalse(
      "it must not collide with the recovery path's marker — the recovery must be provably unarmed",
      line.contains("auto-detected variant"),
    )
  }

  // ─── source-scan plumbing (mirrors IdleAndPerSaveCostTest / PersistedVariantMemoTest) ───

  private fun rawPluginSource(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "plugin/src/main/kotlin")) {
        File(dir, "$prefix/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }
          ?.let { return it.readText() }
      }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  /** Comment-stripped, so a scan pins code and never a sentence in a KDoc that describes it. */
  private fun pluginSource(relative: String): String =
    rawPluginSource(relative).lines()
      .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
      .joinToString("\n") { it.substringBefore("//") }

  private fun normalize(src: String): String = src.replace(Regex("""\s+"""), " ")

  /**
   * Where one class member ends. Two-space indent, matching `IdleAndPerSaveCostTest`'s; it must not be
   * reused for a top-level function, whose statements sit at that same two-space indent and would end
   * the slice at its first `val`.
   */
  private val memberBoundary = Regex("""\n  (?:@|private |internal |public |fun |val |var |companion )""")

  /** Where one top-level declaration ends: the next one, at column 0. */
  private val topLevelBoundary = Regex("""\n(?:@|private |internal |public |fun |val |var )""")

  private fun slice(file: String, signature: String, boundary: Regex): String {
    val src = pluginSource(file)
    val from = src.indexOf(signature)
    assertNotEquals("$signature must still exist in $file", -1, from)
    val to = boundary.find(src, from + signature.length)?.range?.first ?: src.length
    val body = src.substring(from, to)
    assertTrue(
      "the slice for $signature collapsed to its signature — the boundary regex no longer matches this " +
        "declaration shape, and every negative assertion over it would be vacuously green",
      body.lines().size > 2,
    )
    return normalize(body)
  }

  private fun memberBody(file: String, signature: String): String = slice(file, signature, memberBoundary)

  private fun topLevelBody(file: String, signature: String): String = slice(file, signature, topLevelBoundary)
}
