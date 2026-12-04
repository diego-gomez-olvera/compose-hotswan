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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObject
import kotlinx.cinterop.interpretCPointer
import kotlinx.cinterop.interpretObjCPointerOrNull
import kotlinx.cinterop.objcPtr
import kotlinx.cinterop.pointed
import kotlinx.cinterop.rawValue
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.value
import platform.Foundation.NSClassFromString
import platform.Foundation.NSError
import platform.Foundation.NSStringFromClass
import platform.UIKit.UIViewController
import platform.darwin.NSObject
import platform.objc.class_addMethod
import platform.objc.object_getClass
import platform.objc.sel_registerName

// ─── the runtime fixture: an ObjC class hand-implementing KN's @Throws export convention ───────────
//
// KN exports a `@Throws` top-level function only as `+<name>AndReturnError:` with the standard ObjC
// error convention: on a Kotlin throw the bridge returns nil and writes an NSError through the out-param;
// on success it returns the object and leaves the slot alone. A real second KN image cannot be dlopen'd
// inside a unit test (and a real bridge trap would abort the test host), so the convention is reproduced
// with `objc_allocateClassPair` + IMPs, the same ObjC-runtime layer the container drives. This does not
// prove that a real `@Throws`-exported Kotlin entry in a dlopen'd image produces these exact semantics.

/**
 * The fixture's ObjC identity. A Kotlin `NSObject` subclass rather than `objc_allocateClassPair`: bridging
 * a hand-allocated (unrealized) class pair through KN's `ObjCClass` machinery aborts with "no class for
 * metaclass" (KN messages the class object while wrapping it), whereas a KN-defined class is registered
 * and realized by the runtime itself, so its metaclass is a normal target for `class_addMethod`. The
 * runtime name is KN-mangled and opaque, which is fine: every entry point under test takes it as data.
 */
private class HotSwanErrorBridgeFixtureAnchor : NSObject()

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private object ErrorBridgeFixture {
    /** Kept alive for the whole test binary so the borrowed pointers the IMPs hand out stay valid. */
    val bridgedError: NSError by lazy { NSError.errorWithDomain("HotSwanErrorBridgeFixture", 42L, null) }
    val okVC: UIViewController by lazy { UIViewController(nibName = null, bundle = null) }
    val plainVC: UIViewController by lazy { UIViewController(nibName = null, bundle = null) }

    /** Keeps the anchor instance (and with it the registered class) trivially reachable. */
    private val anchor: HotSwanErrorBridgeFixtureAnchor by lazy { HotSwanErrorBridgeFixtureAnchor() }

    /** Registered once per process; safe under any test order. */
    val className: String by lazy { register() }

    private fun register(): String {
        // Instantiating the Kotlin subclass is what makes KN register its ObjC class.
        val runtimeClass = object_getClass(anchor) ?: error("anchor has no runtime class")
        val name = NSStringFromClass(runtimeClass)
        val cls = NSClassFromString(name) ?: error("anchor class not resolvable as $name")
        val meta = object_getClass(cls as ObjCObject) ?: error("metaclass unavailable")
        // Class methods live on the metaclass. "@@:^@" = id (id, SEL, NSError**); "@@:" = id (id, SEL).
        class_addMethod(
            meta, sel_registerName("fixtureThrowingEntryAndReturnError:"),
            staticCFunction(::fixtureThrowingEntryImp).reinterpret(), "@@:^@",
        )
        class_addMethod(
            meta, sel_registerName("fixtureOkEntryAndReturnError:"),
            staticCFunction(::fixtureOkEntryImp).reinterpret(), "@@:^@",
        )
        class_addMethod(
            meta, sel_registerName("fixtureBothEntry"),
            staticCFunction(::fixtureBothPlainImp).reinterpret(), "@@:",
        )
        class_addMethod(
            meta, sel_registerName("fixtureBothEntryAndReturnError:"),
            staticCFunction(::fixtureOkEntryImp).reinterpret(), "@@:^@",
        )
        // The cross-channel shapes: the entry's throw was caught Kotlin-side inside the reload image
        // ([hotSwanContainEntryThrow]), so the ObjC layer sees a normal return of the throwaway VC and, on
        // the @Throws shape, no error. Only the env flag carries the truth.
        class_addMethod(
            meta, sel_registerName("fixtureContainedPlainEntry"),
            staticCFunction(::fixtureContainedPlainImp).reinterpret(), "@@:",
        )
        class_addMethod(
            meta, sel_registerName("fixtureContainedEntryAndReturnError:"),
            staticCFunction(::fixtureContainedErrorVariantImp).reinterpret(), "@@:^@",
        )
        // A plain (non-`@Throws`) entry whose app-own statements threw and whose compiler-injected
        // `catch (t: Throwable) { return hotSwanContainEntryBodyThrow(t) }` handled it. This is the shape a
        // real reloaded entry presents to the container.
        class_addMethod(
            meta, sel_registerName("fixtureEntryBodyThrewEntry"),
            staticCFunction(::fixtureEntryBodyThrewImp).reinterpret(), "@@:",
        )
        return name
    }

    /**
     * Keeps the view controller the body-throw handler produced alive for the duration of the resolve. The
     * IMP hands out a borrowed pointer, so a purely local value could be deallocated before the container
     * interprets it.
     */
    var entryBodyThrowResult: UIViewController? = null
}

