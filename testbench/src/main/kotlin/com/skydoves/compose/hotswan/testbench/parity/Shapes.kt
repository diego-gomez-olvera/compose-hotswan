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

/**
 * One parity-matrix row: a source edit as a before and after of the same fixture, joined across legs by [id]. The
 * truth is a from-scratch boot of [edited], not a hand-written expectation.
 *
 * @param expectRefusal the corpus's own prediction, used only to catch fixture bugs; it never affects the verdict.
 */
public class Shape(
  public val id: String,
  public val summary: String,
  public val base: Map<String, String>,
  public val edited: Map<String, String>,
  public val expectRefusal: Boolean = false,
) {
  init {
    require(base.keys == edited.keys) {
      "shape `$id`: a reload recompiles the whole fixture, so the file SET must not change between " +
        "base and edited (base=${base.keys}, edited=${edited.keys})"
    }
    require(base != edited) { "shape `$id`: base and edited are identical — it edits nothing" }
  }

  override fun toString(): String = id
}

/**
 * Twelve shapes spanning what the legs disagree about. [HOISTED_LAMBDA_CONTENT] deliberately hides an edit behind an
 * unchanged skippable wrapper, which calls `skipToGroupEnd()` because its hoisted lambda argument looks unchanged, and
 * [REORDER_KEYED] moves a block, since a reversal is something a wrong `move` gets right.
 */
public object ShapeCorpus {

  private const val PKG = "com.skydoves.compose.hotswan.testbench.parityfixture"

  private fun root(body: String, imports: String = ""): String =
    """
    package $PKG

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.key
    import androidx.compose.runtime.remember
    import com.skydoves.compose.hotswan.testbench.Node
    import com.skydoves.compose.hotswan.testbench.fastpath.FixtureSink
    $imports

    @Composable
    public fun Root() {
      FixtureSink.line = "parity"
      Node("Root") {
    $body
      }
    }
    """.trimIndent()

  private fun tokens(body: String): String =
    """
    package $PKG

    $body
    """.trimIndent()

  /** A literal argument: the edit a block swap alone cannot deliver. */
  public val LITERAL_PROP: Shape = Shape(
    id = "literal-prop",
    summary = "change a string literal passed as a node prop",
    base = mapOf("Root.kt" to root("""    Node("Header", mapOf("text" to "before"))""")),
    edited = mapOf("Root.kt" to root("""    Node("Header", mapOf("text" to "after"))""")),
  )

  /** A call added to a body: the structural edit a swap reaches without help. */
  public val ADD_NODE: Shape = Shape(
    id = "add-node",
    summary = "add a sibling node call inside a composable body",
    base = mapOf("Root.kt" to root("""    Node("A")""")),
    edited = mapOf(
      "Root.kt" to root(
        """    Node("A")
        Node("B")""",
      ),
    ),
  )

  /** A call removed: the other direction, which lowers the group count. */
  public val REMOVE_NODE: Shape = Shape(
    id = "remove-node",
    summary = "remove a sibling node call from a composable body",
    base = mapOf(
      "Root.kt" to root(
        """    Node("A")
        Node("B")""",
      ),
    ),
    edited = mapOf("Root.kt" to root("""    Node("A")""")),
  )

  /** A keyed list reordered by a block of two: `[a,b,c,d] -> [c,d,a,b]`. */
  public val REORDER_KEYED: Shape = Shape(
    id = "reorder-keyed",
    summary = "reorder a key()ed list by a two-element block",
    base = mapOf(
      "Root.kt" to root(
        """    for (label in listOf("a", "b", "c", "d")) {
          key(label) { Node("Row", mapOf("label" to label)) }
        }""",
      ),
    ),
    edited = mapOf(
      "Root.kt" to root(
        """    for (label in listOf("c", "d", "a", "b")) {
          key(label) { Node("Row", mapOf("label" to label)) }
        }""",
      ),
    ),
  )

  /** Re-nesting: an existing node wrapped in a new parent, which replaces groups. */
  public val WRAP_NODE: Shape = Shape(
    id = "wrap-node",
    summary = "wrap an existing node in a new parent node",
    base = mapOf("Root.kt" to root("""    Node("Text", mapOf("v" to 1))""")),
    edited = mapOf(
      "Root.kt" to root(
        """    Node("Box") {
          Node("Text", mapOf("v" to 1))
        }""",
      ),
    ),
  )

  /** A conditional whose branch is decided by a cross-file `val`; the group count moves with it. */
  public val CONDITIONAL_BRANCH: Shape = Shape(
    id = "conditional-branch",
    summary = "flip an if/else branch through a cross-file val",
    base = mapOf(
      "Root.kt" to root(
        """    if (showDetail) {
          Node("Detail")
        } else {
          Node("Summary")
        }""",
      ),
      "Tokens.kt" to tokens("public val showDetail: Boolean = false"),
    ),
    edited = mapOf(
      "Root.kt" to root(
        """    if (showDetail) {
          Node("Detail")
        } else {
          Node("Summary")
        }""",
      ),
      "Tokens.kt" to tokens("public val showDetail: Boolean = true"),
    ),
  )

