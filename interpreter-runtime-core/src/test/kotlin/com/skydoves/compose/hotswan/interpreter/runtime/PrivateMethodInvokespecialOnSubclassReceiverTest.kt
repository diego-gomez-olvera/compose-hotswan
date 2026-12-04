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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.Opcodes

/**
 * INVOKESPECIAL of a `private` method whose instruction lives in a superclass method but runs on a
 * subclass instance. Repro shape: an abstract base declares a `private val instance` and reads it
 * inside its own `getPreferences()` (→ `invokespecial Base.getInstance()`), and a concrete subclass
 * is the receiver. Passing the receiver's runtime class as the `findSpecial` specialCaller fails: a
 * subclass has no private access to a superclass's private member, so ART throws
 * `IllegalAccessError: … not accessible via findSpecial` and the app crashes.
 *
 * The JVMS "current class" for that `invokespecial` is the method's own declaring class, so
 * [ReflectionArtBridge] re-resolves with the declaring class as the specialCaller (a private member
 * is always reachable from its own class); the handle's leading param widens to the declaring type,
 * so the real subclass receiver still binds.
 */
class PrivateMethodInvokespecialOnSubclassReceiverTest {

  open class Base {
    // `private`: the Kotlin compiler emits an INVOKESPECIAL at the use site; only `Base` itself
    // may issue it. Returns the receiver's runtime class name to also prove the subclass instance
    // (not a fresh `Base`) is what binds.
    @Suppress("unused")
    private fun secret(): String = "base-secret:" + this.javaClass.simpleName
  }

  class Sub : Base()

  private val owner = Base::class.java.name.replace('.', '/')

  @Test
  fun `private superclass method binds via the declaring class on a subclass receiver`() {
    // sdkInt = 34 bypasses the API-33 ART gate so the real JDK `MethodHandles.privateLookupIn` /
    // `findSpecial` logic runs in the JVM unit test (the android stub reports SDK_INT = 0).
    val bridge: ArtBridge = ReflectionArtBridge(javaClass.classLoader!!, sdkInt = 34)

    val result = bridge.invoke(
      Opcodes.INVOKESPECIAL,
      owner,
      "secret",
      "()Ljava/lang/String;",
      Sub(), // receiver is the subclass: no private access to Base.secret()
      arrayOf<Any?>(),
    )

    assertEquals("base-secret:Sub", result)
  }

  @Test
  fun `same call on a base receiver still works (no regression to the common path)`() {
    // sdkInt = 34 bypasses the API-33 ART gate so the real JDK `MethodHandles.privateLookupIn` /
    // `findSpecial` logic runs in the JVM unit test (the android stub reports SDK_INT = 0).
    val bridge: ArtBridge = ReflectionArtBridge(javaClass.classLoader!!, sdkInt = 34)

    val result = bridge.invoke(
      Opcodes.INVOKESPECIAL,
      owner,
      "secret",
      "()Ljava/lang/String;",
      Base(),
      arrayOf<Any?>(),
    )

    assertEquals("base-secret:Base", result)
  }

  @Test
  fun `a genuinely missing method still loud-fails`() {
    // sdkInt = 34 bypasses the API-33 ART gate so the real JDK `MethodHandles.privateLookupIn` /
    // `findSpecial` logic runs in the JVM unit test (the android stub reports SDK_INT = 0).
    val bridge: ArtBridge = ReflectionArtBridge(javaClass.classLoader!!, sdkInt = 34)

    val ex = runCatching {
      bridge.invoke(
        Opcodes.INVOKESPECIAL,
        owner,
        "doesNotExistAnywhere",
        "()Ljava/lang/String;",
        Sub(),
        arrayOf<Any?>(),
      )
    }.exceptionOrNull()

    assertTrue("expected a loud failure for a missing method, got: $ex", ex != null)
  }
}
