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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the [ClassBytesSource] baseline-loading seam and its portable [BaselineClassNaming] convention. The
 * naming round-trip is the contract every platform source (Android `AssetManager`, desktop classpath) must
 * honour so a flat FQN file name maps back to the JVM internal name the ClassTable keys on. A `.class` name's
 * nested-`$` must survive; only the package `/` to `.` separator is rewritten.
 */
class ClassBytesSourceTest {

  @Test fun `internalName to fileName preserves nested and keeps only package separators`() {
    assertEquals("com.example.Foo.bytes", BaselineClassNaming.internalNameToFileName("com/example/Foo"))
    assertEquals(
      "com.example.Foo\$bar\$1.bytes",
      BaselineClassNaming.internalNameToFileName("com/example/Foo\$bar\$1"),
    )
    // no package (default-package top-level): no separators to rewrite
    assertEquals("Foo.bytes", BaselineClassNaming.internalNameToFileName("Foo"))
  }

  @Test fun `fileName to internalName is the inverse, non-class names are rejected`() {
    assertEquals("com/example/Foo", BaselineClassNaming.fileNameToInternalName("com.example.Foo.bytes"))
    assertEquals(
      "com/example/Foo\$bar\$1",
      BaselineClassNaming.fileNameToInternalName("com.example.Foo\$bar\$1.bytes"),
    )
    assertNull("a non-.class name is not a baseline entry", BaselineClassNaming.fileNameToInternalName("notes.txt"))
  }

  @Test fun `round-trip is stable for realistic internal names incl inner and lambda synthetics`() {
    for (n in listOf(
      "com/skydoves/FooKt",
      "com/skydoves/FooKt\$Bar\$1",
      "a/b/c/D\$E\$F\$WhenMappings",
      "Top",
    )) {
      assertEquals(n, BaselineClassNaming.fileNameToInternalName(BaselineClassNaming.internalNameToFileName(n)))
    }
  }

  /** Minimal in-memory [ClassBytesSource]: the contract a platform source must satisfy. */
  private class MapBytesSource(private val map: Map<String, ByteArray>) : ClassBytesSource {
    override fun loadAll(): List<ByteArray> = map.values.toList()
    override fun loadOne(internalName: String): ByteArray? = map[internalName]
    override fun listNames(): Set<String> = map.keys.toSet()
  }

  @Test fun `a ClassBytesSource is internally consistent across its three reads`() {
    val src = MapBytesSource(
      mapOf(
        "com/x/A" to byteArrayOf(1, 2, 3),
        "com/x/A\$1" to byteArrayOf(4, 5),
      ),
    )
    assertEquals(setOf("com/x/A", "com/x/A\$1"), src.listNames())
    assertEquals(2, src.loadAll().size)
    assertArrayEquals(byteArrayOf(1, 2, 3), src.loadOne("com/x/A"))
    assertArrayEquals(byteArrayOf(4, 5), src.loadOne("com/x/A\$1"))
    assertNull("absent name → null (the on-demand miss path)", src.loadOne("com/x/Absent"))
    assertTrue("every listed name resolves via loadOne", src.listNames().all { src.loadOne(it) != null })
  }
}
