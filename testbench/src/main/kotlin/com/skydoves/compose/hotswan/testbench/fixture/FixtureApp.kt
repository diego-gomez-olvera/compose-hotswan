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
package com.skydoves.compose.hotswan.testbench.fixture

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import com.skydoves.compose.hotswan.testbench.Node

/**
 * The fixture app, covering shapes real apps break on: skippable children ([ItemRow]), a keyed list ([HomeScreen]),
 * navigation state that must survive ([AppState.backStack]), a theme token ([LocalPalette]), `object` screens with
 * composable members, a cross-file `val` ([fixtureBuildLabel]), a value-returning composable ([rememberBadge]), a suspend
 * lambda ([rememberLoader]) and a `::privateFun` reference ([Title]).
 *
 * [AppState] holds snapshot state (what the user changes; Compose observes it). [ReloadedBodies] holds plain `var`s
 * (what a reload changes; Compose cannot observe code), so flipping one models a push that reflects nothing until
 * [Nudges], a stand-in for the product's forced invalidation, is bumped.
 */
public class Palette(public val accent: String, public val surface: String) {
  /** Needed for the tree dump: props without a `toString` override render by type only. */
  override fun toString(): String = "Palette($accent/$surface)"

  override fun equals(other: Any?): Boolean =
    other is Palette && other.accent == accent && other.surface == surface

  override fun hashCode(): Int = accent.hashCode() * 31 + surface.hashCode()
}

/** The theme token. A reload of a token's definition must reach every consumer through this local. */
public val LocalPalette: ProvidableCompositionLocal<Palette> =
  compositionLocalOf { Palette(accent = "unset", surface = "unset") }

/** One row's data. A stable class, so [ItemRow] is skippable, which is the point. */
public class Item(public val id: String, public val label: String) {
  override fun equals(other: Any?): Boolean = other is Item && other.id == id && other.label == label
  override fun hashCode(): Int = id.hashCode() * 31 + label.hashCode()
  override fun toString(): String = "Item($id)"
}

/** Composable members of `object`s: a reload must reach methods on singletons that are never re-created. */
public sealed class Screen(public val route: String) {
  @Composable
  public abstract fun Content(state: AppState)

  override fun toString(): String = route
}

/** The list screen. Keyed children, a theme-token read, and the skippable rows. */
public object HomeScreen : Screen("home") {
  @Composable
  override fun Content(state: AppState) {
    FixtureRuns.home++
    Node("Home", mapOf("accent" to LocalPalette.current.accent)) {
      Node("List") {
        for (item in state.items) {
          key(item.id) { ItemRow(item) }
        }
      }
    }
  }
}

/** The detail screen. A value-returning composable and the surface half of the theme token. */
public object DetailScreen : Screen("detail") {
  @Composable
  override fun Content(state: AppState) {
    FixtureRuns.detail++
    val badge = rememberBadge(state.items.size)
    Node("Detail", mapOf("surface" to LocalPalette.current.surface, "badge" to badge, "of" to state.selected))
  }
}

/** Skippable on purpose: unchanged [Item]s are skipped, so a reload of this body needs [Nudges.rows] to show. */
@Composable
public fun ItemRow(item: Item) {
  FixtureRuns.row++
  // Subscribes to the forced-recompose stand-in, like `invalidateGroupsWithKey` on device.
  Nudges.rows.value
  val loader = rememberLoader(item)
  FixtureLoaders.last = loader
  // A group that emits nothing: removing it changes the composition's shape but not the tree.
  if (ReloadedBodies.rowHelper) {
    RowHelper()
  }
  Node("Row", mapOf("id" to item.id, "label" to ReloadedBodies.rowLabel(item)))
}

/** Owns a group and a slot and emits nothing. Its only job is to be able to disappear. */
@Composable
private fun RowHelper() {
  remember { Any() }
}

/** A value-returning composable: its `remember` must stay in its own group. */
@Composable
public fun rememberBadge(count: Int): String {
  FixtureRuns.badge++
  return remember(count) { ReloadedBodies.badgeText(count) }
}

/**
 * A suspend lambda, which must cross the reload boundary as a real `ContinuationImpl`. Returned rather than launched,
 * since the harness runs no effect loop.
 */
@Composable
public fun rememberLoader(item: Item): suspend () -> String =
  // A changed key rebuilds a value nothing on screen shows: a case only the state oracle can see.
  remember(item.id, ReloadedBodies.loaderKey) { suspend { "loaded:" + item.id } }

