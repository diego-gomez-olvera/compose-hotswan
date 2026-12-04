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
package com.skydoves.compose.hotswan.ios

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.cstr
import kotlinx.cinterop.interpretObjCPointerOrNull
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.rawValue
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIColor
import platform.UIKit.UIViewController
// UIViewController containment is an ObjC *category* -> a KN top-level extension needing an import.
import platform.UIKit.childViewControllers
import platform.posix.RTLD_LOCAL
import platform.posix.RTLD_NOW
import platform.posix.dlclose
import platform.posix.dlopen
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Runtime smoke (runs on the iOS simulator via `:iosSimulatorArm64Test`).
 * Proves at runtime the KN interop the compile+link gate cannot:
 *  (1) `dlopen(RTLD_NOW|RTLD_LOCAL)` + flags actually load a real dylib;
 *  (2) the full dynamic class-method chain
 *      `NSClassFromString -> objcPtr -> class_getClassMethod -> IMP reinterpret -> invoke
 *       -> interpretObjCPointerOrNull` yields a usable ObjC object.
 * (dlopen of the reloaded framework and the `Main_iosKt` facade selector are covered by a Swift harness;
 *  this exercises the KN-specific part.)
 */
class HotSwanReloadContainerTest {

    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun dlopenLoadsRealDylibWithRtldFlags() {
        // libobjc is always present in the simulator runtime image.
        val handle = dlopen("/usr/lib/libobjc.A.dylib", RTLD_NOW or RTLD_LOCAL)
        assertNotNull(handle, "dlopen(RTLD_NOW|RTLD_LOCAL) returned null for libobjc")
        dlclose(handle)
    }

    @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
    @Test
    fun invokesKnownClassMethodViaImpChain() {
        // +[UIColor blackColor] through the exact chain the reload resolver uses.
        val raw = invokeIdClassMethod("UIColor", "blackColor")
        assertNotNull(raw, "IMP-based class-method call returned null for +[UIColor blackColor]")
        val color = interpretObjCPointerOrNull<UIColor>(raw.rawValue)
        assertNotNull(color, "returned id did not interpret to a UIColor")
        // Prove the object is real & usable (not a dangling/over-released ref).
        assertEquals(UIColor.blackColor, color, "resolved color != canonical +blackColor")
    }

    @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
    @Test
    fun invokesClassMethodReturningFreshObject() {
        // +[NSDate date] returns a fresh (+0 autoreleased) object, which stresses the retain/adopt path more
        // than a cached singleton like +blackColor.
        val raw = invokeIdClassMethod("NSDate", "date")
        assertNotNull(raw, "+[NSDate date] via IMP chain returned null")
        val date = interpretObjCPointerOrNull<NSDate>(raw.rawValue)
        assertNotNull(date, "returned id did not interpret to an NSDate")
        assertTrue(date.timeIntervalSince1970 > 0.0, "NSDate looks invalid")
    }

    @Test
    fun unknownClassResolvesToNull() {
        @OptIn(ExperimentalForeignApi::class)
        assertEquals(null, invokeIdClassMethod("NoSuchClass_ZZZ", "mainViewController"))
    }

    @Test
    fun sweepsLoadedImagesForClassBySuffix() {
        // The baseline resolver finds the app's entry facade by suffix by sweeping loaded images.
        // A class ending in "UIViewController" (UIKit's +UIViewController) is always loaded ->
        // proves the objc_copyImageNames + objc_copyClassNamesForImage scan works at runtime.
        val found = firstLoadedClassNameEndingWith("UIViewController")
        assertNotNull(found, "image sweep did not find any *UIViewController class")
        assertTrue(found.endsWith("UIViewController"), "unexpected match: $found")
    }

    @Test
    fun sweepReturnsNullForAbsentSuffix() {
        assertEquals(null, firstLoadedClassNameEndingWith("NoSuchFacade_ZZZMain_iosKt"))
    }

    @Test
    fun facadeClassNameMatchesKnExportRule() {
        // Lowercase baseName "hotswanreload7" -> ObjC prefix "Hotswanreload7" (first letter capitalised,
        // digits kept, no abbreviation) -> facade "<Prefix>Main_iosKt".
        val base = "hotswanreload7"
        val className = base.replaceFirstChar { it.uppercase() } + "Main_iosKt"
        assertEquals("Hotswanreload7Main_iosKt", className)
    }

