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
import kotlin.test.assertTrue
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.UIKit.UIStatusBarStyle
import platform.UIKit.UIStatusBarStyleDarkContent
import platform.UIKit.UIStatusBarStyleLightContent
import platform.UIKit.UIViewController

/**
 * The two guards that keep the auto-injected reload container ([hotSwanHostInReloadContainer]) sound.
 *
 * Both exist because the compiler injects the host call into the app's entry, and a warm restart re-runs
 * that entry inside the freshly `dlopen`ed image. Without a guard the reload image would install a second
 * container inside the first: one more level of nesting, one more poll timer, per reload.
 */
class HotSwanAutoContainerTest {

  // ── Guard 1: a dlopen'd reload image never installs a container ─────────────────────────────────

  @Test
  fun reloadImageIsRecognisedByLivingUnderTheDeliveryDirectory() {
    // The on-device shape: the container copies `hotswanreload7.framework` into Documents and `dlopen`s
    // `<Documents>/hotswanreload7.framework/hotswanreload7`, so `dladdr` inside that image reports a path
    // under Documents. This is the positive case the guard must catch.
    assertTrue(
      hotSwanIsReloadImage(
        ownImagePath = "/Devices/X/data/Containers/Data/Application/Y/Documents/hotswanreload7.framework/hotswanreload7",
        deliveryDirectory = "/Devices/X/data/Containers/Data/Application/Y/Documents",
      ),
    )
  }

  @Test
  fun theAppsOwnImageIsNotAReloadImage() {
    // The baseline shapes that must all install a container. `<App>.debug.dylib` is the Xcode 16 default
    // (`ENABLE_DEBUG_DYLIB=YES`), where the whole app, including a static KMP framework's Kotlin, is
    // relinked out of the main executable; it still lives in the Bundle, never in Documents.
    val documents = "/Devices/X/data/Containers/Data/Application/Y/Documents"
    for (image in listOf(
      "/Devices/X/data/Containers/Bundle/Application/Z/ExampleApp.app/ExampleApp",
      "/Devices/X/data/Containers/Bundle/Application/Z/ExampleApp.app/ExampleApp.debug.dylib",
      "/Devices/X/data/Containers/Bundle/Application/Z/ExampleApp.app/Frameworks/shared.framework/shared",
    )) {
      assertFalse(hotSwanIsReloadImage(image, documents), "$image must not be treated as a reload image")
    }
  }

  @Test
  fun aSiblingDirectoryWithTheSamePrefixIsNotTheDeliveryDirectory() {
    // The separator is load-bearing: a bare `startsWith` would call `…/Documents2/…` a reload image and
    // then refuse to install the container for an app that has no reload payload at all.
    assertFalse(hotSwanIsReloadImage("/data/Y/Documents2/x.framework/x", "/data/Y/Documents"))
    // A trailing slash on the delivery directory must not change the answer.
    assertTrue(hotSwanIsReloadImage("/data/Y/Documents/x.framework/x", "/data/Y/Documents/"))
  }

  @Test
  fun anUnknownImageOrDirectoryDegradesToBaseline() {
    // `dladdr` failing (or Documents being unresolvable) must not disable the container: the process latch
    // is the second line of defence against the nesting a wrong answer here could cause, and refusing to
    // host would silently turn warm restart off for a working app.
    assertFalse(hotSwanIsReloadImage(null, "/data/Y/Documents"))
    assertFalse(hotSwanIsReloadImage("/data/Y/Documents/x.framework/x", null))
    assertFalse(hotSwanIsReloadImage("", "/data/Y/Documents"))
    assertFalse(hotSwanIsReloadImage("/data/Y/Documents/x.framework/x", ""))
  }

  // ── Guard 2: at most one container per process ─────────────────────────────────────────────────

  @Test
  fun onlyTheFirstClaimOfTheProcessSlotSucceeds() {
    // Everything downstream assumes one poller: one presence marker, one `loaded` set, one swap per
    // delivered framework. A private latch key keeps this from burning the real one for the whole test
    // binary, the same discipline `HotSwanColdLaunchTest` uses for the cold-launch latch.
    val key = "HOTSWAN_TEST_CONTAINER_LATCH_ONLY_FIRST"
    assertTrue(hotSwanClaimContainerSlot(key), "the first caller in a process must get the slot")
    assertFalse(hotSwanClaimContainerSlot(key), "a second caller must be refused")
    assertFalse(hotSwanClaimContainerSlot(key), "and stay refused")
  }

