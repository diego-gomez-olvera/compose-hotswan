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

import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TryCatchBlockNode

/**
 * Resolves the exception handler for a thrown exception (JVMS 6.5 athrow, 3.12): walks
 * `MethodNode.tryCatchBlocks` in order and returns the first handler whose `[start, end)` range
 * contains the throw site and whose catch type is assignable from the exception's class.
 * `catchType == null` encodes a `finally` block, which catches everything.
 *
 * Assignability is checked with `Class.forName` for ART-resident catch types, and through the
 * class table's superclass chain for interpreter-resident ones.
 */
internal object ExceptionTable {

  /**
   * The [TryCatchBlockNode] that catches [thrown] at [throwSite] in [method], or null when none
   * applies and the exception propagates to the caller.
   */
  fun findHandler(
    method: MethodNode,
    throwSite: AbstractInsnNode,
    thrown: Throwable,
    classTable: ClassTable,
  ): TryCatchBlockNode? {
    // An interpreter failure is not a user-program exception. The dispatch loop catches every
    // Throwable, so without this check HotSwan's own invariant failures ("unsupported opcode", "not
    // in methodTable") would be matched against the interpreted method's handlers, and broad ones at
    // that (`catch (e: Exception)`, `runCatching {}`, any `try/finally` or `use {}`). The user's
    // catch block would then run on a frame the interpreter abandoned mid-method, producing a wrong
    // screen with no signal, since the reload backstop only sees throwables that escape composition.
    //
    // Refusing [InterpreterInternalError] lets it propagate to the reload backstop, which turns it
    // into a clean RestartRequired naming the cause. User-program throwables on the same path (an NPE
    // from ATHROW null, `ArithmeticException` from IDIV, an ART exception) still match normally.
    if (thrown is InterpreterInternalError) return null
    val handlers = method.tryCatchBlocks ?: return null
    if (handlers.isEmpty()) return null

    val instructions = method.instructions ?: return null
    val throwSitePc = instructions.indexOf(throwSite)
    if (throwSitePc < 0) return null

    for (handler in handlers) {
      val startPc = instructions.indexOf(handler.start)
      val endPc = instructions.indexOf(handler.end)
      // JVMS 3.12: the handler covers [start, end); end is exclusive.
      if (throwSitePc < startPc || throwSitePc >= endPc) continue
      if (handlerMatches(handler.type, thrown, classTable)) {
        return handler
      }
    }
    return null
  }

  private fun handlerMatches(
    catchTypeInternalName: String?,
    thrown: Throwable,
    classTable: ClassTable,
  ): Boolean {
    // null means `finally`: catches everything, including Error and Throwable.
    if (catchTypeInternalName == null) return true

    // Fast path: exact class name match against the thrown's runtime class.
    val thrownInternalName = thrown.javaClass.name.replace('.', '/')
    if (thrownInternalName == catchTypeInternalName) return true

    // ART-resident catch type: ask the host JVM whether it is a supertype of the thrown class.
    return try {
      val catchClass = Class.forName(catchTypeInternalName.replace('/', '.'))
      catchClass.isInstance(thrown)
    } catch (_: ClassNotFoundException) {
      // Not an ART class: it may be interpreter-resident, so walk the class table's superclass chain.
      classTable.isInterpreterResident(catchTypeInternalName) &&
        isInterpretedSupertype(catchTypeInternalName, thrownInternalName, classTable)
    }
  }

  /**
   * Whether [candidateSuper] is a transitive superclass of [target] in the interpreter class table.
   * Both are JVM internal names.
   */
  private fun isInterpretedSupertype(
    candidateSuper: String,
    target: String,
    classTable: ClassTable,
  ): Boolean {
    var cursor: String? = target
    while (cursor != null) {
      if (cursor == candidateSuper) return true
      val cls = classTable.findInterpretedClass(cursor) ?: return false
      cursor = cls.superName
    }
    return false
  }
}

/**
 * A failure of the interpreter, not of the interpreted program: an unsupported opcode, a method
 * missing from a method table, an unimplemented instruction, a broken descriptor.
 *
 * Lets [ExceptionTable.findHandler] keep HotSwan's own failures out of the user's catch blocks (see
 * the comment there). Raise it via `StackInterpreter.internalError(...)` rather than
 * `kotlin.error(...)` wherever the throw can cross an interpreted frame.
 *
 * Extends [IllegalStateException], like `kotlin.error`, so everything outside handler matching (log
 * lines, `message`, a host-side `catch (e: IllegalStateException)`) behaves the same.
 */
internal class InterpreterInternalError(message: String) : IllegalStateException(message)