    // ---- entry-facade resolution: image identification ---------------------------------

    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun ownImagePathNamesTheRealMachOImageThisCodeIsIn() {
        // The baseline resolver's first and cheapest tier. `dladdr` on an address in this file names the
        // containing image without enumerating anything, which is the only identification that survives every
        // packaging choice: main executable, embedded framework, or the `<App>.debug.dylib` that Xcode 16
        // Debug produces by default (ENABLE_DEBUG_DYLIB=YES) and into which a `isStatic = true` KMP
        // framework's Kotlin is relinked wholesale.
        val path = hotSwanOwnImagePath()
        assertNotNull(path, "dladdr could not name the image this code was compiled into")
        assertTrue(
            NSFileManager.defaultManager.fileExistsAtPath(path),
            "dladdr returned something that is not a loadable file: $path",
        )
    }

    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun ownImagePathRoundTripsThroughTheObjCRuntime() {
        // Identifying the image is only useful if the ObjC runtime accepts that exact path string:
        // `objc_copyClassNamesForImage` matches images by strcmp on their name, so a path that does not
        // round-trip would silently yield "no classes here" and send the resolver to the slow tiers.
        val path = assertNotNull(hotSwanOwnImagePath())
        // Every KN binary registers ObjC classes for its Kotlin runtime, so the empty suffix (which
        // matches the first class in the image, exactly like `String.endsWith("")`) must hit.
        assertNotNull(
            firstClassNameEndingWith("", path),
            "the ObjC runtime does not recognise the image dladdr named: $path",
        )
    }

    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun ownImageTierDoesNotBreakTheFallbackSweep() {
        // Consulting this image first must not make classes in other images unreachable: UIKit lives in a
        // system image, so finding it proves the later tiers still run.
        val fromSystemImage = firstLoadedClassNameEndingWith("UIViewController")
        assertNotNull(fromSystemImage)
        assertTrue(fromSystemImage.endsWith("UIViewController"))
        // ...and a suffix present nowhere must still traverse everything and honestly report nothing.
        assertEquals(null, firstLoadedClassNameEndingWith("NoSuchFacade_ZZZMain_iosKt"))
    }

    // ---- entry-point discovery (name + arity) ------------------------------------------

    @Test
    fun enumeratesTheClassMethodsAKnownClassDeclares() {
        // Both entry discovery and the found-but-unusable diagnostic depend on this enumeration.
        val methods = hotSwanClassMethodNames("NSDate")
        assertTrue(methods.contains("date"), "expected +[NSDate date] among $methods")
    }

    @Test
    fun entrySelectorCandidatesReachAnEntryNamedAfterItsOwnFile() {
        // An app whose `ExampleAppViewController.kt` holds the Compose entry gets facade
        // `SharedExampleAppViewControllerKt` with class method `+exampleAppViewController`. Trying only
        // `mainViewController`/`MainViewController` would leave that app on the grey placeholder while its
        // entry class sits in the loaded images.
        val declared = listOf("exampleAppViewController", "alloc", "new")
        // The fixed-name contract alone cannot reach this app's entry under any input.
        val historicalContract = listOf("mainViewController", "MainViewController")
        assertFalse(historicalContract.contains("exampleAppViewController"))
        assertTrue(
            hotSwanEntrySelectorCandidates("ExampleAppViewControllerKt", declared)
                .contains("exampleAppViewController"),
            "the facade's own name was not derived into a selector candidate",
        )
    }

    @Test
    fun entrySelectorCandidatesStillTryTheHistoricalNameFirst() {
        // Widening must not reorder an app that works today onto a different selector.
        val candidates = hotSwanEntrySelectorCandidates("Main_iosKt", listOf("mainViewController"))
        assertEquals("mainViewController", candidates.first())
    }

    @Test
    fun entrySelectorCandidatesDiscoverAZeroArgViewControllerFactory() {
        // Last resort with no naming convention to lean on: a zero-argument `*ViewController` factory.
        val candidates = hotSwanEntrySelectorCandidates(
            "SomethingElseKt",
            listOf("rootViewController", "makeViewControllerWithGraph:", "alloc"),
        )
        assertTrue(candidates.contains("rootViewController"))
        // Discovery stays narrow on purpose: never invoke something that needs arguments, and never
        // invoke an unrelated factory for its side effects.
        assertFalse(candidates.contains("makeViewControllerWithGraph:"))
        assertFalse(candidates.contains("alloc"))
    }

