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

import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.runtime.tooling.CompositionGroup

/**
 * The state oracle: records each non-null slot's address (group-key path and index) and object identity, so a diff
 * across a reload lists what [Diff.kept] and what was [Diff.replaced], instead of inferring state loss from a
 * screenshot.
 *
 * - Identities are per JVM run: assert on [diff] or [addresses], never on an identity.
 * - Prove survival with [Diff.provenKept]: interned strings, boxes, `Unit`, enum constants and objects keep their identity
 *   even when rebuilt ([Entry.identityIsEvidence]).
 * - Every slot is captured, including data such as a node's prop bag, so a changed prop replaces one address. Use
 *   [Diff.survived] only for windows that should change nothing; otherwise check which addresses were replaced.
 */
public class StateFingerprint private constructor(
  /** One entry per non-null slot, in composition order. */
  public val entries: List<Entry>,
) {

  /** One slot: [path] and [slot] say where, [type] and [identity] say what is there. */
  public class Entry internal constructor(
    /** Group-key path from the composition root, e.g. `100[0]/-1284[0]/207[2]`. */
    public val path: String,
    /** Index of this slot within its group's own data. */
    public val slot: Int,
    /** The slot value's simple class name. */
    public val type: String,
    /** `System.identityHashCode` of the slot value. Meaningful only within one JVM run. */
    public val identity: Int,
    /**
     * Whether an unchanged [identity] proves the value survived. False for values whose identity is shared by
     * construction: `remember(seed) { "constant" }` re-runs and returns the same interned `String`. Such slots go to
     * [Diff.unprovenKept] instead of [Diff.provenKept].
     */
    public val identityIsEvidence: Boolean,
  ) {
    /** Where, without what: stable across runs, so this is the half an assertion may name. */
    public val address: String get() = path + "#" + slot

    override fun toString(): String =
      address + " " + type + "@" + identity + if (identityIsEvidence) "" else " (identity not evidence)"
  }

  /** `path#slot type` for every entry; stable across runs, unlike [Entry.identity]. */
  public val addresses: List<String> = entries.map { it.address + " " + it.type }

  public val size: Int get() = entries.size

  /** Slot-by-slot changes from `this` to [after], matched by address: a different object at one address is [Diff.replaced]. */
  public fun diff(after: StateFingerprint): Diff {
    val before = entries.associateBy { it.address }
    val now = after.entries.associateBy { it.address }
    val kept = ArrayList<Entry>()
    val replaced = ArrayList<Pair<Entry, Entry>>()
    val removed = ArrayList<Entry>()
    val added = ArrayList<Entry>()
    for ((address, b) in before) {
      val a = now[address]
      when {
        a == null -> removed.add(b)
        a.identity == b.identity && a.type == b.type -> kept.add(b)
        else -> replaced.add(b to a)
      }
    }
    for ((address, a) in now) if (address !in before) added.add(a)
    return Diff(kept, replaced, removed, added)
  }

  /** [replaced] and [removed] are state loss, [kept] is survival, and [added] is new state. */
  public class Diff(
    /** Same address, same object: the state survived the reload. */
    public val kept: List<Entry>,
    /** Same address, different object, as `before to after`. This is silent state loss. */
    public val replaced: List<Pair<Entry, Entry>>,
    /** The address is gone. State loss too, and usually a structural change with it. */
    public val removed: List<Entry>,
    /** A new address. Expected when the reload adds `remember`s; suspicious when it does not. */
    public val added: List<Entry>,
  ) {

    /** No slot was replaced and none disappeared: every pre-reload value is still where it was. */
    public val survived: Boolean = replaced.isEmpty() && removed.isEmpty()

    /** The [kept] entries whose survival is proven ([Entry.identityIsEvidence]); assert survival here. */
    public val provenKept: List<Entry> = kept.filter { it.identityIsEvidence }

    /** [kept] entries whose identity could not have changed anyway: not failures, not evidence. */
    public val unprovenKept: List<Entry> = kept.filterNot { it.identityIsEvidence }

    /** Fraction of pre-reload slots that survived, `1.0` when there were none to lose. */
    public val survivalRate: Double =
      (kept.size + replaced.size + removed.size).let { total ->
        if (total == 0) 1.0 else kept.size.toDouble() / total
      }

    /** A failure message that names the losses instead of asserting that there were none. */
    public fun report(): String = buildString {
      append("state: kept=").append(kept.size)
        .append(" (proven=").append(provenKept.size)
        .append(", identity-not-evidence=").append(unprovenKept.size).append(")")
        .append(" replaced=").append(replaced.size)
        .append(" removed=").append(removed.size)
        .append(" added=").append(added.size)
        .append(" survival=").append(String.format("%.2f", survivalRate))
      for ((b, a) in replaced) append("\n  REPLACED ").append(b).append("  ->  ").append(a)
      for (b in removed) append("\n  REMOVED  ").append(b)
      for (a in added) append("\n  ADDED    ").append(a)
    }

    override fun toString(): String = report()
  }

  public companion object {

    /** Fingerprint a live composition. `Harness.data` is where a fixture's [CompositionData] comes from. */
    public fun of(data: CompositionData): StateFingerprint {
      val entries = ArrayList<Entry>()
      collect(data.compositionGroups, "", entries)
      return StateFingerprint(entries)
    }

    /** A readable type name; anonymous classes have an empty `simpleName`, so the binary name's last segment is used. */
    private fun typeNameOf(value: Any): String {
      val type = value.javaClass
      return type.simpleName.ifEmpty { type.name.substringAfterLast('.') }
    }

    /** False for values whose identity is shared by construction. Conservative: over-flagging only costs a proof. */
    private fun identityIsEvidence(value: Any): Boolean = when (value) {
      // Interned by the compiler for every literal, and by `String.intern()` for the rest.
      is String -> false
      // `valueOf` caches: `Boolean.TRUE/FALSE`, `Character` < 128, the integral boxes in [-128, 127].
      is Boolean, is Char, is Number -> false
      // One instance per constant, forever.
      is Enum<*>, is Unit -> false
      // One instance per loaded class, forever.
      is Class<*> -> false
      // A Kotlin `object`: its `INSTANCE` is the only instance there will ever be.
      else -> !isKotlinObject(value.javaClass)
    }

    /** Cached: the uncached check throws and catches `NoSuchFieldException` for most slots. */
    private val kotlinObjects = HashMap<Class<*>, Boolean>()

    private fun isKotlinObject(type: Class<*>): Boolean = kotlinObjects.getOrPut(type) {
      type.declaredFields.any {
        it.name == "INSTANCE" && it.type == type && java.lang.reflect.Modifier.isStatic(it.modifiers)
      }
    }

    private fun collect(groups: Iterable<CompositionGroup>, prefix: String, into: MutableList<Entry>) {
      // Occurrence index per key, so sibling groups sharing a key get distinct, order-stable addresses.
      val seen = HashMap<String, Int>()
      for (group in groups) {
        val key = group.key.toString()
        val occurrence = seen.getOrDefault(key, 0)
        seen[key] = occurrence + 1
        val path = if (prefix.isEmpty()) "$key[$occurrence]" else "$prefix/$key[$occurrence]"
        for ((index, value) in group.data.withIndex()) {
          if (value == null) continue
          into.add(
            Entry(
              path = path,
              slot = index,
              type = typeNameOf(value),
              identity = System.identityHashCode(value),
              identityIsEvidence = identityIsEvidence(value),
            ),
          )
        }
        collect(group.compositionGroups, path, into)
      }
    }
  }
}
