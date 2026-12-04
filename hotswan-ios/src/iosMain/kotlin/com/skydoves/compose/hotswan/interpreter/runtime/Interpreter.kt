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
package com.skydoves.compose.hotswan.interpreter.runtime

import com.skydoves.compose.hotswan.reload.INTERPRETED_LITERAL_KEY_PREFIX
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.concurrent.Volatile

/**
 * Kotlin/Native literal-patch runtime: the iOS counterpart of the Android `interpreter-runtime-core`
 * `Interpreter` object, and the symbol the compiler's `LiteralWrapTransformer` resolves on the app's iOS
 * compile classpath. The package, object name and `literalXxx(key, default)` signatures must match what that
 * transformer looks up
 * (`com.skydoves.compose.hotswan.interpreter.runtime.Interpreter.literalString/Int/Long/Float/Double/…`),
 * so an iOS `@Composable` body compiled with the plugin gets its inline literals rewritten to
 * `Interpreter.literalXxx("File.kt:offset", <theConstant>)` lookups.
 *
 * It lives in `interpreter-runtime-ios` because the Gradle plugin adds this module to a consumer's
 * `iosMainApi`, putting it on the app's iOS compile classpath; `interpreter-runtime-compose` is only a
 * link-time `implementation` dependency, so the compiler could not resolve a symbol there.
 *
 * ## Invalidation
 * Every `literalXxx` reads the [version] `mutableStateOf` during composition, subscribing the enclosing
 * recompose scope. [applyLiteralPatch] merges values into a copy-on-write [literalMap] and, when a registered
 * wrapper site consumes one of them (see [registeredSites]), bumps [version], the same state-preserving bump
 * the op-stream reload uses (`HotSwanBlocks.genFor(key).value++`). A `SnapshotStateMap`'s own read tracking
 * did not reliably invalidate readers on Kotlin/Native, hence the coarser single state: every literal reader
 * recomposes on any patch. After the bump, [Snapshot.sendApplyNotifications] is flushed so the write is
 * observed on the next frame rather than waiting on the global scheduler.
 *
 * A patch is sticky within one image. With `hotswan.iosSharedWorldReload` a swapped-in image shares this
 * object, so read [resetForWarmRestart] before relying on stickiness across a swap.
 */
public object Interpreter {

  /** Recompose subscription: every `literalXxx` reads `version.value` during composition, and
   *  [applyLiteralPatch] bumps it to invalidate every literal reader. */
  private val version = mutableStateOf(0)

  /** `"File.kt:offset" → patched value` (Int / Long / Float / Double / Boolean / Char / String). Copy-on-write,
   *  so `literalXxx` reads are lock-free; written only by [applyLiteralPatch] on the Compose main thread.
   *  Normally empty, so each read is a cheap `?: default`. */
  @Volatile
  private var literalMap: Map<String, Any?> = emptyMap()

  /**
   * Every key whose literal wrapper site has actually read its slot on this runtime.
   *
   * The Kotlin/Native compiler emits no manifest of the `LiteralWrapTransformer`'s wrap sites, so the only
   * evidence that a pushed key has a consumer here is a `literalXxx(key, …)` call having happened: [lookup]
   * registers its key on every read. [applyLiteralPatch] counts a pushed key as consumable only when it is
   * registered. In a mixed Android+iOS session the IDE pushes Android resource edits over the same `0x0F`
   * frame with `res:{type}:{name}` keys; this runtime has no `resourceXxx` entry points, so such a key can
   * never register and is never counted as live on iOS (structurally, not by prefix special-casing).
   *
   * Main-thread-confined like the rest of the literal state: reads happen during composition and patches
   * arrive through the server's `dispatch_sync(main)` hop, so a plain `HashSet` suffices.
   */
  private val registeredSites = HashSet<String>()

  /** The generation [applyLiteralPatchWithGeneration] reports when a call armed no liveness window: there
   *  is nothing to confirm, so the host must not ask. */
  public const val NO_LITERAL_PATCH_GENERATION: Long = -1L

  /** The shared result for every "armed nothing" exit, so the mixed-session `res:*` path (run on every
   *  Android resource save) allocates nothing. */
  private val NOTHING_APPLIED = LiteralPatchApplication(0, NO_LITERAL_PATCH_GENERATION)

