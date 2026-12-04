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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

/**
 * Baseline file names stay within a file system's 255-byte limit (#34). Names up to
 * [BaselineFileName.MAX_BYTES] keep their plain form; longer ones, including some between 201 and 251 bytes that
 * used to fit, are shortened. Every reader comes from the same build, and nothing keys on the file name.
 */
class BaselineFileNameTest {

  /**
   * The reported class: a cross-module inline function regenerated inside an `_INTERP` sibling. 254 bytes as
   * `.bytes`, 258 as the `.bytes.jar` AGP's `compressDebugAssets` writes, which is where the report failed.
   */
  private val reported = "com/example/repro/ui/components/PasswordResetVerificationScreenKt\$_INTERP\$" +
    "PasswordResetVerificationScreenContainer\$\$inlined\$callScreenLifecycleFunctions\$1\$1\$1\$wm\$" +
    "ScreenLifecycleHelpersKt\$callScreenLifecycleFunctions\$1\$1\$eventObserver\$1\$WhenMappings"

  private fun utf8(s: String) = s.toByteArray(Charsets.UTF_8).size

  private fun classBytes(internalName: String): ByteArray =
    ClassWriter(0).apply {
      visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
      visitEnd()
    }.toByteArray()

  @Test fun `a name that fits keeps the plain dotted form and reverses`() {
    val name = "com/skydoves/Foo\$m\$1"
    assertEquals("com.skydoves.Foo\$m\$1.bytes", BaselineFileName.of(name))
    assertEquals(name, BaselineFileName.internalNameOrNull(BaselineFileName.of(name)))
    assertFalse(BaselineFileName.isHashed(BaselineFileName.of(name)))
  }

  @Test fun `the reported name is shortened under the limit, with room for AGP's jar suffix`() {
    assertTrue("the fixture must fail as reported, or this test proves nothing", utf8(reported.replace('/', '.') + ".bytes.jar") > 255)
    val file = BaselineFileName.of(reported)
    assertTrue("$file is ${utf8(file)} bytes", utf8(file) <= BaselineFileName.MAX_BYTES)
    assertTrue(utf8("$file.jar") <= 255)
    assertTrue(BaselineFileName.isHashed(file))
    assertTrue("keeps a readable prefix: $file", file.startsWith("com.example.repro.ui.components.PasswordResetVerificationScreenKt"))
    assertEquals("deterministic", file, BaselineFileName.of(reported))
    assertNull("a shortened name cannot be reversed", BaselineFileName.internalNameOrNull(file))
  }

  @Test fun `the limit is exact, and long names sharing a prefix stay distinct`() {
    val pkg = "a/"
    val fits = pkg + "X".repeat(BaselineFileName.MAX_BYTES - ".bytes".length - pkg.length)
    assertEquals(BaselineFileName.MAX_BYTES, utf8(BaselineFileName.of(fits)))
    assertFalse("exactly at the limit stays plain", BaselineFileName.isHashed(BaselineFileName.of(fits)))
    assertTrue("one byte over is shortened", BaselineFileName.isHashed(BaselineFileName.of(fits + "Y")))
    assertNotEquals(BaselineFileName.of(reported + "\$A"), BaselineFileName.of(reported + "\$B"))
  }

  @Test fun `multi-byte names are measured in bytes, not chars`() {
    val name = "kr/app/" + "화면".repeat(60) + "\$1"
    val file = BaselineFileName.of(name)
    assertTrue("$file is ${utf8(file)} bytes", utf8(file) <= BaselineFileName.MAX_BYTES)
  }

  @Test fun `a lister gets the real name from the bytes, and reads them only for a shortened entry`() {
    val file = BaselineFileName.of(reported)
    assertEquals(reported, BaselineFileName.internalNameOf(file) { classBytes(reported) })
    val short = BaselineFileName.of("com/a/Foo")
    assertEquals("com/a/Foo", BaselineFileName.internalNameOf(short) { error("must not read bytes for $short") })
    assertNull(BaselineFileName.internalNameOf("hotswan-v2.index") { error("not an entry") })
  }
}
