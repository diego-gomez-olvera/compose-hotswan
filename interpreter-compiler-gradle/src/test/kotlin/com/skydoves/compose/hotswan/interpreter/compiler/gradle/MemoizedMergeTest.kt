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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * [memoizedMerge] unit tests. The merge is pure and deterministic, so a hit must return byte-equal
 * output without recomputing; a distinct (sibling | original) input must miss; and a corrupt or missing
 * cache must recompute (degrade-safe, never wrong bytes).
 */
class MemoizedMergeTest {

  @get:Rule val tmp = TemporaryFolder()

  /** A valid `.class` (starts with the 0xCAFEBABE magic the cache validates on hit). */
  private fun classBytes(name: String) = ClassWriter(0).apply {
    visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    visitEnd()
  }.toByteArray()

  @Test fun `miss computes+caches, hit reuses without recompute`() {
    val cache = tmp.newFolder("mc")
    val sib = byteArrayOf(1, 2, 3)
    val orig = byteArrayOf(9, 8, 7)
    val out = classBytes("com/app/Merged")
    val calls = AtomicInteger(0)

    val r1 = memoizedMerge(cache, sib, orig) {
      calls.incrementAndGet()
      out
    }
    assertArrayEquals(out, r1)
    assertEquals(1, calls.get())

    // Same inputs ⇒ hit ⇒ the compute closure must not run (assert via error()).
    val r2 = memoizedMerge(cache, sib, orig) {
      calls.incrementAndGet()
      error("hit must not recompute")
    }
    assertArrayEquals(out, r2)
    assertEquals(1, calls.get())
  }

  @Test fun `distinct sibling OR original bytes - distinct key - recomputes`() {
    val cache = tmp.newFolder("mc2")
    val out = classBytes("com/app/X")
    val calls = AtomicInteger(0)
    memoizedMerge(cache, byteArrayOf(1), byteArrayOf(9)) {
      calls.incrementAndGet()
      out
    }
    memoizedMerge(cache, byteArrayOf(2), byteArrayOf(9)) {
      calls.incrementAndGet()
      out
    } // diff sibling
    memoizedMerge(cache, byteArrayOf(1), byteArrayOf(8)) {
      calls.incrementAndGet()
      out
    } // diff original
    assertEquals("3 distinct keys ⇒ 3 computes", 3, calls.get())
  }

  @Test fun `corrupt cache entry - invalid magic - recomputes (degrade SAFE)`() {
    val cache = tmp.newFolder("mc3")
    val sib = byteArrayOf(1)
    val orig = byteArrayOf(9)
    val out = classBytes("com/app/Y")
    memoizedMerge(cache, sib, orig) { out } // populate
    // Overwrite the entry with non-class garbage (no 0xCAFEBABE): it must not be trusted as a hit.
    cache.listFiles()!!.first { it.name.endsWith(".bin") }.writeBytes(byteArrayOf(0, 1, 2, 3, 4))
    val calls = AtomicInteger(0)
    val r = memoizedMerge(cache, sib, orig) {
      calls.incrementAndGet()
      out
    }
    assertArrayEquals(out, r)
    assertEquals("corrupt entry ⇒ recompute, never trust garbage bytes", 1, calls.get())
  }

  @Test fun `missing cache dir - degrade SAFE - recomputes, returns computed`() {
    val cache = File(tmp.root, "absent") // does not exist ⇒ write fails ⇒ no cache, but result correct
    val out = classBytes("com/app/Z")
    val calls = AtomicInteger(0)
    val r = memoizedMerge(cache, byteArrayOf(1), byteArrayOf(2)) {
      calls.incrementAndGet()
      out
    }
    assertArrayEquals(out, r)
    assertEquals(1, calls.get())
  }
}