  /**
   * Monotonic id of the newest literal patch that armed a window: the number the `0x10` reply carries and
   * the `0x1F` render confirm asks about. Counterpart of Android's `HotSwanV2Server.literalPatchGeneration`;
   * its space is disjoint from the op-stream reload generation's, so a literal confirm can never be answered
   * from a reload's settle.
   *
   * Written only by [applyLiteralPatchWithGeneration] on the Compose main thread (single writer, so no CAS);
   * `@Volatile` for publication to its cross-thread reader.
   */
  @Volatile
  private var literalPatchGeneration: Long = 0L

  /**
   * The newest patch's liveness window, or null before the first one. See [LiteralPatchWindow].
   *
   * Unlike the rest of the literal state, which is main-thread-confined, this is read off the main thread:
   * the `0x1F` confirm is answered on the socket accept worker without a hop (as `IosReloadHealthHandler`
   * does for `0x1D`), because the confirm's job is to wait for the main thread. It is sound because the
   * Compose main thread is the only writer ([applyLiteralPatchWithGeneration] swaps the window in, [lookup]
   * drains it), so [LiteralPatchWindow.observe] needs no CAS, and the worker only copies three numbers out
   * through [literalPatchLiveness], for which `@Volatile` is enough. If a `literalXxx` ever ran off the main
   * thread, a lost update could only make `keysObserved` smaller: an over-cautious verdict, never a false
   * green.
   */
  @Volatile
  private var liveWindow: LiteralPatchWindow? = null

  /**
   * One literal patch's liveness window: which of the keys just written has a live reader re-read?
   *
   * [patchedKeys] is fixed at arm time (the consumable keys of that patch); [unread] drains as composition
   * re-reads them, so `unread.isEmpty()` means every patched key was consumed by a reader on screen now.
   * See [liveWindow] for the threading.
   */
  private class LiteralPatchWindow(val generation: Long, private val patchedKeys: Set<String>) {

    /** Keys of `patchedKeys` that no wrapper site has re-read since this patch armed. */
    @Volatile
    private var unread: Set<String> = patchedKeys

    /** Copy-on-write, and only for a key still pending, so a window costs at most `patchedKeys.size` small
     *  allocations however many literals the screen reads. */
    fun observe(key: String) {
      val pending = unread
      if (key in pending) unread = pending - key
    }

    val keysPatched: Int get() = patchedKeys.size

    val keysObserved: Int get() = patchedKeys.size - unread.size
  }

  /** Registers [key] as a live wrapper site (see [registeredSites]), subscribes the calling recompose scope
   *  to [version], then reads [literalMap]`[key]`. */
  private inline fun <T> lookup(key: String, default: T, cast: (Any?) -> T?): T {
    registeredSites.add(key) // this read is the evidence that a consumer site exists for `key` here
    // `registeredSites` shows a site existed once; this records a read after the patch armed. Cheap: a
    // volatile read, then a `Set.contains` against a set that is empty once the window has drained.
    liveWindow?.observe(key)
    version.value // snapshot read → recompose-scope subscription (the invalidation seam)
    return cast(literalMap[key]) ?: default
  }

  public fun literalString(key: String, default: String): String = lookup(key, default) { it as? String }

  public fun literalInt(key: String, default: Int): Int = lookup(key, default) { it as? Int }

  public fun literalLong(key: String, default: Long): Long = lookup(key, default) { it as? Long }

  public fun literalFloat(key: String, default: Float): Float = lookup(key, default) { it as? Float }

  public fun literalDouble(key: String, default: Double): Double = lookup(key, default) { it as? Double }

  public fun literalBoolean(key: String, default: Boolean): Boolean = lookup(key, default) { it as? Boolean }

  public fun literalChar(key: String, default: Char): Char = lookup(key, default) { it as? Char }

  /** True if any literal patch is stored, including keys no registered site has read yet (parity with
   *  Android's `hasLiteralPatches`, which shares its map with `res:*` keys the same way). */
  public val hasLiteralPatches: Boolean get() = literalMap.isNotEmpty()

  /**
   * Forces [version] to be created now. Call this before the first composition (the
   * `hotSwanComposeUIViewController` entry wrapper does, when the view controller is created). Compose does
   * not track a read of snapshot state created lazily during the same composition pass that reads it, so
   * without this the first in-composition `literalXxx` read (which runs `Interpreter`'s lazy init) would
   * establish no dependency, and the initial screen would ignore a literal patch until something else
   * recomposed it.
   */
  public fun prime() {
    version.value
  }

