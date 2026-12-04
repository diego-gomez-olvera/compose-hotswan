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
@file:Suppress("ktlint:standard:filename")

package androidx.compose.animation.core

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.ui.unit.Dp

@Stable
public interface Easing

public val FastOutSlowInEasing: Easing = object : Easing {}

// ── The `animate*AsState(target)` families (the arg-forwarding value-exit golden targets).
//    Declared fq-exactly so the golden pins the real-world op-14 id `"<pkg>.<name>(<targetFq>)"`. Each family
//    has two overloads mirroring the real compose-animation shape: the current one (`target, animationSpec=,
//    label=, finishedListener=`) and the deprecated-hidden label-less one; the producer and registrar must pick
//    the current (non-`@Deprecated`) overload on both sides (a source call resolves to the current anyway).

@Stable
public interface AnimationSpec<T>

@Immutable
public class TweenSpec<T>(public val durationMillis: Int) : AnimationSpec<T>

@Stable
public fun <T> tween(
  durationMillis: Int = 300,
  delayMillis: Int = 0,
  easing: Easing = FastOutSlowInEasing,
): TweenSpec<T> = TweenSpec(durationMillis)

// A default `AnimationSpec` for the stub trailing params (the real APIs default to a spring spec; the
// producer and registrar never read the default, they mask it, so any non-null instance suffices here).
private class DefaultAnimSpec<T> : AnimationSpec<T>

public fun <T> defaultAnimSpec(): AnimationSpec<T> = DefaultAnimSpec()

@Composable
public fun animateFloatAsState(
  targetValue: Float,
  animationSpec: AnimationSpec<Float> = defaultAnimSpec(),
  visibilityThreshold: Float = 0.01f,
  label: String = "FloatAnimation",
  finishedListener: ((Float) -> Unit)? = null,
): State<Float> = FloatStateStub(targetValue)

// The deprecated-hidden label-less overload (must be excluded by the `@Deprecated` filter on both sides).
@Deprecated("animate*AsState APIs now have a new label parameter added.", level = DeprecationLevel.HIDDEN)
@Composable
public fun animateFloatAsState(
  targetValue: Float,
  animationSpec: AnimationSpec<Float> = defaultAnimSpec(),
  visibilityThreshold: Float = 0.01f,
  finishedListener: ((Float) -> Unit)? = null,
): State<Float> = FloatStateStub(targetValue)

@Composable
public fun animateDpAsState(
  targetValue: Dp,
  animationSpec: AnimationSpec<Dp> = defaultAnimSpec(),
  label: String = "DpAnimation",
  finishedListener: ((Dp) -> Unit)? = null,
): State<Dp> = DpStateStub(targetValue)

private class FloatStateStub(override val value: Float) : State<Float>
private class DpStateStub(override val value: Dp) : State<Dp>
