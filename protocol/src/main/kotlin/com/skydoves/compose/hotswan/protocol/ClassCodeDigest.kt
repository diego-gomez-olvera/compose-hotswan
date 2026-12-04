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
package com.skydoves.compose.hotswan.protocol

import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.security.MessageDigest

/**
 * A digest of what a class executes, independent of where its lines sit.
 *
 * SHA-256 of the class as ASM writes it back without debug information: no line numbers, local variable tables, source
 * file, SMAP or method parameter names (`ClassReader.SKIP_DEBUG`), no stack map frames, and without the two Kotlin
 * annotations that carry line numbers in the class itself, `kotlin.jvm.internal.SourceDebugExtension` (the SMAP again)
 * and `kotlin.coroutines.jvm.internal.DebugMetadata` (a coroutine's lines). Two builds of a class that differ only in
 * line positions give the same digest; a change to a declaration, an instruction, a constant or any other annotation
 * gives a different one.
 *
 * Used for classes the install-time DEX defines and the runtime cannot shadow (an enum, for example), whose bytes change
 * whenever lines are added above them in their file: the build writes this digest into the APK's install digest index
 * and the runtime compares a pushed class against it. Both sides must run this one implementation to agree.
 */
public object ClassCodeDigest {

  private val LINE_BEARING_ANNOTATIONS = setOf(
    "Lkotlin/jvm/internal/SourceDebugExtension;",
    "Lkotlin/coroutines/jvm/internal/DebugMetadata;",
  )

  /** The digest of [bytes] as lowercase hex, or null when ASM cannot read them. */
  public fun of(bytes: ByteArray): String? = runCatching {
    // Not `ClassWriter(reader, …)`: that copies unchanged methods verbatim, debug attributes included.
    val writer = ClassWriter(0)
    val withoutLineAnnotations = object : ClassVisitor(Opcodes.ASM9, writer) {
      override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? =
        if (descriptor in LINE_BEARING_ANNOTATIONS) null else super.visitAnnotation(descriptor, visible)
    }
    ClassReader(bytes).accept(withoutLineAnnotations, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    MessageDigest.getInstance("SHA-256").digest(writer.toByteArray()).joinToString("") { "%02x".format(it) }
  }.getOrNull()
}