  /**
   * Resets the literal overlay across a warm restart: the literal half of the shared-world reset.
   * `HotSwanBlocks.resetForWarmRestart()` is the block-registry half; neither is the whole scope on its own.
   *
   * "Sticky until the swapped image carries the new constant as its `default`" relies on two things:
   *  1. each `dlopen`ed framework being a complete second Kotlin world with its own copy of this object, so
   *     the swapped-in image reads an empty [literalMap]. `hotswan.iosSharedWorldReload` removes this by
   *     construction.
   *  2. the warm restart being caused by the same edit that set the literal. When a value is changed and
   *     then changed back or superseded, and the save that lands takes the full leg, the new bytecode's
   *     `default` is the original constant while the overlay still holds the intermediate one. A shared
   *     overlay would render the old value over a freshly compiled body and report a successful reload.
   *
   * It is a sibling of the registry half, not called from it: the module graph forbids the call
   * (`HotSwanBlocks` lives in `:interpreter-runtime-compose`, a dependency of this module), and the halves
   * have different sequencing constraints. The registry half invalidates composed groups
   * (`invalidateGroupsWithKey` opens a `SlotWriter`) and must not run inside a composition; this half is
   * three field writes.
   *
   * Called through `HotSwanWarmRestartReset.runAtSwap` (which takes this half as a lambda) from
   * `HotSwanReloadContainer.applyEntryResolution`'s `Resolved` branch, after the outgoing root stops
   * composing and before the incoming one composes; the ordering argument is written at that call site.
   * `HotSwanReloadableRoot`'s `consumeWarmRestartMarker()` branch needs no call: only the container writes
   * that marker, so the branch fires only in the freshly swapped-in image, where both halves are clear.
   *
   * Returns how many patched keys were dropped, so that zero (nothing was ever patched in the outgoing world)
   * is distinguishable from a reset that never ran.
   */
  public fun resetForWarmRestart(): Int {
    val dropped = literalMap.size
    // The incoming image's `literalInt("File.kt:offset", <its own compiled constant>)` must fall through to
    // that constant rather than to a value the previous world patched in.
    literalMap = emptyMap()
    // A key counts as consumable only if it is registered, and the IDE skips the full reload on that count.
    // In a shared world these are the outgoing image's sites, including sites the edit deleted, so keeping
    // them would report patches as consumable for sites that no longer exist. Clearing is free at the swap:
    // the incoming image has not composed yet, and every live site re-registers on its first read.
    registeredSites.clear()
    // A window armed in the outgoing composition would be drained by the incoming image's first reads and
    // answer the `0x1F` confirm with keysObserved == keysPatched for a patch this image never applied. Null
    // makes the reading absent, which the host treats as unproven.
    liveWindow = null
    // Deliberately kept:
    //  - [version] is the recompose subscription, not a value; replacing it would orphan every reader. Only
    //    changes recompose, so the inherited counter is inert. It is not bumped either: nothing in the
    //    incoming world has subscribed yet.
    //  - [literalPatchGeneration] is a monotone stamp and must never be reset (like
    //    `HotSwanBlocks.revertEpochs`): a reused generation would let a `0x1F` confirm about an old patch be
    //    answered by a new one. Only an actual patch mints one.
    //  - [NOTHING_APPLIED] and [NO_LITERAL_PATCH_GENERATION] are immutable.
    return dropped
  }

  /**
   * Merges `{key → typed value}` into [literalMap] (copy-on-write) and bumps [version] to recompose every
   * literal reader. Returns the count of keys with a registered consumer site on this runtime
   * ([registeredSites]), not the merged size; that count is the `0x10` reply's `patched`.
   *
   * A mixed Android+iOS session pushes Android resource edits (`res:*` keys, consumed only by Android's
   * `resourceXxx` wrappers) over the same `0x0F` frame. Counting them would make the IDE report values live
   * on iOS that nothing on Kotlin/Native renders, and skip the full reload the edit needs; reporting only
   * consumable keys makes such a push a partial (`patched < requested`), which the IDE answers with a full
   * reload. Accepted trade-off: a literal whose site has not composed yet in this process (a never-visited
   * screen) also reports as non-consumable and takes the full reload.
   *
   * Every parsed key is still stored, so a site that has not read yet picks the patch up on its first read.
   * [version] is bumped only when at least one consumable key merged: every composed reader's key is
   * registered, so a batch with none cannot have changed a value a live reader sees.
   *
   * Must be called on the Compose main thread; the socket handler hops there through `HotSwanReloadServer`'s
   * `dispatch_sync(main)` bridge.
   */
  public fun applyLiteralPatch(typedValues: Map<String, Any?>): Int =
    applyLiteralPatchWithGeneration(typedValues).patched

