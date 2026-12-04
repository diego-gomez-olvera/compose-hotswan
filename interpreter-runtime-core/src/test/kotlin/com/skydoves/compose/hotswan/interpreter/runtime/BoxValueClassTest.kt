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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

@JvmInline value class PrivateKb private constructor(private val value: Int) {
  companion object { fun of(value: Int): PrivateKb = PrivateKb(value) }
}

@JvmInline value class PrivateName private constructor(private val raw: String) {
  companion object { fun of(raw: String): PrivateName = PrivateName(raw) }
}

@JvmInline value class PrivateWrap private constructor(private val inner: PrivateKb) {
  companion object { fun of(value: Int): PrivateWrap = PrivateWrap(PrivateKb.of(value)) }
}

@JvmInline value class PrivateOpt private constructor(private val raw: String?) {
  companion object { fun of(raw: String?): PrivateOpt = PrivateOpt(raw) }
}

/**
 * The box a dispatch stub asks for when it cannot construct the value class itself (#35): the interpreter
 * returns the underlying value, and only the class's public `box-impl` can wrap it.
 */
class BoxValueClassTest {

  @Test fun `the underlying value comes back as the value class, nested ones included`() {
    assertEquals(PrivateKb.of(3), Interpreter.boxValueClass(3, PrivateKb::class))
    assertEquals(PrivateName.of("a"), Interpreter.boxValueClass("a", PrivateName::class))
    assertEquals(PrivateWrap.of(5), Interpreter.boxValueClass(5, PrivateWrap::class))
  }

  @Test fun `null is a value of a class over a nullable reference`() {
    assertEquals(PrivateOpt.of(null), Interpreter.boxValueClass(null, PrivateOpt::class))
    assertEquals(PrivateOpt.of("x"), Interpreter.boxValueClass("x", PrivateOpt::class))
  }

  @Test fun `null and an already boxed value pass through`() {
    assertNull(Interpreter.boxValueClass(null, PrivateKb::class))
    val boxed: Any = PrivateKb.of(4)
    assertSame(boxed, Interpreter.boxValueClass(boxed, PrivateKb::class))
  }
}
