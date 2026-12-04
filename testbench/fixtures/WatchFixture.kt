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
package watchfixture

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import com.skydoves.compose.hotswan.testbench.Node
import com.skydoves.compose.hotswan.testbench.fastpath.FixtureSink

/**
 * **The watch loop's subject. Edit this file and save.**
 *
 * ```
 * ./gradlew :testbench:watch --console=plain
 * ```
 *
 * These files are not part of any Gradle source set. `ReloadSession` compiles them at run time with the
 * real Compose compiler plugin and the real hotswan plugin, in the production pipeline order, so they can
 * be reloaded while `:testbench`'s own sources (the harness, the oracles, `Node`) host them and are never
 * adapted.
 *
 * ### What reaches the screen
 *
 * A cycle has two phases and the watch loop reports both:
 *
 *  1. **The block swap alone.** The delta entry installs the recompiled bodies, and each adapter shell
 *     reads its own key's generation and recomposes. This reaches structural edits (a call added or
 *     removed inside a named composable's own body) and little else.
 *  2. **Plus the forced recomposition** the Android runtime performs (`Harness.forceRecompose`, mirroring
 *     `RecomposerInvalidator.invalidateAllPreservingState`).
 *
 * The block swap alone is narrow because `Node("Header", mapOf("text" to "hello"))` passes arguments the Compose
 * compiler proves static (constants and known-stable constructors), so the callee's skip check never
 * compares them: it calls `skipToGroupEnd()` and keeps the old props however new the caller's body is.
 * A changed literal is therefore exactly the edit a block swap alone cannot deliver, which is why the
 * runtime does not rely on the swap alone.
 *
 * So any edit here reflects. When the loop says *"reached the screen only after the forced
 * recomposition"*, it is naming which phase delivered the edit, not warning about it.
 */
@Composable
public fun Root() {
  // The second, independent channel: the tree says what is on screen, this says the body RAN.
  FixtureSink.line = "watch|" + title
  Node("Root", mapOf("title" to title)) {
    Header()
    Items()
  }
}

/** Edit the text and save: the shell for this funKey is invalidated directly, so it reflects. */
@Composable
public fun Header() {
  Node("Header", mapOf("text" to "Compose HotSwan testbench"))
}

/** Add, remove or reorder a label. `key(…)` makes the rows movable rather than rebuilt. */
@Composable
public fun Items() {
  for (label in listOf("alpha", "bravo", "charlie")) {
    key(label) { Row(label) }
  }
}

/** A `remember`ed value per row, so oracle 2 has something to report on. */
@Composable
public fun Row(label: String) {
  val badge = remember(label) { label.length }
  Node("Row", mapOf("label" to label, "badge" to badge))
}