  /**
   * Forgets [keys] as read sites because no installed body reads them any more (`HotSwanLiteralReads.retire`).
   * Otherwise a replaced, reverted or uninstalled stream would leave its interpreted keys registered, and a
   * patch of one would count as consumed while the compiled body on screen reads the key without the prefix.
   * Changes no snapshot state, since it can run inside a composition (a revert); the overlay entries stay,
   * and a stream installed later drops its own before reading them.
   */
  public fun forgetLiteralSites(keys: Collection<String>) {
    registeredSites.removeAll(keys.toSet())
  }

  /**
   * Drops the overlay entries for [keys] (`'\n'`-separated), the keys a just-installed delta body reads.
   * That body was compiled from the current source, so its literal default is the current value, and an
   * older patch would otherwise shadow it for the rest of the process. The delta's generated install entry
   * calls this once per installed body, on the main thread. Returns how many were dropped; readers recompose
   * only when one was.
   *
   * Per key, never per file: a body of the same file that the delta did not carry still runs the compiled
   * code a patch compensates for, and dropping its key would put an older default back on screen.
   */
  public fun dropLiteralOverlayKeys(keys: String): Int {
    val current = literalMap
    if (current.isEmpty() || keys.isEmpty()) return 0
    val present = keys.split('\n').filter { it in current }
    if (present.isEmpty()) return 0
    literalMap = HashMap(current).apply { present.forEach { remove(it) } }
    version.value = version.value + 1
    Snapshot.sendApplyNotifications()
    return present.size
  }

  /**
   * [applyLiteralPatch] plus the generation the IDE confirms against; the entry point the socket path uses.
   *
   * `patched` only counts map insertions: this returns before the recompose it schedules has run, and
   * [registeredSites] keeps a key after its screen is disposed, by design, so a key read by a screen the
   * user has since left is still registered. Compose screen A (reads `K`), navigate to B, save an edit to
   * `K`, and `patched` is 1 over a screen that cannot show the change. The truthful answer needs a second
   * question asked after the composition has run: the `0x1F`/`0x20` render confirm, answered from the
   * window armed here ([liveWindow]).
   *
   * The generation is [NO_LITERAL_PATCH_GENERATION] whenever this call armed nothing (an empty batch, or no
   * key with a registered consumer site), as on Android (`patchGeneration` stays `-1` unless `n > 0`), so
   * such a batch never hands the IDE the previous patch's generation to confirm against.
   */
  public fun applyLiteralPatchWithGeneration(typedValues: Map<String, Any?>): LiteralPatchApplication {
    if (typedValues.isEmpty()) return NOTHING_APPLIED
    literalMap = HashMap(literalMap).apply { putAll(typedValues) }
    // A key that an installed body also reads under the interpreted prefix, sent without the prefix, reaches
    // the compiled readers and not that body, so it is no receipt for the literal and the IDE takes the
    // structural reload. The IDE normally sends such a literal under the prefix; this covers an IDE that has
    // lost its view of the app (after an IDE restart).
    val consumableNow = typedValues.keys.filterTo(LinkedHashSet()) { key ->
      key in registeredSites && !(
        !key.startsWith(INTERPRETED_LITERAL_KEY_PREFIX) &&
          (INTERPRETED_LITERAL_KEY_PREFIX + key).let { it in registeredSites && it !in typedValues }
        )
    }
    if (consumableNow.isEmpty()) return NOTHING_APPLIED
    val generation = literalPatchGeneration + 1
    literalPatchGeneration = generation
    // Armed before the bump, because the bump schedules the recompose whose reads this window counts.
    liveWindow = LiteralPatchWindow(generation, consumableNow)
    version.value = version.value + 1
    Snapshot.sendApplyNotifications()
    return LiteralPatchApplication(consumableNow.size, generation)
  }

  /**
   * What the running composition has done with the newest literal patch, or `null` while none has been
   * armed in this image. The `0x1F` render confirm is answered from this.
   *
   * Read on the socket accept worker without a compose-thread hop; see [liveWindow] for the single-writer
   * contract that makes that sound.
   */
  public fun literalPatchLiveness(): LiteralPatchLiveness? =
    liveWindow?.let { LiteralPatchLiveness(it.generation, it.keysPatched, it.keysObserved) }

