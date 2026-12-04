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
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.net.URLClassLoader
import java.net.URLConnection
import java.net.URLStreamHandler
import java.nio.file.Files
import java.util.Collections

/**
 * Pins the JVM-desktop baseline loader ([ClasspathBytesSource]): it reads classpath resources exactly
 * where the packaging task writes them ([BaselineClassNaming.CLASSES_DIR] for the `.class` bytes,
 * [BaselineClassNaming.INDEX_RESOURCE_PATH] for the enumeration index, since a jar can't be
 * directory-listed), and degrades to an empty baseline (never a throw) when nothing was instrumented.
 */
class ClasspathBytesSourceTest {

  /** A parent-less [ClassLoader] serving a fixed resource map (isolated from real classpath). */
  private class MapClassLoader(private val resources: Map<String, ByteArray>) : ClassLoader(null) {
    override fun getResourceAsStream(name: String): InputStream? =
      resources[name]?.let { ByteArrayInputStream(it) }
  }

  private fun classPath(internalName: String) =
    BaselineClassNaming.CLASSES_DIR + "/" + BaselineClassNaming.internalNameToFileName(internalName)

  private val fooBytes = byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte(), 1, 2)
  private val barBytes = byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte(), 3, 4)

  private fun source(vararg extra: Pair<String, ByteArray>): ClasspathBytesSource {
    val res = buildMap {
      put(BaselineClassNaming.INDEX_RESOURCE_PATH, "com/example/Foo\ncom/example/Bar\$1\n".toByteArray())
      put(classPath("com/example/Foo"), fooBytes)
      put(classPath("com/example/Bar\$1"), barBytes)
      putAll(extra)
    }
    return ClasspathBytesSource(MapClassLoader(res))
  }

  @Test fun `a class whose name was shortened for length loads by its real internal name`() {
    // #34: the packaged file name is shortened with a hash; the index keeps the real name.
    val long = "com/example/Screen\$_INTERP\$" + "Container\$\$inlined\$helper\$1".repeat(10) + "\$WhenMappings"
    val bytes = byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 9)
    val src = ClasspathBytesSource(
      MapClassLoader(
        mapOf(
          BaselineClassNaming.INDEX_RESOURCE_PATH to "$long\n".toByteArray(),
          classPath(long) to bytes,
        ),
      ),
    )
    assertTrue("the fixture is shortened", classPath(long).length < long.length)
    assertEquals(setOf(long), src.listNames())
    assertArrayEquals(bytes, src.loadOne(long))
  }

  @Test fun `listNames reads the index`() {
    assertEquals(setOf("com/example/Foo", "com/example/Bar\$1"), source().listNames())
  }

  @Test fun `loadOne returns the class bytes by internal name (dollar preserved)`() {
    assertArrayEquals(fooBytes, source().loadOne("com/example/Foo"))
    assertArrayEquals(barBytes, source().loadOne("com/example/Bar\$1"))
  }

  @Test fun `loadOne of an absent class is null`() {
    assertNull(source().loadOne("com/example/Missing"))
  }

  @Test fun `loadAll returns every indexed class present`() {
    val all = source().loadAll()
    assertEquals(2, all.size)
    assertTrue(all.any { it.contentEquals(fooBytes) })
    assertTrue(all.any { it.contentEquals(barBytes) })
  }

  @Test fun `no index resource yields an empty baseline, never a throw`() {
    val empty = ClasspathBytesSource(MapClassLoader(emptyMap()))
    assertTrue(empty.listNames().isEmpty())
    assertTrue(empty.loadAll().isEmpty())
    assertNull(empty.loadOne("com/example/Foo"))
  }

  @Test fun `loadAll skips an indexed class whose bytes are missing (mapNotNull)`() {
    // index lists Foo, Bar$1, Ghost, but Ghost has no `.class` resource, so loadAll returns only 2.
    val src = ClasspathBytesSource(
      MapClassLoader(
        mapOf(
          BaselineClassNaming.INDEX_RESOURCE_PATH to "com/example/Foo\ncom/example/Bar\$1\ncom/example/Ghost\n".toByteArray(),
          classPath("com/example/Foo") to fooBytes,
          classPath("com/example/Bar\$1") to barBytes,
        ),
      ),
    )
    assertEquals(3, src.listNames().size)
    assertEquals("Ghost has no bytes → dropped by loadAll's mapNotNull", 2, src.loadAll().size)
  }

  // ---- Every module's index, not just the first ----

  /** Writes one module's resource root: its `classes.index` plus the `.class` bytes it lists. */
  private fun writeModuleResources(root: File, classes: Map<String, ByteArray>) {
    File(root, BaselineClassNaming.INDEX_RESOURCE_PATH).apply {
      parentFile.mkdirs()
      writeText(classes.keys.joinToString(separator = "\n", postfix = "\n"))
    }
    classes.forEach { (internalName, bytes) ->
      File(root, classPath(internalName)).apply {
        parentFile.mkdirs()
        writeBytes(bytes)
      }
    }
  }

  @Test fun `listNames unions EVERY module index on the classpath, not just the first match`() {
    // The packaging task writes one index per module, so a multi-module desktop app has several
    // `hotswan-v2/classes.index` resources. `getResourceAsStream` returns only the first, which would
    // register a single module's classes and let the desktop self-bootstrap gate
    // (`listNames().isEmpty()`) be decided by the wrong module's index. A real URLClassLoader over two
    // resource roots is the only faithful reproduction: the map-backed loader above cannot hold two
    // resources under one name.
    val moduleA = Files.createTempDirectory("hotswan-index-a").toFile()
    val moduleB = Files.createTempDirectory("hotswan-index-b").toFile()
    try {
      writeModuleResources(moduleA, mapOf("com/example/Foo" to fooBytes))
      writeModuleResources(moduleB, mapOf("com/example/Bar\$1" to barBytes))
      val src = ClasspathBytesSource(
        URLClassLoader(arrayOf(moduleA.toURI().toURL(), moduleB.toURI().toURL()), null),
      )

      assertEquals(
        "both modules' baselines must be enumerated",
        setOf("com/example/Foo", "com/example/Bar\$1"),
        src.listNames(),
      )
      val all = src.loadAll()
      assertEquals("loadAll follows listNames, so both modules' bytes load", 2, all.size)
      assertTrue(all.any { it.contentEquals(fooBytes) })
      assertTrue(all.any { it.contentEquals(barBytes) })
    } finally {
      moduleA.deleteRecursively()
      moduleB.deleteRecursively()
    }
  }

  @Test fun `a classloader that overrides only getResourceAsStream still enumerates`() {
    // Compatibility guard for getResources(): hand-rolled or wrapping loaders (and every MapClassLoader in
    // this module's tests) commonly override just the stream method, which yields no getResources()
    // matches. The single-stream fallback keeps them working.
    val onlyStream = object : ClassLoader(null) {
      override fun getResourceAsStream(name: String): InputStream? = when (name) {
        BaselineClassNaming.INDEX_RESOURCE_PATH -> ByteArrayInputStream("com/example/Foo\n".toByteArray())
        classPath("com/example/Foo") -> ByteArrayInputStream(fooBytes)
        else -> null
      }
    }
    val src = ClasspathBytesSource(onlyStream)

    assertEquals(setOf("com/example/Foo"), src.listNames())
    assertArrayEquals(fooBytes, src.loadOne("com/example/Foo"))
  }

  // ---- A partial union must be reported, never silent ----

  /** A `hotswan-v2/classes.index` URL whose `openStream()` always fails (corrupt/unreadable index). */
  private fun unreadableIndexUrl(): URL = URL(
    "hotswanbroken",
    "module-b",
    -1,
    "/${BaselineClassNaming.INDEX_RESOURCE_PATH}",
    object : URLStreamHandler() {
      override fun openConnection(u: URL): URLConnection = object : URLConnection(u) {
        override fun connect() {}
        override fun getInputStream(): InputStream = throw IOException("simulated unreadable index")
      }
    },
  )

  /**
   * A loader whose `getResources` returns [indexUrls] for the index path (the multi-module shape) and
   * whose `getResourceAsStream` serves [streamResources]. The two are set independently so a test can
   * observe exactly which path produced a name.
   */
  private class MultiIndexLoader(
    private val indexUrls: List<URL>,
    private val streamResources: Map<String, ByteArray> = emptyMap(),
  ) : ClassLoader(null) {
    override fun getResources(name: String): java.util.Enumeration<URL> =
      if (name == BaselineClassNaming.INDEX_RESOURCE_PATH) {
        Collections.enumeration(indexUrls)
      } else {
        Collections.emptyEnumeration()
      }

    override fun getResourceAsStream(name: String): InputStream? =
      streamResources[name]?.let { ByteArrayInputStream(it) }
  }

  /** Writes one module's index to a temp dir and returns its `file:` URL. */
  private fun writeIndexUrl(dir: File, vararg names: String): URL =
    File(dir, BaselineClassNaming.INDEX_RESOURCE_PATH).apply {
      parentFile.mkdirs()
      writeText(names.joinToString(separator = "\n", postfix = "\n"))
    }.toURI().toURL()

  /** Captures `"<level>|<msg>"` lines for the duration of [body]. */
  private fun recordingHotLog(body: () -> Unit): List<String> {
    val lines = mutableListOf<String>()
    val saved = HotLog.sink
    HotLog.sink = HotLog.Sink { level, _, msg, _ -> lines += "$level|$msg" }
    try {
      body()
    } finally {
      HotLog.sink = saved
    }
    return lines
  }

  @Test fun `an unreadable module index is reported loudly instead of vanishing from the union`() {
    // With several indexes, one failing leaves the union non-empty, so the single-stream fallback is
    // skipped. Without a diagnostic that module's whole baseline would disappear silently and every class
    // in it would fail to hot-reload for no visible reason.
    val moduleA = Files.createTempDirectory("hotswan-index-loud-a").toFile()
    try {
      val src = ClasspathBytesSource(
        MultiIndexLoader(listOf(writeIndexUrl(moduleA, "com/example/Foo"), unreadableIndexUrl())),
      )

      var names: Set<String> = emptySet()
      val logged = recordingHotLog { names = src.listNames() }

      assertTrue("the readable module must still be enumerated", names.contains("com/example/Foo"))
      val warn = logged.firstOrNull { it.startsWith("W|") && it.contains("unreadable baseline index") }
      assertTrue("the lost index must be named in the log: $logged", warn != null)
      assertTrue("…identifying WHICH index it was: $warn", warn!!.contains("module-b"))
    } finally {
      moduleA.deleteRecursively()
    }
  }

  @Test fun `the single-stream fallback stays reachable when the union is INCOMPLETE, not just empty`() {
    // A fallback gated on `names.isEmpty()` would skip a partial union and leave it partial. Here the
    // enumeration yields one good index plus a broken one, and the stream path can still see a name the
    // enumeration lost, which must end up in the result.
    val moduleA = Files.createTempDirectory("hotswan-index-partial-a").toFile()
    try {
      val src = ClasspathBytesSource(
        MultiIndexLoader(
          indexUrls = listOf(writeIndexUrl(moduleA, "com/example/Foo"), unreadableIndexUrl()),
          streamResources = mapOf(
            BaselineClassNaming.INDEX_RESOURCE_PATH to "com/example/Recovered\n".toByteArray(),
          ),
        ),
      )

      assertEquals(setOf("com/example/Foo", "com/example/Recovered"), src.listNames())
    } finally {
      moduleA.deleteRecursively()
    }
  }

  @Test fun `listNames honours its never-throws contract even when the ENUMERATION blows up`() {
    // `hasMoreElements()` / `nextElement()` must be inside the runCatching: a loader whose enumeration fails
    // mid-walk must not propagate out of a function every caller (including the `Interpreter.dispatch`
    // self-bootstrap gate) treats as "never throws".
    val exploding = object : ClassLoader(null) {
      override fun getResources(name: String): java.util.Enumeration<URL> =
        object : java.util.Enumeration<URL> {
          override fun hasMoreElements(): Boolean = throw IllegalStateException("simulated broken enumeration")
          override fun nextElement(): URL = throw IllegalStateException("simulated broken enumeration")
        }

      override fun getResourceAsStream(name: String): InputStream? =
        if (name == BaselineClassNaming.INDEX_RESOURCE_PATH) {
          ByteArrayInputStream("com/example/Foo\n".toByteArray())
        } else {
          null
        }
    }

    var names: Set<String> = emptySet()
    val logged = recordingHotLog { names = ClasspathBytesSource(exploding).listNames() }

    assertEquals("…and the fallback still enumerates what it can", setOf("com/example/Foo"), names)
    assertTrue(
      "a broken enumeration must be reported, not swallowed: $logged",
      logged.any { it.startsWith("W|") },
    )
  }

  @Test fun `blank and whitespace index lines are ignored`() {
    val src = ClasspathBytesSource(
      MapClassLoader(
        mapOf(
          BaselineClassNaming.INDEX_RESOURCE_PATH to "com/example/Foo\n\n  \n  com/example/Bar\$1  \n".toByteArray(),
          classPath("com/example/Foo") to fooBytes,
          classPath("com/example/Bar\$1") to barBytes,
        ),
      ),
    )
    assertEquals(setOf("com/example/Foo", "com/example/Bar\$1"), src.listNames())
  }
}