    @Test
    fun entrySelectorCandidatesNeverProposeAnArgTakingSelector() {
        // `fun exampleAppViewController(appGraph: AppGraph)` exports as `+exampleAppViewControllerAppGraph:`.
        // HotSwan has no AppGraph to supply, so this must be refused rather than guessed at.
        assertEquals(1, hotSwanSelectorArity("exampleAppViewControllerAppGraph:"))
        assertEquals(0, hotSwanSelectorArity("exampleAppViewController"))
        assertFalse(
            hotSwanEntrySelectorCandidates(
                "ExampleAppViewControllerKt",
                listOf("exampleAppViewControllerAppGraph:"),
            ).contains("exampleAppViewControllerAppGraph:"),
        )
    }

    // ---- the compiler-supplied entry function name (exact, not guessed) ---------------------

    @Test
    fun entrySelectorCandidatesCannotReachAJetBrainsInteropEntryWithoutTheEntryFunctionName() {
        // The heuristic's blind spot: a common Compose Multiplatform interop layout puts
        // `fun ComposeEntryPoint()` in `main.ios.kt`, so KN exports `+composeEntryPoint` on facade
        // `SharedMain_iosKt`. None of the three heuristic sources produces it: it is not
        // `mainViewController`, the facade stem is `main_ios`, and discovery only admits
        // `*ViewController`-suffixed selectors. For such apps the warm restart is the only leg they have.
        val declared = listOf("composeEntryPoint", "alloc", "new")
        assertFalse(
            hotSwanEntrySelectorCandidates("Main_iosKt", declared).contains("composeEntryPoint"),
            "the heuristic must be shown to genuinely miss this app, or the fix below proves nothing",
        )
        // Told the name, it is not a guess at all: both spellings KN can export it under are tried, and both
        // come before every heuristic candidate.
        val told = hotSwanEntrySelectorCandidates("Main_iosKt", declared, "ComposeEntryPoint")
        assertEquals(listOf("composeEntryPoint", "ComposeEntryPoint"), told.take(2))
    }

    @Test
    fun entrySelectorsForFunctionOfferBothSpellingsKnActuallyExports() {
        // Why this returns a list: the documented KN rule is "lower-case the first character", which is what
        // a framework exports for `fun MainViewController()` (`+mainViewController`). But a framework can also
        // export `fun ComposeEntryPoint()` as `+ComposeEntryPoint`, so a single decapitalised candidate would
        // probe a spelling that does not exist while the needed selector is right there.
        assertEquals(
            listOf("composeEntryPoint", "ComposeEntryPoint"),
            hotSwanEntrySelectorsForFunction("ComposeEntryPoint"),
        )
        assertEquals(
            listOf("mainViewController", "MainViewController"),
            hotSwanEntrySelectorsForFunction("MainViewController"),
        )
        // An already-lower-case name has one spelling, not two probes of the same string.
        assertEquals(
            listOf("exampleAppViewController"),
            hotSwanEntrySelectorsForFunction("exampleAppViewController"),
        )
        // "" is what a Swift call site and a binary without the compiler-supplied name pass; it means "unknown".
        assertEquals(emptyList(), hotSwanEntrySelectorsForFunction(""))
    }

    @Test
    fun entrySelectorCandidatesAreByteIdenticalWhenNoEntryFunctionIsSupplied() {
        // The load-bearing half of the design: an app whose binary was built by an older plugin passes
        // nothing, and a Swift `hotSwanReloadContainerViewController(entryFacade:)` call site never passes
        // anything. Requiring the exact name would break all of those, so the untold case must resolve
        // through exactly the heuristic list, in exactly its order.
        val declared = listOf("rootViewController", "makeViewControllerWithGraph:", "alloc")
        assertEquals(
            listOf("mainViewController", "MainViewController", "somethingElse", "SomethingElse", "rootViewController"),
            hotSwanEntrySelectorCandidates("SomethingElseKt", declared),
        )
        // ...and supplying a name only prepends (both spellings KN can export it under); it never drops a
        // fallback.
        assertEquals(
            listOf(
                "composeEntryPoint", "ComposeEntryPoint",
                "mainViewController", "MainViewController", "somethingElse", "SomethingElse",
                "rootViewController",
            ),
            hotSwanEntrySelectorCandidates("SomethingElseKt", declared, "ComposeEntryPoint"),
        )
    }

