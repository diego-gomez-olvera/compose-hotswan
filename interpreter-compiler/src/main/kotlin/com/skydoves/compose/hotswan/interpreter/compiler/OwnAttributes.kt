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

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid

/**
 * Makes every element of this copied subtree the owner of its own backend attributes, and returns it.
 *
 * `deepCopyWithSymbols` keeps each copy's `attributeOwnerId` on the original, and attributes declared
 * with `followAttributeOwner` (the JVM backend's local class name, `isEnclosedInConstructor`, a
 * continuation's spilled-variable counts) are stored on that owner, so the copy and the original share
 * them. That is the point for an inlined body; it is wrong for a property initializer copied into a
 * `hotswanInit` helper or onto a sibling field, which is an independent declaration in another class.
 * Shared, the copies' nested suspend-lambda classes collided (#31: three `invoke`s in one
 * class, "Inherited platform declarations clash") and the original initializer's suspend lambda was not
 * popped out (#28, "class in initializer should have been moved out by LocalDeclarationPopupLowering").
 * With its own attributes, each copy compiles; which backend attribute each crash read is not isolated.
 */
internal fun <T : IrElement> T.ownAttributes(localClasses: Boolean = false): T {
  acceptVoid(
    object : IrVisitorVoid() {
      override fun visitElement(element: IrElement) {
        // By default a local class keeps sharing, on purpose: the copy then compiles to the original's class
        // name, so the helper constructs the class already in the installed APK (see
        // `CtorHelperLocalClassTest`). [localClasses] is for a copy that must name its own (the compiled twin,
        // `ClassSplitter.compiledTwinOf`), or it shares one name with the sibling's copy and one overwrites
        // the other.
        if (element is IrClass && !localClasses) return
        element.attributeOwnerId = element
        element.acceptChildrenVoid(this)
      }
    },
  )
  return this
}
