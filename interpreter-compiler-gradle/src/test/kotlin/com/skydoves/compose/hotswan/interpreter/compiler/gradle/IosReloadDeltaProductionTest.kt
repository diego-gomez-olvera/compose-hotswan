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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Producing the reload delta on the inner loop.
 *
 * The delta build runs as part of the fast reload, so neither of these conditions may be a build error:
 *
 *  - no declarations named is the normal state of every reload until routing decides an edit is
 *    delta-carriable;
 *  - no cache closure means the app was not built under `-PhotswanIosDynamicCache=true`, so a delta
 *    could not be loaded by it even if it were built.
 *
 * Throwing for either would turn a working reload into a failing build, so the leg proceeds and the
 * reason is named.
 *
 * The output path is well known and stable, so a reload that carries nothing must delete the previous
 * reload's delta; otherwise `dlopen` could load the code of an edit abandoned several saves ago and
 * report it as a success.
 */
class IosReloadDeltaProductionTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  private val caches = setOf("libstdlib-cache.dylib", "libapp-cache.dylib")

  // ── 1. the refusal: named, never a failed reload ────────────────────────────────────────────

  @Test fun `nothing to carry is a named refusal, not a broken reload`() {
    val refusal = iosReloadDeltaRefusal(emptyList(), caches, "/b/deps", "/b/app")
    assertNotNull("an ordinary reload names no declarations and must still succeed", refusal)
    assertTrue(
      "the reason has to be actionable, or it is just a silent skip with extra words: $refusal",
      refusal!!.contains("-PhotswanIosDeltaDecls"),
    )
    assertTrue(
      "…and must name the compile option, since deriving the two separately is how a delta gets " +
        "built from a klib that carries no entry: $refusal",
      refusal.contains(IosDeltaEntry.OPTION_KEY),
    )
  }

  @Test fun `a missing cache closure is the APP's mis-setup, named, and still not a failure`() {
    val refusal = iosReloadDeltaRefusal(listOf("o.p.App()"), emptySet(), "/b/deps", "/b/app")
    assertNotNull(refusal)
    assertTrue("it must name where it looked: $refusal", refusal!!.contains("/b/deps"))
    assertTrue(refusal.contains("/b/app"))
    assertTrue(
      "…and the remedy, which is an app build and not a reload flag: $refusal",
      refusal.contains("build once more and it will"),
    )
  }

  @Test fun `both preconditions present is the ONLY case that builds`() {
    assertNull(iosReloadDeltaRefusal(listOf("o.p.App()"), caches, "/b/deps", "/b/app"))
    // Each one alone is not enough. Dropping either check reaches `konanc` with an argument list that
    // cannot produce the entry the runtime `dlsym`s.
    assertNotNull(iosReloadDeltaRefusal(emptyList(), caches, "/b/deps", "/b/app"))
    assertNotNull(iosReloadDeltaRefusal(listOf("o.p.App()"), emptySet(), "/b/deps", "/b/app"))
  }

  @Test fun `the no-declarations reason wins, because it is the one the reader can act on`() {
    // Both wrong at once is the state of a machine that has never used this leg. Naming the missing
    // closure first would send the reader to rebuild the whole cache closure for a reload that was
    // never going to carry anything anyway.
    val refusal = iosReloadDeltaRefusal(emptyList(), emptySet(), "/b/deps", "/b/app")
    assertTrue(refusal!!.contains("-PhotswanIosDeltaDecls"))
    assertFalse(refusal.contains("/b/deps"))
  }

  // ── 2. the discard: what makes a produce-only step safe to build on ─────────────────────────

  @Test fun `THE FAIL-CLOSED HALF — a reload that carries nothing deletes the last delta`() {
    val delta = File(tmp.newFolder("reload-out"), "hotswan-reload-delta.dylib")
    delta.writeBytes(machO(4_096))
    assertTrue("there was one to discard", discardStaleIosReloadDelta(delta))
    assertFalse(
      "leaving it is how a later tier loads the code of an edit abandoned three saves ago",
      delta.exists(),
    )
  }

  @Test fun `discarding nothing is not an event`() {
    val absent = File(tmp.newFolder("empty"), "hotswan-reload-delta.dylib")
    assertFalse(discardStaleIosReloadDelta(absent))
    // A directory at the path is not a delta and must not be reported as one discarded.
    val dir = tmp.newFolder("reload-out2")
    assertFalse(discardStaleIosReloadDelta(dir))
    assertTrue("…nor silently removed", dir.isDirectory)
  }

  // ── 3. the artifact: the deliverable is asserted, never assumed ─────────────────────────────

  @Test fun `a build that produced no file cannot report success`() {
    // The artifact must not be silently absent while the build still says BUILD SUCCESSFUL. Every step
    // of the production reports through the filesystem, so without this check a `copyTo` onto a full
    // disk is a green build with nothing at the path the device will `dlopen`.
    val absent = File(tmp.newFolder("gone"), "hotswan-reload-delta.dylib")
    assertTrue(iosReloadDeltaAbsence(absent)!!.contains("does not exist"))
  }

  @Test fun `a zero-byte or non-Mach-O delta is not a delta`() {
    val dir = tmp.newFolder("out")
    val empty = File(dir, "empty.dylib").apply { writeBytes(ByteArray(0)) }
    assertTrue(iosReloadDeltaAbsence(empty)!!.contains("is empty"))

    // Something was written, and no `dlopen` will ever accept it: a truncated relocation, or a tool
    // that wrote its error message to the output path.
    val text = File(dir, "text.dylib").apply { writeText("ld: symbol(s) not found\n") }
    assertTrue(iosReloadDeltaAbsence(text)!!.contains("not a 64-bit Mach-O"))

    // A fat archive is deliberately refused too: `konanc -p dynamic_cache` emits a single-architecture
    // image, so a universal one means something other than this task built the file.
    val fat = File(dir, "fat.dylib")
    fat.writeBytes(byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()) + ByteArray(64))
    assertTrue(iosReloadDeltaAbsence(fat)!!.contains("not a 64-bit Mach-O"))

    // A file shorter than the magic itself must not throw on the way to being rejected.
    val stub = File(dir, "stub.dylib").apply { writeBytes(byteArrayOf(0xCF.toByte(), 0xFA.toByte())) }
    assertTrue(iosReloadDeltaAbsence(stub)!!.contains("not a 64-bit Mach-O"))
  }

  @Test fun `a real 64-bit Mach-O passes`() {
    val delta = File(tmp.newFolder("ok"), "hotswan-reload-delta.dylib")
    delta.writeBytes(machO(108_960))
    assertNull(iosReloadDeltaAbsence(delta))
  }

  // ── 4. the wiring: a produce-only step may not fail the reload it rides ─────────────────────

  @Test fun `the staging file keeps the delta's NAME and only changes its directory`() {
    // Relocation derives `@rpath/<subdir>/<basename>` from the basename, and the delta's own
    // `install_name` with it, so building as `hotswan-reload-delta.dylib.staging` would silently
    // change every rewrite in the image and produce a delta that resolves to a name nothing ships.
    // A sibling directory changes the path and nothing else.
    val real = File(tmp.newFolder("reload-out"), "hotswan-reload-delta.dylib")
    val staging = iosReloadDeltaStagingFile(real)
    assertEquals("the basename is what relocation reads", real.name, staging.name)
    assertFalse("…but it must not be the same file", staging.path == real.path)
    assertEquals(
      "…and it stays a sibling, so the commit is a rename on one filesystem, never a copy",
      real.parentFile,
      staging.parentFile.parentFile,
    )
  }

  @Test fun `a FAILED build leaves nothing behind, exactly as a refusal does`() {
    // Fail closed for "threw" as well as for "refused". Three of the four steps below can throw (konanc,
    // `install_name_tool`, `codesign`), and each could leave a different wrong file at the well-known
    // path: an old delta, an unrelocated one (which loads a second copy of the Kotlin world and kills
    // the process at the first call), or a relocated but unsigned one. None is distinguishable from a
    // good delta by looking at the path.
    val body = buildFunctionBody()
    // Anchored past the refusal block on purpose. `lastIndexOf` would find the refusal's own discard
    // when the build path's is deleted; the build path needs its own, and this is where it has to be.
    val refusalEndsAt = body.indexOf("return null")
    // The build names its cache purpose: RELOAD for the module's klib, UNIT_RELOAD for a resident unit's.
    val buildAt = body.indexOf("newDriver().buildDelta(purpose)")
    val absenceAt = body.indexOf("iosReloadDeltaAbsence(staging)")
    val moveAt = body.indexOf("Files.move(")
    assertTrue("the refusal path must still return before the build", refusalEndsAt in 1 until buildAt)
    assertTrue(
      "the stale artifact must be discarded on the BUILD path too, before anything that can throw",
      body.indexOf("discardStaleIosReloadDelta(relocated)", refusalEndsAt) in refusalEndsAt until buildAt,
    )
    assertTrue(
      "…and so must a staging file left behind by a build that died mid-relocate",
      body.indexOf("discardStaleIosReloadDelta(staging)", refusalEndsAt) in refusalEndsAt until buildAt,
    )
    // Everything that can produce a half-built image works on the staging copy.
    for (step in listOf("copyTo(staging", "relocate(listOf(staging)", "sign(staging")) {
      assertTrue("`$step` must operate on the staging file", body.contains(step))
    }
    assertFalse(
      "nothing may write the well-known path except the commit",
      body.contains("copyTo(relocated") || body.contains("relocate(listOf(relocated)") ||
        body.contains("sign(relocated"),
    )
    // The rename is the commit point: verified first, published second, and nothing after it.
    assertTrue("the produced image must be verified", absenceAt > buildAt)
    assertTrue("…and only then moved onto the path a consumer reads", moveAt > absenceAt)
    assertTrue("the move must be atomic — a reader may not catch it halfway", body.contains("ATOMIC_MOVE"))
  }

  @Test fun `a refusal RETURNS, and the only throw left is the artifact assertion`() {
    // Turning `-PhotswanIosDynamicCache` on must not convert a working reload into a failing build by
    // throwing on the two conditions every ordinary reload has. Structural, because a unit test cannot
    // run a Gradle task action here (`konanc` and a full cache closure are not fixtures).
    val body = buildFunctionBody()
    assertTrue("the refusal path must return", body.contains("return null"))
    assertEquals(
      "exactly one throw may remain: the produced-artifact assertion",
      1,
      Regex("""throw GradleException""").findAll(body).count(),
    )
    val refusalAt = body.indexOf("iosReloadDeltaRefusal(")
    val throwAt = body.indexOf("throw GradleException")
    assertTrue("`iosReloadDeltaRefusal` must still be consulted", refusalAt > 0)
    assertTrue("…and it must be consulted BEFORE anything can throw", refusalAt < throwAt)
    assertTrue(
      "a refusal has to discard the previous reload's artifact",
      body.indexOf("discardStaleIosReloadDelta(relocated)") in refusalAt until throwAt,
    )
  }

  @Test fun `the delta prices itself from a finally, so a THROW is still attributed`() {
    // A delta build that failed still spent its seconds, and the failing reloads are exactly the ones
    // whose cost the reader wants, the same argument `IosStageClock` is built around.
    val body = memberBody("public fun buildDelta()")
    val finallyAt = body.indexOf("} finally {")
    val recordAt = body.indexOf("recordIosReloadDeltaStage(")
    assertTrue("the cost must be recorded", recordAt > 0)
    assertTrue("…from the `finally`, not from the success path", recordAt > finallyAt)
  }

  /**
   * The body of the extracted [buildIosReloadDelta]. It is not a task member: the reload leg invokes it
   * directly from its own fall-back arm, so that a save the socket carries never pays the `konanc`
   * seconds. Every property asserted here is a property of the build, wherever it is called from.
   */
  private fun buildFunctionBody(): String {
    val code = strippedTaskSource()
    val from = code.indexOf("internal fun buildIosReloadDelta(")
    assertTrue("`buildIosReloadDelta` must still exist — did it get renamed?", from > 0)
    val to = code.indexOf("\n}\n", from).takeIf { it > 0 } ?: code.length
    return code.substring(from, to)
  }

  /** `HotSwanIosReloadDeltaTask.kt` with comments stripped, so a KDoc cannot stand in for the code. */
  private fun strippedTaskSource(): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var source: File? = null
    while (dir != null && source == null) {
      source = File(dir, TASK_SOURCE_REL).takeIf { it.isFile }
        ?: File(dir, "interpreter-compiler-gradle/$TASK_SOURCE_REL").takeIf { it.isFile }
      dir = dir.parentFile
    }
    assertNotNull("HotSwanIosReloadDeltaTask.kt not found", source)
    return buildString {
      for (raw in source!!.readLines()) {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
        val slash = raw.indexOf("//")
        append(if (slash > 0 && raw.take(slash).count { it == '"' } % 2 == 0) raw.take(slash) else raw)
        append('\n')
      }
    }
  }

  /** [signature]'s body, comments stripped and whitespace collapsed. Mirrors IosStageTimingTest. */
  private fun memberBody(signature: String): String {
    val code = strippedTaskSource()
    val from = code.indexOf(signature)
    assertTrue("`$signature` must still exist — did it get renamed?", from > 0)
    val to = Regex("""\n  (?:@|private |internal |public |fun |val |var |companion )""")
      .find(code, from + signature.length)?.range?.first ?: code.length
    return code.substring(from, to).replace(Regex("""\s+"""), " ")
  }

  /** `MH_MAGIC_64` little-endian plus filler: the shape every simulator dylib starts with. */
  private fun machO(size: Int): ByteArray =
    byteArrayOf(0xCF.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte()) + ByteArray(size - 4)

  private companion object {
    const val TASK_SOURCE_REL =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/" +
        "HotSwanIosReloadDeltaTask.kt"
  }
}
