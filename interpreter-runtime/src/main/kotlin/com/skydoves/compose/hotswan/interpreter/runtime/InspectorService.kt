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

import android.os.Handler
import android.os.Looper
import com.skydoves.compose.hotswan.protocol.Messages
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Server side of the Composition Inspector: walks every live root composition
 * (`RecomposerInvalidator.collectKnownCompositions`) and returns a flat, parent-indexed
 * [Messages.InspectorData] JSON snapshot. Read-only. The walk runs on the main thread (SlotTable reads
 * elsewhere can race the apply phase); after [MAIN_THREAD_TIMEOUT_MS] an empty snapshot is returned.
 *
 * Reflection contract (as in [SlotPreservation]): `CompositionImpl.slotStorage` -> `CompositionData`,
 * `getCompositionGroups()`, and `CompositionGroup.{getKey, getSourceInfo, getNode, getSlotsSize?}`
 * (`slotsSize` is best-effort, 0 when missing). Names are parsed from `sourceInfo` (`C(FunctionName)…`), and
 * nesting is capped at 4096 groups.
 *
 * The `recomposed` field is always false (it exists only because the wire type has it), so no consumer such
 * as the IDE's "Blast radius" readout may read it as "did this group recompose". The IDE's
 * `CompositionSnapshotDiff` compares consecutive snapshots instead and reports a group whose shape did not
 * change as unknown, since one that re-composed to the same shape looks identical to one that was skipped.
 */
internal object InspectorService {

  private const val TAG: String = "HotSwanV2"
  private const val MAIN_THREAD_TIMEOUT_MS: Long = 8_000L
  private const val MAX_DEPTH: Int = 4096

  // Reflection method caches, owner-typed so re-binding is cheap.
  @Volatile private var slotStorageGetter: Method? = null

  @Volatile private var compositionGroupsGetter: Method? = null

  @Volatile private var groupKeyGetter: Method? = null

  @Volatile private var groupSourceInfoGetter: Method? = null

  @Volatile private var groupNodeGetter: Method? = null

  @Volatile private var groupSlotsSizeGetter: Method? = null

  /**
   * Returns a [Messages.InspectorData] JSON string for an INSPECTOR_DATA (`0x0E`) frame, or an empty but valid
   * envelope on any failure.
   */
  fun buildSnapshot(classLoader: ClassLoader): String {
    val result = StringBuilder()
    val compositions = try {
      RecomposerInvalidator.collectKnownCompositions(classLoader)
    } catch (e: Exception) {
      HotLog.w(TAG, "Inspector: collectKnownCompositions failed: ${e.message}")
      return emptySnapshot()
    }
    if (compositions.isEmpty()) {
      return emptySnapshot()
    }

    val nodes = collectNodesOnMainThread(compositions)
    appendJson(result, compositions.size, nodes)
    return result.toString()
  }

  // ── Main-thread trampoline ───────────────────────────────────────────────────

