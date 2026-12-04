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

/**
 * JVMS 4.3 descriptor parsing used by the interpreter to pop the right number of operand-stack slots
 * before an INVOKE* and push the right kind of return value after it.
 *
 * Examples:
 *   "(I)V"                  one int argument, no return value
 *   "(Ljava/lang/String;)V" one reference argument
 *   "(JD)Z"                 long and double arguments (two slots each), boolean return
 *   "([Ljava/lang/Object;Ljava/lang/Object;)V"  an array reference and a reference
 */
internal object Descriptors {

  /**
   * Parsed method descriptor, computed once and cached. The interpreter reads descriptors on every
   * INVOKE* and frame entry, and parsing each time showed up in profiles. Distinct descriptor strings
   * form a small, bounded set, so a flat [ConcurrentHashMap] keyed by the string is enough. [params]
   * is an unmodifiable view.
   */
  internal class Parsed(
    val params: List<String>,
    val returnDesc: String,
    val paramSlotCount: Int,
  )

  private val parsedCache = java.util.concurrent.ConcurrentHashMap<String, Parsed>()

  fun parsed(methodDescriptor: String): Parsed = parsedCache.getOrPut(methodDescriptor) {
    require(methodDescriptor.startsWith("(")) { "method descriptor must start with '(' — was: $methodDescriptor" }
    val end = methodDescriptor.indexOf(')')
    require(end >= 0) { "method descriptor missing ')': $methodDescriptor" }
    val params = ArrayList<String>(4)
    var i = 1
    var slots = 0
    while (i < end) {
      val (next, paramEnd) = readOneTypeDescriptor(methodDescriptor, i)
      params += next
      slots += if (next == "J" || next == "D") 2 else 1
      i = paramEnd
    }
    Parsed(java.util.Collections.unmodifiableList(params), methodDescriptor.substring(end + 1), slots)
  }

  /** One type descriptor per parameter in declaration order (`I`, `Ljava/lang/String;`, `[I`, …). */
  fun parseParameterDescriptors(methodDescriptor: String): List<String> = parsed(methodDescriptor).params

  /** The return type descriptor; `V` for void. */
  fun returnDescriptor(methodDescriptor: String): String = parsed(methodDescriptor).returnDesc

  /** Operand-stack slots the parameters take (two for long and double, one otherwise). */
  fun parameterSlotCount(methodDescriptor: String): Int = parsed(methodDescriptor).paramSlotCount

  /** True if the descriptor is a wide (long or double) type. */
  fun isWide(typeDescriptor: String): Boolean = typeDescriptor == "J" || typeDescriptor == "D"

  /** True if the type descriptor encodes a reference (object or array), not a primitive. */
  fun isReference(typeDescriptor: String): Boolean =
    typeDescriptor.startsWith("L") || typeDescriptor.startsWith("[")

  /**
   * Reads one type descriptor starting at [start] and returns it with the next index. Handles
   * primitives, `Lqualified/name;` and any number of `[` array prefixes.
   */
  private fun readOneTypeDescriptor(s: String, start: Int): Pair<String, Int> {
    var i = start
    while (s[i] == '[') i++ // array prefix
    return when (val c = s[i]) {
      'B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z' -> s.substring(start, i + 1) to (i + 1)
      'L' -> {
        val semi = s.indexOf(';', i)
        require(semi >= 0) { "malformed object descriptor in $s at $start" }
        s.substring(start, semi + 1) to (semi + 1)
      }
      else -> error("unexpected descriptor char '$c' in $s at $i")
    }
  }
}