/** A `::privateFun` reference: copying the body creates an accessor the JVM backend must compile. */
@Composable
public fun Title(route: String) {
  FixtureRuns.title++
  val format: (String) -> String = ::shout
  Node("Title", mapOf("text" to format(route)))
}

private fun shout(text: String): String = text.uppercase()

/** The app root, driven through one [Harness][com.skydoves.compose.hotswan.testbench.Harness] `content` lambda. */
@Composable
public fun FixtureApp(state: AppState) {
  FixtureRuns.app++
  // Remembered inside the composition like a real back stack, and published to [AppState] for tests.
  val backStack = remember { mutableStateListOf<Screen>(HomeScreen) }
  state.backStack = backStack
  CompositionLocalProvider(LocalPalette provides state.palette) {
    Node("App", mapOf("build" to fixtureBuildLabel, "depth" to backStack.size)) {
      Title(backStack.last().route)
      backStack.last().Content(state)
    }
  }
  FixtureFrame.line = backStack.joinToString(">") { it.route } + "|" + state.items.size + "|" +
    state.palette.accent
}

/** Everything a test drives. Snapshot state: what the user changes, which Compose observes. */
public class AppState(
  items: List<Item> = DEFAULT_ITEMS,
  palette: Palette = Palette(accent = "sakura", surface = "paper"),
  selected: String = "a",
) {
  public var items: List<Item> by mutableStateOf(items)
  public var palette: Palette by mutableStateOf(palette)
  public var selected: String by mutableStateOf(selected)

  /** The remembered back stack, published out of the composition by [FixtureApp]. */
  public var backStack: SnapshotStateList<Screen>? = null

  public companion object {
    /** Five items: `[a,b,c,d,e] -> [b,c,d,e,a]` is one `move(1, 0, 4)`, which a naive `move` gets wrong. */
    public val DEFAULT_ITEMS: List<Item> = listOf(
      Item("a", "Alpha"),
      Item("b", "Bravo"),
      Item("c", "Charlie"),
      Item("d", "Delta"),
      Item("e", "Echo"),
    )
  }
}

/** What a reload changes: plain `var`s, invisible to Compose, modelling new code. */
public object ReloadedBodies {
  /** [ItemRow]'s body, in the one respect a reload would change. */
  public var rowLabel: (Item) -> String = { it.label }

  /** [rememberBadge]'s `remember` calculation. */
  public var badgeText: (Int) -> String = { count -> "•".repeat(count.coerceAtMost(3)) }

  /** Whether [ItemRow] still calls its helper. Flipping it changes the shape, never the tree. */
  public var rowHelper: Boolean = true

  /** [rememberLoader]'s extra `remember` key. Changing it rebuilds state nothing on screen can show. */
  public var loaderKey: Int = 0

  public fun reset() {
    rowLabel = { it.label }
    badgeText = { count -> "•".repeat(count.coerceAtMost(3)) }
    rowHelper = true
    loaderKey = 0
  }
}

/** A stand-in for the product's forced invalidation; proves only that the testbench can tell reflected from not. */
public object Nudges {
  public val rows: MutableState<Int> = mutableStateOf(0)

  public fun reset() {
    rows.value = 0
  }
}

/** Body-run counters, kept as plain `var`s so reading them creates no snapshot subscription. */
public object FixtureRuns {
  public var app: Int = 0
  public var title: Int = 0
  public var home: Int = 0
  public var detail: Int = 0
  public var row: Int = 0
  public var badge: Int = 0

  public fun reset() {
    app = 0
    title = 0
    home = 0
    detail = 0
    row = 0
    badge = 0
  }
}

/** The last suspend lambda [ItemRow] built, so a test can prove what it actually is. */
public object FixtureLoaders {
  public var last: (suspend () -> String)? = null

  public fun reset() {
    last = null
  }
}

/** `Harness(render = { FixtureFrame.line })`: the composition's settled output in one line. */
public object FixtureFrame {
  public var line: String = ""

  public fun reset() {
    line = ""
  }
}

/** Zero every plain `var` the fixture keeps, so one JVM can host many independent scenarios. */
public fun resetFixture() {
  ReloadedBodies.reset()
  Nudges.reset()
  FixtureRuns.reset()
  FixtureLoaders.reset()
  FixtureFrame.reset()
}