/** `+fixtureThrowingEntryAndReturnError:`, the bridged-throw shape: write the NSError, return nil. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun fixtureThrowingEntryImp(
    self: COpaquePointer?,
    sel: COpaquePointer?,
    errPtr: COpaquePointer?,
): COpaquePointer? {
    val errorPtr: COpaquePointer? = interpretCPointer(ErrorBridgeFixture.bridgedError.objcPtr())
    errPtr?.reinterpret<COpaquePointerVar>()?.pointed?.value = errorPtr
    return null
}

/** `+fixtureOkEntryAndReturnError:`, the bridged-success shape: return the VC, leave the slot alone. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun fixtureOkEntryImp(
    self: COpaquePointer?,
    sel: COpaquePointer?,
    errPtr: COpaquePointer?,
): COpaquePointer? = interpretCPointer(ErrorBridgeFixture.okVC.objcPtr())

/** `+fixtureBothEntry`, a plain zero-argument entry next to an error-bridged twin. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun fixtureBothPlainImp(
    self: COpaquePointer?,
    sel: COpaquePointer?,
): COpaquePointer? = interpretCPointer(ErrorBridgeFixture.plainVC.objcPtr())

/** `+fixtureContainedPlainEntry`, a plain entry whose throw the reload image caught Kotlin-side. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun fixtureContainedPlainImp(
    self: COpaquePointer?,
    sel: COpaquePointer?,
): COpaquePointer? {
    hotSwanRecordEntryThrowForContainer("TypeCastException: simulated contained ctor throw")
    return interpretCPointer(ErrorBridgeFixture.okVC.objcPtr()) // the throwaway the wrap returned
}

/** `+fixtureContainedEntryAndReturnError:`, a @Throws entry whose throw was caught below the bridge. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun fixtureContainedErrorVariantImp(
    self: COpaquePointer?,
    sel: COpaquePointer?,
    errPtr: COpaquePointer?,
): COpaquePointer? {
    hotSwanRecordEntryThrowForContainer("TypeCastException: simulated contained ctor throw")
    return interpretCPointer(ErrorBridgeFixture.okVC.objcPtr()) // normal return, no error written
}

/**
 * `+fixtureEntryBodyThrewEntry`: a plain entry whose own statements threw, run through the exact `catch`
 * arm the compiler injects. Nothing here simulates the flag: the containment handler itself decides,
 * records and returns the throwaway, so this joins the compiler half to the container half through the
 * real function.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun fixtureEntryBodyThrewImp(
    self: COpaquePointer?,
    sel: COpaquePointer?,
): COpaquePointer? {
    val vc = try {
        // Stands in for `startKoin { … }` / `DaggerAppComponent.create()`: an app-own statement before the
        // ComposeUIViewController call.
        error("no definition found for HttpClient")
    } catch (t: Throwable) {
        hotSwanContainEntryBodyThrow(t, isReloadImage = true, envKey = HOTSWAN_ENTRY_THREW_ENV)
    }
    ErrorBridgeFixture.entryBodyThrowResult = vc
    return interpretCPointer(vc.objcPtr())
}

/**
 * The `@Throws`/NSError half of entry resolution: the container-side calling convention for KN's
 * error-bridged export ([invokeIdClassMethodWithError]) and its integration into
 * [HotSwanReloadContainerViewController.resolveViewController], plus the pure candidate and diagnostic
 * widenings that make a `@Throws`-only facade resolvable at all.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class HotSwanEntryErrorBridgeTest {

    // ── the invoke primitive ───────────────────────────────────────────────────────────────────────

    @Test
    fun anUndeclaredSelectorOrClassIsReportedAsNotDeclaredWithoutInvokingAnything() {
        assertIs<HotSwanErrorBridgedCall.NotDeclared>(
            invokeIdClassMethodWithError(ErrorBridgeFixture.className, "missingAndReturnError:"),
        )
        assertIs<HotSwanErrorBridgedCall.NotDeclared>(
            invokeIdClassMethodWithError("NoSuchClass_ZZZ", "fixtureThrowingEntryAndReturnError:"),
        )
    }

    @Test
    fun aBridgedThrowComesBackAsAnNSErrorResultInsteadOfAnAbort() {
        // The escape exercised end to end at the calling-convention level: nil result + written error slot
        // ⇒ the Kotlin throw was bridged, the process is alive, and the caller knows.
        val result = invokeIdClassMethodWithError(
            ErrorBridgeFixture.className,
            "fixtureThrowingEntryAndReturnError:",
        )
        val threw = assertIs<HotSwanErrorBridgedCall.ThrewNSError>(result)
        assertNotNull(threw.description, "the NSError's description should be readable in-image")
        assertTrue(
            threw.description!!.contains("HotSwanErrorBridgeFixture"),
            "expected the fixture error domain in: ${threw.description}",
        )
    }

    @Test
    fun aBridgedSuccessReturnsTheObjectAndNoError() {
        val result = invokeIdClassMethodWithError(
            ErrorBridgeFixture.className,
            "fixtureOkEntryAndReturnError:",
        )
        val returned = assertIs<HotSwanErrorBridgedCall.Returned>(result)
        val vc = interpretObjCPointerOrNull<UIViewController>(assertNotNull(returned.raw).rawValue)
        assertEquals(ErrorBridgeFixture.okVC, vc, "the bridged success must yield the entry's own VC")
    }

    // ── resolveViewController integration: candidate → plain → error-variant → outcome ─────────────

    @Test
    fun resolverTurnsABridgedThrowIntoEntryThrewAndStopsProbing() {
        val container = HotSwanReloadContainerViewController()
        container.entryFunction = "FixtureThrowingEntry"
        val resolution = container.resolveViewController(ErrorBridgeFixture.className)
        val threw = assertIs<HotSwanEntryResolution.EntryThrew>(
            resolution,
            "a bridged throw is an ENTRY failure, not a not-found",
        )
        assertTrue(threw.reason.contains("AndReturnError:"), threw.reason)
    }

    @Test
    fun resolverResolvesAThrowsOnlyEntryThroughItsErrorVariant() {
        // A `@Throws` export declares only `+<sel>AndReturnError:`. Without the error-variant probe this app
        // is a grey placeholder; with it, it resolves.
        val container = HotSwanReloadContainerViewController()
        container.entryFunction = "FixtureOkEntry"
        val resolution = container.resolveViewController(ErrorBridgeFixture.className)
        val resolved = assertIs<HotSwanEntryResolution.Resolved>(resolution)
        assertEquals(ErrorBridgeFixture.okVC, resolved.vc)
    }

    @Test
    fun resolverStillPrefersThePlainSelectorWhenBothShapesExist() {
        // Byte-identical behaviour for every app that resolves through the plain probe: it fires first, so
        // an error-bridged twin can never shadow or reorder an existing resolution. The fixture declares
        // both, returning different view controllers, so a wrong order cannot pass.
        val container = HotSwanReloadContainerViewController()
        container.entryFunction = "FixtureBothEntry"
        val resolution = container.resolveViewController(ErrorBridgeFixture.className)
        val resolved = assertIs<HotSwanEntryResolution.Resolved>(resolution)
        assertEquals(ErrorBridgeFixture.plainVC, resolved.vc, "the PLAIN selector must win")
    }

    @Test
    fun resolverReportsNotFoundForAFacadeWithNoUsableEntryExactlyAsBefore() {
        val container = HotSwanReloadContainerViewController()
        assertIs<HotSwanEntryResolution.NotFound>(container.resolveViewController("NSDate"))
        assertIs<HotSwanEntryResolution.NotFound>(container.resolveViewController("NoSuchClass_ZZZ"))
    }

    @Test
    fun aKotlinSideContainedThrowOnThePlainPathBecomesEntryThrewNotAnEmbeddedPlaceholder() {
        // The reload image's [hotSwanContainEntryThrow] caught the throw, so the ObjC layer sees a normal
        // return of a throwaway VC. Only the env flag says otherwise: the resolver must read it and refuse
        // to adopt what came back.
        val container = HotSwanReloadContainerViewController()
        container.entryFunction = "FixtureContainedPlainEntry"
        val resolution = container.resolveViewController(ErrorBridgeFixture.className)
        val threw = assertIs<HotSwanEntryResolution.EntryThrew>(
            resolution,
            "a contained throw must never resolve to the throwaway placeholder",
        )
        assertTrue(threw.reason.contains("simulated contained ctor throw"), threw.reason)
        // Consume-once held: the flag must not leak into a later resolution.
        assertIs<HotSwanEntryResolution.NotFound>(container.resolveViewController("NSDate"))
    }

    @Test
    fun aKotlinSideContainedThrowBelowAThrowsBridgeAlsoBecomesEntryThrew() {
        // The cross-channel meet: a @Throws bridge that saw a normal return (no NSError) because the
        // Kotlin-side catch fired below it. The Returned path must consult the flag before adopting.
        val container = HotSwanReloadContainerViewController()
        container.entryFunction = "FixtureContainedEntry"
        val resolution = container.resolveViewController(ErrorBridgeFixture.className)
        val threw = assertIs<HotSwanEntryResolution.EntryThrew>(
            resolution,
            "a bridged normal return with the flag set is a contained throw, not a resolution",
        )
        assertTrue(threw.reason.contains("simulated contained ctor throw"), threw.reason)
    }

    @Test
    fun resolverTurnsACompilerInjectedEntryBodyCatchIntoEntryThrewWithoutAnyNewSelector() {
        // End to end through the real handler: the reloaded entry's own DI statement threw, the
        // compiler-injected catch called [hotSwanContainEntryBodyThrow], and the container must abandon the
        // delivered framework instead of embedding the throwaway view controller.
        //
        // The app's own plain `+fixtureEntryBodyThrewEntry` resolves it: no twin, no `…AndReturnError:`, no
        // probe-order change. The containment rides the channel the resolver already reads.
        val container = HotSwanReloadContainerViewController()
        container.entryFunction = "FixtureEntryBodyThrewEntry"
        val resolution = container.resolveViewController(ErrorBridgeFixture.className)
        val threw = assertIs<HotSwanEntryResolution.EntryThrew>(
            resolution,
            "an entry whose own frames threw must be an ENTRY failure, never an embedded placeholder",
        )
        assertTrue(threw.reason.contains("no definition found for HttpClient"), threw.reason)
        assertTrue(
            threw.reason.contains("+fixtureEntryBodyThrewEntry threw"),
            "the PLAIN selector must be the one that resolved it: ${threw.reason}",
        )
        // Consume-once held: the flag must not leak into the next delivery's resolution.
        assertIs<HotSwanEntryResolution.NotFound>(container.resolveViewController("NSDate"))
    }

    // ── the pure widenings ─────────────────────────────────────────────────────────────────────────

    @Test
    fun errorBridgedSelectorShapeIsExactlyOneTrailingErrorArgument() {
        assertTrue(hotSwanIsErrorBridgedSelector("mainViewControllerAndReturnError:"))
        assertFalse(hotSwanIsErrorBridgedSelector("mainViewController"), "no colon, no error param")
        assertFalse(hotSwanIsErrorBridgedSelector("mainViewControllerAppGraph:"), "a real argument")
        assertFalse(
            hotSwanIsErrorBridgedSelector("makeWithGraph:andReturnError:"),
            "arity 2 = a real argument PLUS the error param — the container cannot supply the former",
        )
        assertFalse(hotSwanIsErrorBridgedSelector("fooAndReturnError"), "no trailing colon")
    }

    @Test
    fun candidateDiscoveryAdmitsAThrowsOnlyViewControllerFactoryByItsBaseName() {
        // Discovery stays as narrow as the zero-arg rule: `*ViewController` stem only, and it surfaces the
        // base name; the resolver probes plain-then-error-variant per candidate itself.
        val candidates = hotSwanEntrySelectorCandidates(
            "SomethingElseKt",
            listOf("rootViewControllerAndReturnError:", "doThingAndReturnError:", "alloc"),
        )
        assertTrue(candidates.contains("rootViewController"), "$candidates")
        assertFalse(candidates.contains("rootViewControllerAndReturnError:"), "base name only")
        assertFalse(candidates.contains("doThing"), "non-ViewController stems stay out: $candidates")
    }

    @Test
    fun candidateListStaysByteIdenticalWhenNoThrowsExportExists() {
        // The exact list and order without the error-variant widening, re-asserted against this widening so
        // a change names its culprit.
        assertEquals(
            listOf(
                "mainViewController", "MainViewController", "somethingElse", "SomethingElse",
                "rootViewController",
            ),
            hotSwanEntrySelectorCandidates(
                "SomethingElseKt",
                listOf("rootViewController", "makeViewControllerWithGraph:", "alloc"),
            ),
        )
        // ...and a facade declaring both shapes of the same entry yields the candidate once, not twice.
        assertEquals(
            1,
            hotSwanEntrySelectorCandidates(
                "SomethingElseKt",
                listOf("rootViewController", "rootViewControllerAndReturnError:"),
            ).count { it == "rootViewController" },
        )
    }

    @Test
    fun anErrorBridgedExportIsNeverAccusedOfAnArityMismatch() {
        // `+mainViewControllerAndReturnError:` has a colon, but its one argument is the NSError out-param
        // the resolver supplies itself. Reporting "your entry takes 1 argument(s)" over it would be a
        // misdiagnosis.
        assertNull(
            hotSwanEntryArityMismatch("MainViewController", listOf("mainViewControllerAndReturnError:")),
        )
        // A real argument-taking export is still reported.
        assertEquals(
            "mainViewControllerAppGraph:",
            hotSwanEntryArityMismatch(
                "MainViewController",
                listOf("mainViewControllerAndReturnError:", "mainViewControllerAppGraph:"),
            ),
        )
    }
}
