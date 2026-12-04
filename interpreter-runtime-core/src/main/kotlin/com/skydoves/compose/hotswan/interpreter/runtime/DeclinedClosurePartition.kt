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

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Opcodes

/**
 * Makes a decline atomic: the lambda classes nested in a refused method are refused with it.
 *
 * `ClassTable` refuses a `@Composable` whose slot walk cannot be proven compatible with the installed
 * build and keeps the installed body. That decision is per method, but a push is per class, so the
 * lambda classes compiled from the same body (`Owner$method$1`, nested `…$1$1`, the `$$inlined$…`
 * shells of inline DSLs like `items {}`) would otherwise be installed anyway. The retained body and
 * its children would then come from different compilations, and a child can dereference state only
 * the new parent creates and crash.
 *
 * Given the batch and a way to ask which of a class's methods would be declined, this returns the
 * batch minus every class a declined method owns. Pure and injectable, so both directions (the
 * nested class is withheld; an unrelated lambda is not) are unit-tested.
 *
 * Ownership comes from the `EnclosingMethod` attribute, followed transitively, not from class names:
 * Kotlin uses several naming schemes, and erring either way recreates the mismatch. The attribute
 * is what the compiler recorded, includes the descriptor, and survives every naming scheme:
 *  - `AppKt$RouteTimeline$1$1` names `AppKt.RouteTimeline:(…Composer;II)V`;
 *  - `AppKt$RouteTimeline$1$1$2` names its parent lambda `AppKt$RouteTimeline$1$1.invokeSuspend`,
 *    which is why resolution is a closure rather than a single lookup;
 *  - `AppKt$RouteListPanel$lambda$0$0$$inlined$items$default$3`, an inline-DSL shell whose
 *    `SourceFile` is `LazyDsl.kt`, still names `AppKt.RouteListPanel:(…)V`;
 *  - `AppKt$WhenMappings` and `ComposableSingletons$AppKt` have no `EnclosingMethod` and are never
 *    attributed: a `when` mapping table is file-scoped, and a `ComposableSingletons` lambda captures
 *    nothing and is shared across call sites.
 *
 * Not withheld: a sibling method's lambdas, the other overload of the same source name (different
 * descriptor), file-scoped helpers, and anything whose owner is not in this push.
 */
internal object DeclinedClosurePartition {

  /**
   * @property cleanClasses the subset of the input (request order kept) that is safe to register.
   * @property withheldClasses internal names not registered because a declined method owns them, in
   *   request order. The caller must roll them back to the installed build
   *   ([ClassTable.revertToBaseline]) and report them to the host, so the pusher does not record
   *   them as delivered.
   */
  data class Result(
    val cleanClasses: Map<String, ByteArray>,
    val withheldClasses: List<String>,
  )

  /**
   * The `EnclosingMethod` attribute of a class: the class it was declared in and, when it was declared
   * inside a method (not, say, a field initializer), that method's `name + desc`.
   */
  data class Enclosing(val ownerClass: String, val methodKey: String?)

  /**
   * Reads `EnclosingMethod` without building a `ClassNode` (code and debug info skipped), cheap enough
   * for every class in the batch. `null` when the class is not declared inside another class's body.
   */
  fun enclosingOf(classBytes: ByteArray): Enclosing? {
    var found: Enclosing? = null
    val visitor = object : ClassVisitor(Opcodes.ASM9) {
      override fun visitOuterClass(owner: String?, name: String?, descriptor: String?) {
        if (owner != null) {
          found = Enclosing(owner, if (name != null && descriptor != null) name + descriptor else null)
        }
      }
    }
    return runCatching {
      ClassReader(classBytes).accept(
        visitor,
        ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
      )
      found
    }.getOrNull()
  }

  /**
   * Partitions [decodedClasses] (internal name to bytes).
   *
   * [declinedMethodsOf] returns which of a class's methods the table would refuse, as `name + desc`
   * ([ClassTable.previewDeclinedMethods]). It is only asked about classes some other class in the
   * batch names as its enclosing owner, so a batch without nesting costs one attribute read per class.
   *
   * A class is withheld if, following `EnclosingMethod` upwards, it is declared inside a declined
   * method, directly or inside a withheld class. The fixpoint loop is bounded by the batch size.
   */
  fun partition(
    decodedClasses: Map<String, ByteArray>,
    declinedMethodsOf: (internalName: String, bytes: ByteArray) -> Set<String>,
  ): Result {
    val enclosing = LinkedHashMap<String, Enclosing>()
    for ((internalName, bytes) in decodedClasses) {
      val enc = enclosingOf(bytes) ?: continue
      // An owner outside this push cannot have been declined by this push.
      if (enc.ownerClass !in decodedClasses) continue
      enclosing[internalName] = enc
    }
    if (enclosing.isEmpty()) return Result(decodedClasses, emptyList())

    // Only classes that something else in the batch points at can host a relevant decline.
    val declined = HashMap<String, Set<String>>()
    for (owner in enclosing.values.mapTo(LinkedHashSet()) { it.ownerClass }) {
      val bytes = decodedClasses[owner] ?: continue
      declined[owner] = declinedMethodsOf(owner, bytes)
    }
    if (declined.values.all { it.isEmpty() }) return Result(decodedClasses, emptyList())

    val withheld = LinkedHashSet<String>()
    var grew = true
    while (grew) {
      grew = false
      for ((child, enc) in enclosing) {
        if (child in withheld) continue
        val ownedByDeclined = enc.methodKey != null && declined[enc.ownerClass]?.contains(enc.methodKey) == true
        if (ownedByDeclined || enc.ownerClass in withheld) {
          withheld += child
          grew = true
        }
      }
    }
    if (withheld.isEmpty()) return Result(decodedClasses, emptyList())
    return Result(
      decodedClasses.filterKeys { it !in withheld },
      decodedClasses.keys.filter { it in withheld },
    )
  }
}
