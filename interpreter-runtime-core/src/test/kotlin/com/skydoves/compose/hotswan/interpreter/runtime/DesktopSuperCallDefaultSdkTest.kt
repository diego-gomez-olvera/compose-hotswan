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
 * **`super.foo()` on the desktop JVM, under the production default `sdkInt`.**
 *
 * [ReflectionArtBridge]'s non-`<init>` INVOKESPECIAL path (`super.foo()` into a native supertype)
 * is gated on the Android API level. On the host/desktop JVM [ArtBridgePlatform.sdkInt] is `0`
 * (there is no `android.os.Build` to read reflectively) and `DesktopBootstrap` constructs the bridge
 * with exactly that default. A plain `sdkInt < ArtBridgePlatform.TIRAMISU_SDK` gate would therefore
 * always fire on Compose Desktop and fail every `super.foo()` with `IllegalAccessError: … needs
 * MethodHandles.privateLookupIn, which is API 33+`, even though HotSpot has had `privateLookupIn`
 * since Java 9. Tests that inject `sdkInt = 34` ([PrivateMethodInvokespecialOnSubclassReceiverTest])
 * cannot see this, so these tests deliberately use the **production default** (no `sdkInt`
 * argument), the only configuration a desktop app ever runs with.
 *
 * The gate is `1 until TIRAMISU_SDK` (a real device below API 33), matching the sibling
 * [ArtBridgePlatform.spreaderApiSafe] carve-out ("`sdkInt == 0` = host; desktop HotSpot is always
 * correct"). Below API 33 a missing route must still fail loud, pinned below.
 */
class DesktopSuperCallDefaultSdkTest {

  open class Base {
    /** Overridden in [Sub]; a virtual `MethodHandle` would re-dispatch here and recurse. */
    open fun greet(): String = "base-greet:" + this.javaClass.simpleName

    // `private`: only `Base` itself may issue the INVOKESPECIAL; exercises the declaring-class
    // `findSpecial` retry (see PrivateMethodInvokespecialOnSubclassReceiverTest) at sdkInt 0.
    @Suppress("unused")
    private fun secret(): String = "base-secret:" + this.javaClass.simpleName
  }

  class Sub : Base() {
    override fun greet(): String = "sub-greet:override"
  }

  private val owner = Base::class.java.name.replace('.', '/')

  @Test
  fun `a super-call resolves on the production default sdkInt (desktop host JVM reports 0)`() {
    // Precondition: this test is only meaningful while the host reports 0 (no android.os.Build).
    assertEquals("host JVM must report sdkInt 0 for this test to cover the desktop path", 0, ArtBridgePlatform.sdkInt)

    // No sdkInt argument: exactly what DesktopBootstrap.buildAndPublishDesktopBaseline() builds.
    val bridge: ArtBridge = ReflectionArtBridge(javaClass.classLoader!!)

    val result = bridge.invoke(
      Opcodes.INVOKESPECIAL,
      owner,
      "greet",
      "()Ljava/lang/String;",
      Sub(), // receiver overrides greet(); the handle must still run Base's body.
      arrayOf<Any?>(),
    )

    // Without the host carve-out this throws
    // IllegalAccessError("… needs MethodHandles.privateLookupIn, which is API 33+ …").
    // "base-greet:Sub" also proves a true `invokespecial` (a virtual handle would answer
    // "sub-greet:override" and, for a rewritten override, recurse forever).
    assertEquals("base-greet:Sub", result)
  }

  @Test
  fun `the private-superclass-method retry also works on the production default sdkInt`() {
    val bridge: ArtBridge = ReflectionArtBridge(javaClass.classLoader!!)

    val result = bridge.invoke(
      Opcodes.INVOKESPECIAL,
      owner,
      "secret",
      "()Ljava/lang/String;",
      Sub(),
      arrayOf<Any?>(),
    )

    assertEquals("base-secret:Sub", result)
  }

  @Test
  fun `below API 33 with NO trusted-Lookup route the failure is loud and names both routes`() {
    // The host JDK cannot build a trusted Lookup at all (JDK 14+ replaced `Lookup(Class,int)` with
    // the 3-arg form), so a plain "fails below API 33" assertion here would measure the JDK, not
    // HotSwan; on a real pre-33 device the pre-33 route succeeds. What this pins is the failure
    // shape when no route is available: loud, typed, and naming both routes it tried.
    val bridge: ArtBridge =
      ReflectionArtBridge(javaClass.classLoader!!, sdkInt = 32, trustedLookupIn = { null })

    val ex = runCatching {
      bridge.invoke(
        Opcodes.INVOKESPECIAL,
        owner,
        "greet",
        "()Ljava/lang/String;",
        Sub(),
        arrayOf<Any?>(),
      )
    }.exceptionOrNull()

    assertTrue("with no route available this must fail loud, got: $ex", ex is IllegalAccessError)
    assertTrue(
      "the message must name the privateLookupIn floor, got: ${ex?.message}",
      ex?.message?.contains("privateLookupIn") == true,
    )
    assertTrue(
      "the message must ALSO name the pre-33 route it tried, got: ${ex?.message}",
      ex?.message?.contains("Lookup(Class,int)") == true,
    )
  }

  @Test
  fun `below API 33 the trusted-Lookup route IS consulted and its handle is used`() {
    // The wiring test the host can run: hand `privateAccessLookupIn` a working route-2 and assert
    // that at sdkInt 32 (where `privateLookupIn` is refused) the super-call resolves anyway, to
    // the base body. On a device that route is the `Lookup(Class,int)` constructor; here it is
    // `privateLookupIn` itself, which produces an equivalent private-access Lookup. What is under
    // test is that the bridge consults the route below API 33 and honours its result.
    var asked: Class<*>? = null
    val bridge: ArtBridge = ReflectionArtBridge(
      javaClass.classLoader!!,
      sdkInt = 32,
      trustedLookupIn = { target ->
        asked = target
        java.lang.invoke.MethodHandles.privateLookupIn(target, java.lang.invoke.MethodHandles.lookup())
      },
    )

    val result = bridge.invoke(
      Opcodes.INVOKESPECIAL,
      owner,
      "greet",
      "()Ljava/lang/String;",
      Sub(),
      arrayOf<Any?>(),
    )

    assertEquals("base-greet:Sub", result)
    assertEquals("the route must be asked for the invokespecial current class", Sub::class.java, asked)
  }

  @Test
  fun `at API 33+ the supported API is used and the pre-33 route is never consulted`() {
    var consulted = false
    val bridge: ArtBridge = ReflectionArtBridge(
      javaClass.classLoader!!,
      sdkInt = 34,
      trustedLookupIn = {
        consulted = true
        null
      },
    )

    assertEquals(
      "base-greet:Sub",
      bridge.invoke(Opcodes.INVOKESPECIAL, owner, "greet", "()Ljava/lang/String;", Sub(), arrayOf<Any?>()),
    )
    assertTrue("route 2 must not be reached when privateLookupIn works", !consulted)
  }
}
