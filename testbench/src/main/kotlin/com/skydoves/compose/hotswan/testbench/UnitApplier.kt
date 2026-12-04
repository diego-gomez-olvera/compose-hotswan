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
package com.skydoves.compose.hotswan.testbench

import androidx.compose.runtime.AbstractApplier

/**
 * A null applier, kept as a control; [Harness] composes into a [TreeApplier].
 *
 * It accepts every emit and produces nothing, so the slot table can be checked for balance and the groups for their
 * keys, but there is no node tree to say what is on screen.
 *
 * It exists because an applier that emits nothing is exactly the condition under which
 * `ControlledComposition.recompose()`'s boolean and "a body ran" diverge, and `DrivenRecomposerProbeTest` needs that
 * condition to reproduce the counterexample (`recomposed=false` across twelve pumps while the body ran four more
 * times). With a [TreeApplier] the node emits produce applier changes and the flag reads `true` for the wrong reason.
 */
internal class UnitApplier : AbstractApplier<Unit>(Unit) {
  override fun insertBottomUp(index: Int, instance: Unit) {}
  override fun insertTopDown(index: Int, instance: Unit) {}
  override fun move(from: Int, to: Int, count: Int) {}
  override fun remove(index: Int, count: Int) {}
  override fun onClear() {}
}
