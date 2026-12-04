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
package com.skydoves.compose.hotswan.testbench.parity

import com.skydoves.compose.hotswan.testbench.socket.RealPusher
import com.skydoves.compose.hotswan.testbench.socket.SocketReloadSession
import java.io.File

/**
 * The two halves of HotSwan's reload pipeline. The fast path composes the reloaded code but never touches `ClassTable`;
 * the socket path drives the real `ClassTable` and server but never composes. `Classify.of` requires the halves a leg
 * runs, so it never publishes a [Verdict.WRONG] whose oracle depends on a half the leg skipped.
 */
public enum class PipelineHalf {
  /** A real Compose composition executes the reloaded code and a tree comes out (the fast path). */
  COMPOSITION,

  /** The real `ClassTable` computes a `ComposableKeyDelta` and the server arms the interpreter from it. */
  CLASS_TABLE,
}

/**
 * What the shipped server says one edit needs, read from its `0x12` reply after a real push (no production seam). For
 * example, a `remember-body` edit arms `StackInterpreter.hotReloadCacheReinit`, a phase the fast path does not have, so
 * that shape is graded `uncovered` there instead of a false `WRONG`.
 */
public class ProductPhases(
  /** `remember {}` slots armed for re-initialization; non-zero means a phase a block-swap install does not run. */
  public val rememberReinit: Int,
  /** `@FunctionKeyMeta` keys whose `@Composable` changed shape; feeds [stateOracleNeeds]. */
  public val structuralKeys: Int,
  /** Keys whose body changed but whose shape did not; feeds [stateOracleNeeds]. */
  public val bodyChangedKeys: Int,
  /** False when the probe could not run. An unprobed shape may never be graded [Verdict.WRONG]. */
  public val probed: Boolean = true,
  /** Why the probe did not run, when [probed] is false. */
  public val failure: String = "",
) {

  /** Phases a block-swap install path does not run: [treeOracleNeeds] plus [stateOracleNeeds]. */
  public val omittedByBlockSwap: List<String>
    get() = treeOracleNeeds + stateOracleNeeds

  /** What the tree oracle needs from the [PipelineHalf.CLASS_TABLE] half: only `hotReloadCacheReinit`. */
  public val treeOracleNeeds: List<String>
    get() = buildList {
      if (rememberReinit > 0) {
        add(
          "a `remember{}` re-init for $rememberReinit slot(s) — the server computes " +
            "`ClassTable.ComposableKeyDelta.changedCacheOrdinals` for this edit and arms " +
            "`StackInterpreter.hotReloadCacheReinit` from it (rememberReinitCount=$rememberReinit)",
        )
      }
    }

  /**
   * What the state oracle needs from the [PipelineHalf.CLASS_TABLE] half: slot write-back
   * (`hotReloadCacheRestore` / `hotReloadSkipCacheRestore`) for any structural or body-changed key.
   */
  public val stateOracleNeeds: List<String>
    get() = buildList {
      if (structuralKeys > 0 || bodyChangedKeys > 0) {
        add(
          "`hotReloadCacheRestore` / `hotReloadSkipCacheRestore` — the server arms slot write-back from " +
            "$structuralKeys structural and $bodyChangedKeys body-changed key(s), which is where a " +
            "state-preservation verdict for this edit is actually decided",
        )
      }
    }

  public fun summary(): String =
    "rememberReinit=$rememberReinit structuralKeys=$structuralKeys bodyChangedKeys=$bodyChangedKeys"

  public companion object {
    /** The reading a leg gets when nobody asked the server. Never permits a [Verdict.WRONG]. */
    public fun unprobed(why: String): ProductPhases = ProductPhases(0, 0, 0, probed = false, failure = why)
  }
}

/** Asks a real `HotSwanV2Server`, through the real pusher, what one shape's edit needs; composes nothing. */
public object ProductPhaseProbe {

  /** Probe every shape once. A failure is recorded on that shape, never thrown. */
  public fun probeAll(workRoot: File, shapes: List<Shape> = ShapeCorpus.ALL): Map<String, ProductPhases> =
    shapes.associate { it.id to probe(it, File(workRoot, it.id)) }

  public fun probe(shape: Shape, home: File): ProductPhases {
    home.deleteRecursively()
    val fixtures = File(home, "fixtures").also { it.mkdirs() }
    shape.base.forEach { (name, text) -> File(fixtures, name).writeText(text) }
    return try {
      SocketReloadSession(fixtures, File(home, "work")).use { session ->
        val boot = session.start()
        if (!boot.ok) {
          return ProductPhases.unprobed("the base did not compile: " + boot.errors.take(1).joinToString())
        }
        shape.edited.forEach { (name, text) -> File(fixtures, name).writeText(text) }
        val reply = session.reload()
        if (!reply.accepted) {
          // A refused push is a real answer about the wire path, but not about which phases the edit needs: the server
          // never computed them.
          return ProductPhases.unprobed("the server did not accept the push: " + reply.refusalText)
        }
        ProductPhases(
          rememberReinit = RealPusher.jsonInt(reply.reply, "rememberReinitCount") ?: 0,
          structuralKeys = RealPusher.jsonInt(reply.reply, "structuralKeyCount") ?: 0,
          bodyChangedKeys = RealPusher.jsonInt(reply.reply, "bodyChangedKeyCount") ?: 0,
        )
      }
    } catch (t: Throwable) {
      ProductPhases.unprobed(t.javaClass.simpleName + ": " + (t.message ?: "").lineSequence().firstOrNull().orEmpty())
    }
  }

  /** `meta.properties` keys, so the Android leg reads what the host measured rather than re-measuring. */
  public const val KEY_REMEMBER_REINIT: String = "rememberReinit"
  public const val KEY_STRUCTURAL_KEYS: String = "structuralKeys"
  public const val KEY_BODY_CHANGED_KEYS: String = "bodyChangedKeys"
  public const val KEY_PROBED: String = "probed"
  public const val KEY_PROBE_FAILURE: String = "probeFailure"
}