    @Test
    fun entrySelectorCandidatesDoNotDuplicateAnEntryTheHeuristicAlreadyHad() {
        // An app with `fun MainViewController()` must resolve through the same selector and must not have it
        // probed twice: the exact name and candidate #1 coincide.
        val candidates = hotSwanEntrySelectorCandidates("Main_iosKt", listOf("mainViewController"), "MainViewController")
        assertEquals("mainViewController", candidates.first())
        assertEquals(1, candidates.count { it == "mainViewController" })
    }

    @Test
    fun anArityMismatchIsReportedAsOneWhenTheEntryFunctionIsKnown() {
        // An entry like `fun ComposeEntryPointWithUIViewController(createUIViewController: () -> UIViewController)`
        // exports as `+composeEntryPointWithUIViewControllerCreateUIViewController:`. Knowing the entry's name
        // turns "none of the class methods is usable" (which reads like the container cannot see the app)
        // into "your entry takes 1 argument": a named cause with a named remedy.
        val declared = listOf("composeEntryPointWithUIViewControllerCreateUIViewController:", "alloc")
        assertEquals(
            "composeEntryPointWithUIViewControllerCreateUIViewController:",
            hotSwanEntryArityMismatch("ComposeEntryPointWithUIViewController", declared),
        )
        val reason = hotSwanNoEntryPointReason("SharedMain_iosKt", declared, "ComposeEntryPointWithUIViewController")
        assertTrue(reason.contains("takes 1 argument"), "arity not named: $reason")
        assertTrue(reason.contains("ComposeEntryPointWithUIViewController"), "entry not named: $reason")

        // No false accusation: a zero-argument entry that simply is not there must not be reported as an
        // arity problem, and neither must an unknown entry name.
        assertEquals(null, hotSwanEntryArityMismatch("ComposeEntryPoint", listOf("composeEntryPoint")))
        assertEquals(null, hotSwanEntryArityMismatch("", declared))
        assertFalse(hotSwanNoEntryPointReason("SharedMain_iosKt", declared).contains("takes 1 argument"))
    }

    @Test
    fun hostSuppliedBaselineHostsAnEntryOfAnyShape() {
        // An entry that takes a Kotlin-typed DI graph cannot be called by the container, but the host can
        // call it, so it hands over the finished view controller. The facade deliberately does not exist:
        // this must work with no resolvable entry at all.
        val marker = UIViewController(nibName = null, bundle = null)
        val container = hotSwanReloadContainerViewController("NoSuchFacade_ZZZKt") { marker }
        container.view // force viewDidLoad
        assertTrue(
            container.childViewControllers.contains(marker),
            "container fell back to the placeholder instead of hosting the host-supplied baseline",
        )
    }

    // ---- placeholder diagnostics --------------------------------------------------------

    @Test
    fun placeholderReasonsTellTheTwoDistinctFailuresApart() {
        // "No such class anywhere" and "class found, entry unusable" need different messages: an arity
        // mismatch reported as "no loaded class" points the reader at image visibility instead of the entry.
        val noClass = hotSwanNoFacadeClassReason("ExampleAppViewControllerKt", "/x/App.debug.dylib")
        val noEntry = hotSwanNoEntryPointReason(
            "SharedExampleAppViewControllerKt",
            listOf("exampleAppViewControllerAppGraph:", "alloc", "new"),
        )
        assertNotEquals(noClass, noEntry)

        // Case 1 says the class is absent, and names the image searched first so the reader can check it
        // against their own build layout.
        assertTrue(noClass.contains("NO LOADED CLASS"))
        assertTrue(noClass.contains("/x/App.debug.dylib"))

        // Case 2 must never claim the class is missing: that is the misleading half.
        assertFalse(noEntry.contains("NO LOADED CLASS"))
        assertTrue(noEntry.contains("FOUND class SharedExampleAppViewControllerKt"))
        // It must show the selector that does exist, which makes the arity mismatch self-evident...
        assertTrue(noEntry.contains("exampleAppViewControllerAppGraph:"))
        // ...without burying it under plumbing every ObjC class carries...
        assertFalse(noEntry.contains("alloc"))
        // ...and it must name the way out for an entry that genuinely needs arguments.
        assertTrue(noEntry.contains("baseline:"))
    }

    @Test
    fun foundButUnusableReportsHonestlyWhenNothingIsExported() {
        val reason = hotSwanNoEntryPointReason("SharedEmptyKt", listOf("alloc", "new", "_private"))
        assertTrue(reason.contains("none"), "expected an explicit 'none'; got: $reason")
        assertFalse(reason.contains("_private"))
    }
}