  /** A loop whose iteration count changes: one more group, and one more node. */
  public val LOOP_COUNT: Shape = Shape(
    id = "loop-count",
    summary = "change how many times a loop emits",
    base = mapOf("Root.kt" to root("""    for (i in 0 until 2) { Node("Item", mapOf("i" to i)) }""")),
    edited = mapOf("Root.kt" to root("""    for (i in 0 until 3) { Node("Item", mapOf("i" to i)) }""")),
  )

  /**
   * An edit inside a `remember { }` with unchanged keys: the reload succeeds but `remember` returns the base image's
   * value, while a fresh boot shows the new one.
   */
  public val REMEMBER_BODY: Shape = Shape(
    id = "remember-body",
    summary = "edit inside a remember { } block whose keys did not change",
    base = mapOf(
      "Root.kt" to root(
        """    val label = remember { "before" }
        Node("Text", mapOf("label" to label))""",
      ),
    ),
    edited = mapOf(
      "Root.kt" to root(
        """    val label = remember { "after" }
        Node("Text", mapOf("label" to label))""",
      ),
    ),
  )

  /** A renamed composable: the plugin refuses the whole delta (all-or-nothing), the correct outcome. */
  public val RENAME_COMPOSABLE: Shape = Shape(
    id = "rename-composable",
    summary = "rename a composable the running composition is keyed to",
    base = mapOf(
      "Root.kt" to root("""    Header()""") + "\n\n" +
        """
        @Composable
        public fun Header() {
          Node("Header", mapOf("text" to "hello"))
        }
        """.trimIndent(),
    ),
    edited = mapOf(
      "Root.kt" to root("""    Banner()""") + "\n\n" +
        """
        @Composable
        public fun Banner() {
          Node("Header", mapOf("text" to "hello"))
        }
        """.trimIndent(),
    ),
    expectRefusal = true,
  )

  /** A top-level `val` in a second file: the cross-file shape at headless scale. */
  public val CROSS_FILE_VAL: Shape = Shape(
    id = "cross-file-val",
    summary = "change a top-level val read across a file facade",
    base = mapOf(
      "Root.kt" to root("""    Node("Title", mapOf("text" to title))"""),
      "Tokens.kt" to tokens("""public val title: String = "before""""),
    ),
    edited = mapOf(
      "Root.kt" to root("""    Node("Title", mapOf("text" to title))"""),
      "Tokens.kt" to tokens("""public val title: String = "after""""),
    ),
  )

  /** An edit inside a non-capturing `@Composable` lambda passed to an unchanged wrapper. */
  public val HOISTED_LAMBDA_CONTENT: Shape = Shape(
    id = "hoisted-lambda-content",
    summary = "edit inside a non-capturing @Composable lambda passed to an unchanged wrapper",
    base = mapOf(
      "Root.kt" to root("""    Frame { Node("Slot", mapOf("v" to "before")) }""") + "\n\n" +
        """
        @Composable
        public fun Frame(content: @Composable () -> Unit) {
          Node("Frame") { content() }
        }
        """.trimIndent(),
    ),
    edited = mapOf(
      "Root.kt" to root("""    Frame { Node("Slot", mapOf("v" to "after")) }""") + "\n\n" +
        """
        @Composable
        public fun Frame(content: @Composable () -> Unit) {
          Node("Frame") { content() }
        }
        """.trimIndent(),
    ),
  )

  /** The edit is in a callee's body, not the root's: the ordinary case, and the control for the rest. */
  public val CALLEE_BODY: Shape = Shape(
    id = "callee-body",
    summary = "edit the body of a composable the root calls",
    base = mapOf(
      "Root.kt" to root("""    Badge()""") + "\n\n" +
        """
        @Composable
        public fun Badge() {
          Node("Badge", mapOf("count" to 1))
        }
        """.trimIndent(),
    ),
    edited = mapOf(
      "Root.kt" to root("""    Badge()""") + "\n\n" +
        """
        @Composable
        public fun Badge() {
          Node("Badge", mapOf("count" to 2))
        }
        """.trimIndent(),
    ),
  )

  /** The corpus in a fixed order: the matrix's row order. */
  public val ALL: List<Shape> = listOf(
    LITERAL_PROP,
    ADD_NODE,
    REMOVE_NODE,
    REORDER_KEYED,
    WRAP_NODE,
    CONDITIONAL_BRANCH,
    LOOP_COUNT,
    REMEMBER_BODY,
    RENAME_COMPOSABLE,
    CROSS_FILE_VAL,
    HOISTED_LAMBDA_CONTENT,
    CALLEE_BODY,
  )

  public val IDS: List<String> = ALL.map { it.id }

  public fun byId(id: String): Shape =
    ALL.firstOrNull { it.id == id } ?: throw IllegalArgumentException("no such shape: `$id`. Known: $IDS")

  init {
    require(ALL.map { it.id }.distinct().size == ALL.size) { "duplicate shape id in the corpus" }
  }
}
