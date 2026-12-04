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
@file:OptIn(ExperimentalForeignApi::class)

package com.skydoves.compose.hotswan.ios

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.uikit.LocalUIView
import com.skydoves.compose.hotswan.reload.HotSwanSemanticsRegistration
import com.skydoves.compose.hotswan.reload.IosAccessibilityNode
import com.skydoves.compose.hotswan.reload.IosAccessibilitySemanticsProvider
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.CoreGraphics.CGRect
import platform.UIKit.UIAccessibilityIdentificationProtocol
import platform.UIKit.UIView
import platform.UIKit.accessibilityActivate
import platform.UIKit.accessibilityElements
import platform.UIKit.accessibilityFrame
import platform.UIKit.accessibilityLabel
import platform.UIKit.accessibilityTraits
import platform.UIKit.accessibilityValue
import platform.darwin.NSObject
import kotlin.math.roundToInt

/**
 * Registers Compose's UIKit accessibility mirror as the iOS semantics source.
 *
 * Compose's `SemanticsOwner` is not reachable from library code on iOS, but [LocalUIView] is the
 * view Compose's `AccessibilityMediator` installs its element tree on, and reading
 * `accessibilityElements` syncs that tree on demand without a screen reader (the mechanism XCUITest
 * uses).
 *
 * The mirror is lossy: only focusable nodes appear, `text` and `contentDescription` are fused into
 * one label, node ids are content-derived (see [IosAccessibilitySemanticsProvider]), and only
 * `click` is supported. An absent or failing mirror produces the `available:false` reply.
 */
@Composable
internal fun HotSwanSemanticsProviderRegistration() {
  // Registered from the entry point rather than `HotSwanReloadableRoot`: [LocalUIView] has no
  // default and throws outside a Compose UIKit scene, the root may be composed bare, and the
  // Compose compiler rejects wrapping the read in `runCatching`. Apps that wrap
  // [HotSwanReloadableRoot] by hand get no provider.
  val view = LocalUIView.current
  // UIKit reports frames in points; the wire format uses pixels.
  val density = LocalDensity.current.density
  val provider = remember(view, density) {
    IosAccessibilitySemanticsProvider { readAccessibilityMirror(view, density) }
  }
  // A null provider registers nothing; the `available:false` reply stays.
  HotSwanSemanticsRegistration(provider)
}

/**
 * The top-level accessibility elements of [view], or `null` when unreachable. Read fresh per
 * request, because Compose builds the tree on read and tears it down shortly after.
 */
private fun readAccessibilityMirror(view: UIView, density: Float): List<IosAccessibilityNode>? {
  val elements = view.accessibilityElements ?: return null
  val nodes = elements.filterIsInstance<NSObject>().map { UIKitAccessibilityNode(it, density) }
  return nodes.ifEmpty { null }
}

/**
 * One UIKit accessibility element behind the platform-free [IosAccessibilityNode] seam, so the walk
 * and the id policy stay unit-testable on a target that has no UIKit at all.
 */
private class UIKitAccessibilityNode(
  private val element: NSObject,
  private val density: Float,
) : IosAccessibilityNode {

  // `accessibilityIdentifier` (the testTag) comes from a protocol, not the NSObject category.
  override val identifier: String?
    get() = (element as? UIAccessibilityIdentificationProtocol)?.accessibilityIdentifier

  override val label: String? get() = element.accessibilityLabel

  override val value: String? get() = element.accessibilityValue

  override val traits: Long get() = element.accessibilityTraits.toLong()

  override val frame: List<Int> get() = element.accessibilityFrame.toPixelBounds(density)

  override val children: List<IosAccessibilityNode>
    get() = element.accessibilityElements
      ?.filterIsInstance<NSObject>()
      ?.map { UIKitAccessibilityNode(it, density) }
      .orEmpty()

  override fun activate(): Boolean = element.accessibilityActivate()
}

/** `[left, top, right, bottom]` in pixels; empty for an empty rect (absent, never faked). */
private fun CValue<CGRect>.toPixelBounds(density: Float): List<Int> = useContents {
  val w = size.width
  val h = size.height
  if (w <= 0.0 || h <= 0.0) {
    emptyList()
  } else {
    val left = origin.x * density
    val top = origin.y * density
    listOf(
      left.roundToInt(),
      top.roundToInt(),
      (left + w * density).roundToInt(),
      (top + h * density).roundToInt(),
    )
  }
}