  private fun collectNodesOnMainThread(compositions: List<Any>): List<NodeRecord> {
    if (Looper.myLooper() == Looper.getMainLooper()) {
      return collectNodes(compositions)
    }
    val latch = CountDownLatch(1)
    val collected = java.util.concurrent.atomic.AtomicReference<List<NodeRecord>>(emptyList())
    Handler(Looper.getMainLooper()).post {
      try {
        collected.set(collectNodes(compositions))
      } catch (e: Exception) {
        HotLog.w(TAG, "Inspector: main-thread walk threw: ${e.message}")
      } finally {
        latch.countDown()
      }
    }
    return try {
      if (latch.await(MAIN_THREAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
        collected.get()
      } else {
        HotLog.w(TAG, "Inspector: main-thread walk timed out after ${MAIN_THREAD_TIMEOUT_MS}ms")
        emptyList()
      }
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
      emptyList()
    }
  }

  // ── Composition walk ─────────────────────────────────────────────────────────

  private data class NodeRecord(
    val groupIndex: Int,
    val key: Int,
    val parentIndex: Int,
    val size: Int,
    val sourceInfo: String,
    val name: String,
  )

  private fun collectNodes(compositions: List<Any>): List<NodeRecord> {
    val out = ArrayList<NodeRecord>(128)
    var nextIndex = 0
    for (composition in compositions) {
      val data = try {
        compositionDataOf(composition)
      } catch (e: Exception) {
        HotLog.w(TAG, "Inspector: compositionDataOf failed on ${composition.javaClass.name}: ${e.message}")
        null
      }
      if (data == null) continue

      // A synthetic root entry per composition.
      val rootIndex = nextIndex++
      out += NodeRecord(
        groupIndex = rootIndex,
        key = composition.identityHashCode(),
        parentIndex = -1,
        size = 0,
        sourceInfo = "",
        name = composition.javaClass.simpleName.ifEmpty { "Composition" },
      )
      nextIndex = walkAndCollect(
        group = data,
        parentIndex = rootIndex,
        out = out,
        nextIndex = nextIndex,
        depthBudget = MAX_DEPTH,
      )
    }
    return out
  }

  private fun walkAndCollect(
    group: Any, // CompositionData OR CompositionGroup
    parentIndex: Int,
    out: ArrayList<NodeRecord>,
    nextIndex: Int,
    depthBudget: Int,
  ): Int {
    if (depthBudget <= 0) return nextIndex
    val children = runCatching {
      compositionGroupsGetter(group.javaClass).invoke(group) as? Iterable<*>
    }.getOrNull() ?: return nextIndex

    var cursor = nextIndex
    for (child in children) {
      if (child == null) continue
      val key = runCatching { groupKeyGetter(child.javaClass).invoke(child) }.getOrNull()
      val keyInt = (key as? Int) ?: key?.hashCode() ?: 0
      val sourceInfo = runCatching {
        groupSourceInfoGetter(child.javaClass).invoke(child) as? String
      }.getOrNull().orEmpty()
      val size = runCatching {
        (groupSlotsSizeGetter(child.javaClass)?.invoke(child) as? Int) ?: 0
      }.getOrDefault(0)
      val name = parseFunctionName(sourceInfo)
      val myIndex = cursor++
      out += NodeRecord(
        groupIndex = myIndex,
        key = keyInt,
        parentIndex = parentIndex,
        size = size,
        sourceInfo = sourceInfo,
        name = name,
      )
      // `CompositionGroup` extends `CompositionData`, so children iterate the same way.
      cursor = walkAndCollect(child, myIndex, out, cursor, depthBudget - 1)
    }
    return cursor
  }

  private fun parseFunctionName(sourceInfo: String): String {
    if (sourceInfo.isEmpty()) return ""
    // Compose source-info format: "C(FunctionName)N(...)42@1234L56:File.kt#hash"
    // or "CC(FunctionName)..." for replaceable groups.
    val idx = sourceInfo.indexOf("C(")
    if (idx < 0) return ""
    val start = idx + 2
    val end = sourceInfo.indexOf(')', start)
    if (end <= start) return ""
    return sourceInfo.substring(start, end)
  }

  // ── Reflection accessors ─────────────────────────────────────────────────────

  private fun compositionDataOf(composition: Any): Any? {
    // `getSlotStorage$runtime()` is the module-mangled accessor of an internal val; skip `$annotations`.
    val getter = slotStorageGetter?.takeIf { it.declaringClass.isInstance(composition) }
      ?: findInChain(composition.javaClass) {
        (
          it.name == "getSlotStorage" ||
            (it.name.startsWith("getSlotStorage\$") && !it.name.endsWith("\$annotations"))
          ) &&
          it.parameterTypes.isEmpty() && it.returnType != Void.TYPE
      }?.also { slotStorageGetter = it }

    val storage = if (getter != null) {
      getter.invoke(composition)
    } else {
      // Fallback: read the `slotStorage` field directly.
      findFieldInChain(composition.javaClass, "slotStorage")?.get(composition)
    }
    return storage
  }

  private fun compositionGroupsGetter(c: Class<*>): Method =
    compositionGroupsGetter?.takeIf { it.declaringClass.isAssignableFrom(c) }
      ?: findInChainOrIface(c) { it.name == "getCompositionGroups" && it.parameterTypes.isEmpty() }!!
        .also { compositionGroupsGetter = it }

  private fun groupKeyGetter(c: Class<*>): Method =
    groupKeyGetter?.takeIf { it.declaringClass.isAssignableFrom(c) }
      ?: findInChainOrIface(c) { it.name == "getKey" && it.parameterTypes.isEmpty() }!!
        .also { groupKeyGetter = it }

  private fun groupSourceInfoGetter(c: Class<*>): Method =
    groupSourceInfoGetter?.takeIf { it.declaringClass.isAssignableFrom(c) }
      ?: findInChainOrIface(c) { it.name == "getSourceInfo" && it.parameterTypes.isEmpty() }!!
        .also { groupSourceInfoGetter = it }

  private fun groupNodeGetter(c: Class<*>): Method =
    groupNodeGetter?.takeIf { it.declaringClass.isAssignableFrom(c) }
      ?: findInChainOrIface(c) { it.name == "getNode" && it.parameterTypes.isEmpty() }!!
        .also { groupNodeGetter = it }

  /** `slotsSize` is not on every Compose `CompositionGroup` variant; best-effort. */
  private fun groupSlotsSizeGetter(c: Class<*>): Method? {
    val cached = groupSlotsSizeGetter?.takeIf { it.declaringClass.isAssignableFrom(c) }
    if (cached != null) return cached
    val found = findInChainOrIface(c) { it.name == "getSlotsSize" && it.parameterTypes.isEmpty() }
    if (found != null) groupSlotsSizeGetter = found
    return found
  }

  private inline fun findInChain(start: Class<*>, pred: (Method) -> Boolean): Method? {
    var c: Class<*>? = start
    while (c != null) {
      c.declaredMethods.firstOrNull(pred)?.let {
        it.isAccessible = true
        return it
      }
      c = c.superclass
    }
    return null
  }

  private inline fun findInChainOrIface(start: Class<*>, pred: (Method) -> Boolean): Method? {
    findInChain(start, pred)?.let { return it }
    // Also walk interfaces (methods may be exposed through a default-impl bridge).
    val seen = HashSet<Class<*>>()
    val stack = ArrayDeque<Class<*>>().apply { add(start) }
    while (stack.isNotEmpty()) {
      val c = stack.removeFirst()
      if (!seen.add(c)) continue
      for (iface in c.interfaces) {
        iface.methods.firstOrNull(pred)?.let {
          it.isAccessible = true
          return it
        }
        stack.add(iface)
      }
      c.superclass?.let { stack.add(it) }
    }
    return null
  }

  private fun findFieldInChain(start: Class<*>, name: String): java.lang.reflect.Field? {
    var c: Class<*>? = start
    while (c != null) {
      try {
        return c.getDeclaredField(name).apply { isAccessible = true }
      } catch (_: NoSuchFieldException) {
        c = c.superclass
      }
    }
    return null
  }

  // ── JSON serialization (manual, without kotlinx-serialization) ──

  private fun emptySnapshot(): String =
    """{"compositionCount":0,"totalGroups":0,"nodes":[],"timestamp":${System.currentTimeMillis()}}"""

  private fun appendJson(sb: StringBuilder, compositionCount: Int, nodes: List<NodeRecord>) {
    sb.append("""{"compositionCount":""").append(compositionCount)
    sb.append(""","totalGroups":""").append(nodes.size)
    sb.append(""","nodes":[""")
    for ((i, n) in nodes.withIndex()) {
      if (i > 0) sb.append(',')
      sb.append('{')
        .append(""""groupIndex":""").append(n.groupIndex).append(',')
        .append(""""key":""").append(n.key).append(',')
        .append(""""parentIndex":""").append(n.parentIndex).append(',')
        .append(""""size":""").append(n.size).append(',')
        .append(""""sourceInfo":""").append(jsonString(n.sourceInfo)).append(',')
        .append(""""name":""").append(jsonString(n.name)).append(',')
        .append(""""recomposed":false""")
        .append('}')
    }
    sb.append("""],"timestamp":""").append(System.currentTimeMillis()).append('}')
  }

  private fun jsonString(s: String): String {
    val sb = StringBuilder(s.length + 2)
    sb.append('"')
    for (ch in s) {
      when (ch) {
        '\\' -> sb.append("\\\\")
        '"' -> sb.append("\\\"")
        '\n' -> sb.append("\\n")
        '\r' -> sb.append("\\r")
        '\t' -> sb.append("\\t")
        '\b' -> sb.append("\\b")
        '\u000C' -> sb.append("\\f")
        else -> if (ch.code < 0x20) {
          sb.append("\\u").append("%04x".format(ch.code))
        } else {
          sb.append(ch)
        }
      }
    }
    sb.append('"')
    return sb.toString()
  }

  private fun Any.identityHashCode(): Int = System.identityHashCode(this)
}