  @Test
  fun distinctLatchKeysAreIndependent() {
    // Pins that the claim is keyed, not global; otherwise the test above would pass for the wrong
    // reason (and a stray claim anywhere in the binary would make it vacuous).
    val a = "HOTSWAN_TEST_CONTAINER_LATCH_A"
    val b = "HOTSWAN_TEST_CONTAINER_LATCH_B"
    assertTrue(hotSwanClaimContainerSlot(a))
    assertTrue(hotSwanClaimContainerSlot(b), "a different key must still be claimable")
    assertFalse(hotSwanClaimContainerSlot(a))
  }

  // ── Containment must not swallow the hosted UI's status-bar appearance ─────────────────────────

  /** A child that asks for a non-default status bar, as a Compose screen with a dark app bar does. */
  @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
  private class LightContentViewController : UIViewController(nibName = null, bundle = null) {
    override fun preferredStatusBarStyle(): UIStatusBarStyle = UIStatusBarStyleLightContent
    override fun prefersStatusBarHidden(): Boolean = true
  }

  @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
  @Test
  fun theContainerReportsItsHostedChildsStatusBarAppearance() {
    // Inserting the container must not cut the appearance chain: `UIHostingController.childForStatusBarStyle`
    // would point at the container, whose own `childForStatusBarStyle` is nil by default, and a hosted
    // screen asking for a light (or hidden) status bar would silently get the container's default instead.
    val container = HotSwanReloadContainerViewController()
    container.setAppearanceChildForTest(LightContentViewController())
    assertEquals(
      UIStatusBarStyleLightContent,
      container.preferredStatusBarStyle(),
      "the container must answer with the hosted child's status bar style, not its own default",
    )
    assertTrue(
      container.prefersStatusBarHidden(),
      "the container must answer with the hosted child's status-bar-hidden preference",
    )
  }

  @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
  @Test
  fun withNoHostedChildTheContainerKeepsUIKitsDefaultAppearance() {
    // The other half of the discriminator: before anything is hosted (and if the baseline fails to resolve)
    // the container must not invent an appearance; it falls back to UIViewController's default, which is
    // what an app with no container would show.
    val container = HotSwanReloadContainerViewController()
    container.setAppearanceChildForTest(null)
    assertEquals(
      UIViewController(nibName = null, bundle = null).preferredStatusBarStyle(),
      container.preferredStatusBarStyle(),
      "with nothing hosted the container must report UIKit's default style",
    )
    assertFalse(container.prefersStatusBarHidden(), "default is a visible status bar")
    // Pin that the fixture really is asking for something different, or the test above would be vacuous.
    assertTrue(
      UIStatusBarStyleLightContent != UIViewController(nibName = null, bundle = null).preferredStatusBarStyle(),
      "light content must differ from the default, else the forwarding assertion proves nothing",
    )
    assertTrue(UIStatusBarStyleDarkContent != UIStatusBarStyleLightContent)
  }

  // ── The entry function name reaches the container that has to invoke it ─────────────────────────

  @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
  @Test
  fun theContainerFactoryCarriesTheEntryFunctionNameThroughToTheResolver() {
    // The plumbing between the compiler's third argument and the selector list. Pinned separately from
    // `hotSwanEntrySelectorCandidates` because dropping it here is silent: the name is computed
    // correctly, the container is built, the app runs, and the warm restart quietly resolves nothing.
    val marker = UIViewController(nibName = null, bundle = null)
    val container =
      hotSwanReloadContainerViewController("NoSuchFacade_ZZZKt", "ComposeEntryPoint") { marker }
    assertEquals(
      "ComposeEntryPoint",
      (container as HotSwanReloadContainerViewController).entryFunction,
    )
    // ...and the two-argument factory (a Swift call site, or an app built by an older plugin) still
    // yields a working container rather than one keyed on an empty selector.
    val legacy = hotSwanReloadContainerViewController("NoSuchFacade_ZZZKt") { marker }
    assertEquals("", (legacy as HotSwanReloadContainerViewController).entryFunction)
  }

  @Test
  fun theRealLatchKeyIsTheDocumentedCrossImageWireConstant() {
    // Cross-image wire constant: the baseline image writes it, a dlopen'd reload image reads it, and in a
    // version-skew reload those two images can come from different hotswan-ios builds. Renaming it makes the
    // reload image miss the latch and nest a container. Pinned here so a rename has to be deliberate.
    assertTrue(HOTSWAN_CONTAINER_LATCH == "HOTSWAN_RELOAD_CONTAINER_INSTALLED", HOTSWAN_CONTAINER_LATCH)
  }
}
