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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReusableComposeNode

/**
 * Emits a node into the testbench tree:
 *
 * ```kotlin
 * Node("Column", mapOf("padding" to 8)) {
 *   Node("Text", mapOf("text" to "Pokédex"))
 * }
 * ```
 *
 * dumps as `Column(padding=8)` with an indented `Text(text="Pokédex")`. Built on `ReusableComposeNode`, so a changed
 * node identity means Compose really replaced the node. Overload resolution separates this from the [Node] constructor
 * (three arguments, the last a `MutableList`), which is why the constructor has no one-argument overload.
 */
@Composable
public fun Node(
  name: String,
  props: Map<String, Any?> = emptyMap(),
  content: @Composable () -> Unit = {},
) {
  ReusableComposeNode<Node, TreeApplier>(
    factory = { Node(name, emptyMap(), ArrayList()) },
    update = {
      // `name` too: a reused node would otherwise keep dumping under its old name.
      set(name) { updated -> this.name = updated }
      set(props) { updated -> this.props = updated }
    },
    content = content,
  )
}