  /**
   * Parses wire `{key → stringified value}` + `{key → type name}` into `{key → typed value}`, mirroring
   * Android's `Interpreter.parseLiteralPatchValues`. `int`/`long` accept hex (`0x…`), binary (`0b…`) and
   * signed decimal because the IDE forwards the source form of the literal (for example `"0xE58755B1"` for
   * `Color(0xE58755B1)`), which a plain `toLongOrNull()` rejects. An unparseable value is skipped rather
   * than aborting the batch.
   */
  public fun parseLiteralPatchValues(
    patches: Map<String, String>,
    types: Map<String, String>,
  ): Map<String, Any?> {
    if (patches.isEmpty()) return emptyMap()
    val out = LinkedHashMap<String, Any?>(patches.size)
    for ((k, v) in patches) {
      val typed: Any? = when (types[k]?.lowercase()) {
        "int" -> parseIntFlexible(v) ?: continue
        "long" -> parseLongFlexible(v) ?: continue
        "float" -> v.toFloatOrNull() ?: continue
        "double" -> v.toDoubleOrNull() ?: continue
        "boolean" -> v.toBooleanStrictOrNull() ?: continue
        "char" -> v.singleOrNull() ?: continue
        "string", null -> v
        else -> v // unknown type tag: treat as string
      }
      out[k] = typed
    }
    return out
  }

  /**
   * Parses a `Long` from decimal, hex (`0x…`/`0X…`) or binary (`0b…`/`0B…`), with an optional sign and a
   * tolerated trailing `L`/`l`. Hex and binary magnitudes are parsed unsigned and reinterpreted as two's
   * complement, so a full-width `0xFFFFFFFF…` value round-trips. Returns null on any failure.
   */
  private fun parseLongFlexible(raw: String): Long? {
    var s = raw.trim()
    if (s.endsWith("L") || s.endsWith("l")) s = s.dropLast(1)
    if (s.isEmpty()) return null
    val negative = s.startsWith("-")
    if (negative || s.startsWith("+")) s = s.substring(1)
    val magnitude: Long = when {
      s.startsWith("0x") || s.startsWith("0X") -> s.substring(2).toULongOrNull(16)?.toLong()
      s.startsWith("0b") || s.startsWith("0B") -> s.substring(2).toULongOrNull(2)?.toLong()
      else -> s.toLongOrNull()
    } ?: return null
    return if (negative) -magnitude else magnitude
  }

  /** `Int` counterpart of [parseLongFlexible]. Accepts the signed range and an unsigned 32-bit hex form
   *  (`0xFFFFFFFF` → -1), so a 32-bit hex literal wraps to the same `Int` the compiler baked. */
  private fun parseIntFlexible(raw: String): Int? {
    val v = parseLongFlexible(raw) ?: return null
    return when {
      v in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() -> v.toInt()
      v in 0L..0xFFFFFFFFL -> v.toInt() // unsigned 32-bit hex → signed Int (two's complement)
      else -> null
    }
  }
}

/**
 * What one [Interpreter.applyLiteralPatchWithGeneration] call did.
 *
 * @property patched how many pushed keys had a registered consumer site on this runtime: the `0x10` reply's
 *   count, and a receipt for map insertions only.
 * @property generation the liveness window this call armed, or [Interpreter.NO_LITERAL_PATCH_GENERATION]
 *   when it armed none. A per-call output, never a running counter, so a batch with no consumable key hands
 *   the host nothing rather than the previous patch's number.
 */
public class LiteralPatchApplication(public val patched: Int, public val generation: Long)

/**
 * A point-in-time read of the newest literal patch's liveness window: the three numbers the `0x1F` render
 * confirm answers with.
 *
 * @property generation which patch these numbers describe. The host compares it with the generation it was
 *   given, so a newer one is reported as another push's verdict rather than attributed to this one.
 * @property keysPatched keys that patch merged into the overlay that had a registered consumer site.
 * @property keysObserved of those, how many a wrapper site has re-read since the patch armed, that is how
 *   many a live composition actually consumed. `0` with a non-zero [keysPatched] means the value is in the
 *   overlay and nothing on screen asked for it.
 */
public class LiteralPatchLiveness(
  public val generation: Long,
  public val keysPatched: Int,
  public val keysObserved: Int,
)
