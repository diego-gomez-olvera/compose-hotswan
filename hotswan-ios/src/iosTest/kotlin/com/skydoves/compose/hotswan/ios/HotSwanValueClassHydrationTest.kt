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

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import com.skydoves.compose.hotswan.reload.RawValueClassConst
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Runtime unit test (`:iosSimulatorArm64Test`) for [HotSwanReloadServer.hydrateValueClass], the compose.ui-aware
 * far side of the compose.ui-free wire decode. It asserts each `RawValueClassConst(kind, bits)` the codec yields
 * hydrates back to the real boxed value class the interpreter's `args[i] as <VC>` exit cast expects:
 *  - `VC_DP` / `VC_SP` carry only the `Float` value's raw int bits (`Float.toRawBits().toLong()`, the exact
 *    encoding the JVM producer emits via `floatToRawIntBits`) → `Dp(Float)` / `<Float>.sp`;
 *  - `VC_COLOR` carries the ARGB `Long` → `Color(Long)`;
 *  - an unknown kind rejects (→ null), so a half-hydratable stream keeps the compiled baseline.
 */
class HotSwanValueClassHydrationTest {

  private val VC_COLOR = 1
  private val VC_DP = 2
  private val VC_SP = 3

  @Test
  fun hydratesDpFromIntDerivedFloatBits() {
    // 12.dp on the producer emits floatToRawIntBits(12.0f).toLong(); the device rebuilds Dp(12.0f).
    val dp = assertNotNull(
      HotSwanReloadServer.hydrateValueClass(RawValueClassConst(VC_DP, 12.0f.toRawBits().toLong())) as? Dp,
      "VC_DP must hydrate to a Dp",
    )
    assertEquals(12.0f, dp.value, "Dp.value")
  }

  @Test
  fun hydratesDpFromFloatLiteralBits() {
    // 12.5f.dp: the Float literal is carried verbatim (no widening) → Dp(12.5f).
    val dp = assertNotNull(
      HotSwanReloadServer.hydrateValueClass(RawValueClassConst(VC_DP, 12.5f.toRawBits().toLong())) as? Dp,
      "VC_DP must hydrate to a Dp",
    )
    assertEquals(12.5f, dp.value, "Dp.value")
  }

  @Test
  fun hydratesSpFromFloatBits() {
    // 44.sp → floatToRawIntBits(44.0f).toLong(); the device rebuilds it via the public `.sp` getter.
    val sp = assertNotNull(
      HotSwanReloadServer.hydrateValueClass(RawValueClassConst(VC_SP, 44.0f.toRawBits().toLong())) as? TextUnit,
      "VC_SP must hydrate to a TextUnit",
    )
    assertEquals(44.0f, sp.value, "TextUnit.value (the sp Float)")
  }

  @Test
  fun hydratesColorFromArgbBits() {
    // The Color path is unaffected by the Dp/sp kinds.
    val color = assertNotNull(
      HotSwanReloadServer.hydrateValueClass(RawValueClassConst(VC_COLOR, 0xFF1B1F3B)) as? Color,
      "VC_COLOR must hydrate to a Color",
    )
    assertEquals(Color(0xFF1B1F3B), color, "Color(argb)")
  }

  @Test
  fun unknownKindRejects() {
    // An unsupported kind → null so the caller keeps the compiled baseline (never installs a half-hydrated stream).
    assertNull(HotSwanReloadServer.hydrateValueClass(RawValueClassConst(99, 0L)))
  }
}
