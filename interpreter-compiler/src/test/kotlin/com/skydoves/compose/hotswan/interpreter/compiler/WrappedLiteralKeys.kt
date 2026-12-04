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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File

/**
 * The keys a compiled artifact will actually resolve at runtime, read out of its bytecode.
 *
 * Not the manifest, deliberately. The manifest is what the pass says it wrapped; this is the `ldc` that the
 * device's `Interpreter.literalXxx` call will really be handed. When a test needs to prove that an
 * IDE-computed key would land, only this side counts: a key that matches the manifest but not the bytecode
 * is the phantom that makes a device answer `patched:1` over an unchanged screen.
 */
internal object WrappedLiteralKeys {

  private const val INTERPRETER_INTERNAL_NAME = "interpreter/runtime/Interpreter"

  /** Every wrapped literal of [fileName] found under [classesDir], as `source offset → getter name`. */
  fun offsetsIn(classesDir: File, fileName: String): Map<Int, String> {
    val out = HashMap<Int, String>()
    val prefix = "$fileName:"
    classesDir.walkTopDown().filter { it.isFile && it.extension == "class" }.forEach { f ->
      ClassReader(f.readBytes()).accept(
        object : ClassVisitor(Opcodes.ASM9) {
          override fun visitMethod(
            access: Int,
            name: String,
            descriptor: String,
            signature: String?,
            exceptions: Array<out String>?,
          ): MethodVisitor = object : MethodVisitor(Opcodes.ASM9) {
            private var previousString: String? = null
            private var lastString: String? = null

            override fun visitLdcInsn(value: Any?) {
              if (value is String) {
                previousString = lastString
                lastString = value
              }
            }

            override fun visitMethodInsn(
              opcode: Int,
              owner: String,
              methodName: String,
              methodDescriptor: String,
              isInterface: Boolean,
            ) {
              if (owner.endsWith(INTERPRETER_INTERNAL_NAME) && methodName.startsWith("literal")) {
                // `literalString(key, default)` pushes the default last, so the key is the one before.
                val key = if (methodName == "literalString") previousString else lastString
                if (key != null && key.startsWith(prefix)) {
                  key.removePrefix(prefix).toIntOrNull()?.let { out[it] = methodName }
                }
              }
            }
          }
        },
        0,
      )
    }
    return out
  }
}
