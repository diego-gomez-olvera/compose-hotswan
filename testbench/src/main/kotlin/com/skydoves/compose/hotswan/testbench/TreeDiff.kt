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

/**
 * A line diff between two [TreeApplier.dump]s, before and after a reload. Uses a minimal LCS edit script (dumps are
 * small), so a reordered list is not reported as a replaced one.
 */
public class TreeDiff private constructor(
  /** The pre-reload dump, split into lines. */
  public val before: List<String>,
  /** The post-reload dump, split into lines. */
  public val after: List<String>,
  /** Every edit, in order: `Op.Same` / `Op.Removed` / `Op.Added`. */
  public val edits: List<Op>,
) {

  public sealed class Op(public val line: String) {
    public class Same(line: String) : Op(line)
    public class Removed(line: String) : Op(line)
    public class Added(line: String) : Op(line)
  }

  /** Lines present only in [before], in order: what the reload took away. */
  public val removed: List<String> = edits.filterIsInstance<Op.Removed>().map { it.line }

  /** Lines present only in [after], in order: what the reload added. */
  public val added: List<String> = edits.filterIsInstance<Op.Added>().map { it.line }

  /** True when the two trees are identical. A reload whose diff is empty applied nothing. */
  public val isEmpty: Boolean = removed.isEmpty() && added.isEmpty()

  /** Only the changed lines, prefixed `- ` / `+ `: what assertions should compare. */
  public val changes: List<String> =
    edits.mapNotNull {
      when (it) {
        is Op.Removed -> "- " + it.line
        is Op.Added -> "+ " + it.line
        is Op.Same -> null
      }
    }

  /** Unified diff with [context] unchanged lines around each hunk: the human-readable form. */
  public fun unified(context: Int = 2): String {
    if (isEmpty) return ""
    val keep = BooleanArray(edits.size)
    for ((i, e) in edits.withIndex()) {
      if (e is Op.Same) continue
      for (j in (i - context).coerceAtLeast(0)..(i + context).coerceAtMost(edits.size - 1)) keep[j] = true
    }
    val out = StringBuilder()
    var gap = false
    for ((i, e) in edits.withIndex()) {
      if (!keep[i]) {
        gap = true
        continue
      }
      if (gap && out.isNotEmpty()) out.append("@@\n")
      gap = false
      out.append(
        when (e) {
          is Op.Removed -> "- "
          is Op.Added -> "+ "
          is Op.Same -> "  "
        },
      ).append(e.line).append('\n')
    }
    return out.toString().trimEnd('\n')
  }

  override fun toString(): String = if (isEmpty) "(no change)" else unified()

  public companion object {

    /** Diff two [TreeApplier.dump] strings. */
    public fun of(before: String, after: String): TreeDiff = of(lines(before), lines(after))

    public fun of(before: List<String>, after: List<String>): TreeDiff =
      TreeDiff(before, after, script(before, after))

    private fun lines(dump: String): List<String> =
      if (dump.isEmpty()) emptyList() else dump.split("\n")

    /** Longest-common-subsequence edit script; minimal, so a move is not reported as delete plus insert. */
    private fun script(a: List<String>, b: List<String>): List<Op> {
      val n = a.size
      val m = b.size
      val lcs = Array(n + 1) { IntArray(m + 1) }
      for (i in n - 1 downTo 0) {
        for (j in m - 1 downTo 0) {
          lcs[i][j] = if (a[i] == b[j]) lcs[i + 1][j + 1] + 1 else maxOf(lcs[i + 1][j], lcs[i][j + 1])
        }
      }
      val out = ArrayList<Op>(n + m)
      var i = 0
      var j = 0
      while (i < n && j < m) {
        when {
          a[i] == b[j] -> {
            out.add(Op.Same(a[i]))
            i++
            j++
          }
          lcs[i + 1][j] >= lcs[i][j + 1] -> out.add(Op.Removed(a[i++]))
          else -> out.add(Op.Added(b[j++]))
        }
      }
      while (i < n) out.add(Op.Removed(a[i++]))
      while (j < m) out.add(Op.Added(b[j++]))
      return out
    }
  }
}
