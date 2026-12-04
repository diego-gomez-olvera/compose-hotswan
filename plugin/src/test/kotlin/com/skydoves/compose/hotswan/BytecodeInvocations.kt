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
package com.skydoves.compose.hotswan

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * The method calls compiled into plugin classes, read from the class files on the test classpath, for
 * wiring tests that a pure-function test cannot see (a call site that is deleted still compiles).
 */
internal object BytecodeInvocations {

  const val PKG = "com/skydoves/compose/hotswan"

  /**
   * The calls (`owner.name`) inside [method] of [simpleClassName] or, when the outer class has none, the
   * first nested class that does. Fails when no such method has a call.
   */
  fun invocationsIn(simpleClassName: String, method: String): List<String> {
    val units = classBytesOf(simpleClassName)
    for ((_, bytes) in units) {
      val calls = callsByMethod(bytes)[method].orEmpty()
      if (calls.isNotEmpty()) return calls
    }
    throw AssertionError(
      "no method named `$method` with any call in $simpleClassName or its nested classes " +
        "(${units.map { it.first }}): wrong name, or the body moved",
    )
  }

  /** Every method of [simpleClassName] and its nested classes that calls [target] (`owner.name`). */
  fun callersOf(simpleClassName: String, target: String): List<String> =
    classBytesOf(simpleClassName).flatMap { (unit, bytes) ->
      callsByMethod(bytes).filterValues { target in it }.keys.map { "$unit#$it" }
    }

  private fun classBytesOf(simpleClassName: String): List<Pair<String, ByteArray>> {
    val resource = "$PKG/$simpleClassName.class"
    val url = requireNotNull(javaClass.classLoader.getResource(resource)) {
      "$resource is not on the test classpath"
    }
    val prefix = "$PKG/$simpleClassName"
    val out = when (url.protocol) {
      "jar" -> {
        val spec = url.toString().removePrefix("jar:")
        val bang = spec.lastIndexOf("!/")
        check(bang > 0) { "unexpected jar URL $url" }
        val archive = java.io.File(java.net.URI(spec.substring(0, bang)))
        java.util.zip.ZipFile(archive).use { jar ->
          jar.entries().asSequence()
            .filter { e ->
              !e.isDirectory && e.name.endsWith(".class") &&
                (e.name == "$prefix.class" || e.name.startsWith("$prefix$"))
            }
            .sortedBy { it.name }
            .map { e -> e.name to jar.getInputStream(e).use { it.readBytes() } }
            .toList()
        }
      }
      "file" -> {
        val own = java.io.File(url.toURI())
        val nested = own.parentFile
          .listFiles { f -> f.name.startsWith("$simpleClassName$") && f.name.endsWith(".class") }
          ?.sortedBy { it.name }
          .orEmpty()
        (listOf(own) + nested).map { it.name to it.readBytes() }
      }
      else -> error("unsupported classpath URL $url")
    }
    check(out.isNotEmpty()) { "no class bytes for $simpleClassName" }
    val ownEntry = "$prefix.class"
    return out.sortedBy { if (it.first.endsWith(ownEntry)) "" else it.first }
  }

  private fun callsByMethod(bytes: ByteArray): Map<String, List<String>> {
    val seen = LinkedHashMap<String, MutableList<String>>()
    ClassReader(bytes).accept(
      object : ClassVisitor(Opcodes.ASM9) {
        override fun visitMethod(
          access: Int,
          name: String,
          descriptor: String,
          signature: String?,
          exceptions: Array<out String>?,
        ): MethodVisitor {
          val calls = seen.getOrPut(name) { mutableListOf() }
          return object : MethodVisitor(Opcodes.ASM9) {
            override fun visitMethodInsn(
              opcode: Int,
              owner: String,
              name2: String,
              descriptor2: String,
              isInterface: Boolean,
            ) {
              calls += "$owner.$name2"
            }
          }
        }
      },
      ClassReader.SKIP_FRAMES or ClassReader.SKIP_DEBUG,
    )
    return seen
  }
}
