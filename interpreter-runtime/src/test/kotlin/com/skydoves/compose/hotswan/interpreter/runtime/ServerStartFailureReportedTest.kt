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

import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.util.jar.JarFile

/**
 * The wiring lock for the server-start failure report.
 *
 * `ServerStartFailureAdvisoryTest` (in `:interpreter-runtime-core`) pins what the message says. It cannot
 * see whether anything actually says it. The one place a user can learn "hot reload is off for this run"
 * must not blame port exhaustion, the one cause that can never reach it (`HotSwanV2Server.start()` catches
 * every `BindException` itself and retries in the background).
 *
 * `HotSwanRoot.dispatcherForApplication` is the only production caller of `HotSwanV2Server.start()` on
 * Android, and its `catch` cannot be driven from a host-JVM unit test: it needs a live `Application`, and
 * the failure it reports needs an OS that refuses `socket(2)`. So the contract is pinned where it is
 * observable, in the compiled class:
 *
 *  1. the catch delegates to [ServerStartFailureAdvisory], and
 *  2. the misattributing port-range string is absent from the class entirely.
 *
 * Deleting the call would leave every other test in the repo green.
 */
class ServerStartFailureReportedTest {

  private companion object {
    const val ADVISORY_OWNER = "com/skydoves/compose/hotswan/interpreter/runtime/ServerStartFailureAdvisory"
    const val ADVISORY_METHOD = "describe"

    /** Fragments of the misattributing message. Neither may appear anywhere in the class. */
    val RETIRED_TEXT = listOf("8601..8620", "HotSwanV2Server start failed")

    const val PACKAGE_PATH = "com/skydoves/compose/hotswan/interpreter/runtime"
  }

  /**
   * Every compiled class of the `HotSwanRoot` object, its synthetic lambda bodies included: the
   * `computeIfAbsent { … }` block that holds the catch is compiled either into `HotSwanRoot` itself (indy
   * lambdas) or into a `HotSwanRoot$…` sibling, and the lock must not depend on which.
   *
   * Handles both shapes AGP produces: a plain output directory, and the `bundleLibRuntimeToJar<Variant>` jar
   * an Android library unit test actually runs against. There is deliberately no `Assume` here: a lock that
   * skipped itself when no classes were found would be a green build that verified nothing, so if the main
   * class cannot be read, that is a failure.
   */
  private fun hotSwanRootClasses(): Map<String, ByteArray> {
    val out = LinkedHashMap<String, ByteArray>()
    val loader = javaClass.classLoader!!
    val mainEntry = "$PACKAGE_PATH/HotSwanRoot.class"
    loader.getResourceAsStream(mainEntry)?.use { out[mainEntry] = it.readBytes() }

    val location = HotSwanRoot::class.java.protectionDomain?.codeSource?.location
    val source = location?.let { runCatching { File(it.toURI()) }.getOrNull() }
    when {
      source == null -> Unit
      source.isDirectory -> File(source, PACKAGE_PATH)
        .listFiles { f -> f.name.startsWith("HotSwanRoot") && f.name.endsWith(".class") }
        ?.forEach { out["$PACKAGE_PATH/${it.name}"] = it.readBytes() }
      source.isFile -> JarFile(source).use { jar ->
        jar.entries().asSequence()
          .filter { it.name.startsWith("$PACKAGE_PATH/HotSwanRoot") && it.name.endsWith(".class") }
          .forEach { entry -> jar.getInputStream(entry).use { out[entry.name] = it.readBytes() } }
      }
    }
    return out
  }

  private class Scan : ClassVisitor(Opcodes.ASM9) {
    var callsAdvisory = false
    val constants = mutableListOf<String>()

    override fun visitMethod(
      access: Int,
      name: String?,
      descriptor: String?,
      signature: String?,
      exceptions: Array<out String>?,
    ): MethodVisitor = object : MethodVisitor(Opcodes.ASM9) {
      override fun visitMethodInsn(
        opcode: Int,
        owner: String?,
        methodName: String?,
        descriptor: String?,
        isInterface: Boolean,
      ) {
        if (owner == ADVISORY_OWNER && methodName == ADVISORY_METHOD) callsAdvisory = true
      }

      override fun visitLdcInsn(value: Any?) {
        if (value is String) constants += value
      }
    }
  }

  @Test fun `the server-start catch reports through the advisory, and the old message is gone`() {
    val classes = hotSwanRootClasses()
    org.junit.Assert.assertTrue(
      "HotSwanRoot.class must be readable from the unit-test classpath — a lock that cannot find " +
        "its subject is a green that proves nothing",
      classes.keys.any { it.endsWith("/HotSwanRoot.class") },
    )

    var callsAdvisory = false
    val constants = mutableListOf<String>()
    for ((_, bytes) in classes) {
      val scan = Scan()
      ClassReader(bytes).accept(scan, ClassReader.SKIP_FRAMES)
      callsAdvisory = callsAdvisory || scan.callsAdvisory
      constants += scan.constants
    }

    org.junit.Assert.assertTrue(
      "HotSwanRoot must route a failed HotSwanV2Server.start() through " +
        "ServerStartFailureAdvisory.describe — without it the push path goes inert with nothing " +
        "in the log that names the cause or the cost (scanned ${classes.size} class files)",
      callsAdvisory,
    )
    for (retired in RETIRED_TEXT) {
      val offender = constants.firstOrNull { it.contains(retired) }
      org.junit.Assert.assertNull(
        "the retired message blamed port exhaustion, which start() handles itself and can never " +
          "throw here; it must not come back (found \"$offender\")",
        offender,
      )
    }
  }
}
