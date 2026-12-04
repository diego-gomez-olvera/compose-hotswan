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
@file:OptIn(ExperimentalForeignApi::class)

package com.skydoves.compose.hotswan.reload

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.RTLD_NOW
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fwrite
import platform.posix.getenv
import platform.posix.mkdir
import platform.posix.remove
import platform.posix.rmdir
import platform.posix.timeval
import platform.posix.utimes

/**
 * Tests for [HotSwanNativeDelta], the last hop before `installNative`.
 *
 * Two of its refusals are the difference between a refused reload and a dead process:
 *
 *  1. An unrelocated delta must be refused before `dlopen`. A `-p dynamic_cache` image bakes the
 *     absolute build-machine path of every cache dylib it imports; in a process that loaded the
 *     relocated copies, dyld maps a second copy of the entire Kotlin world and the process dies at
 *     the first call. `preflight` decides this from the Mach-O load commands alone, so the tests
 *     build Mach-O headers byte by byte and assert the discrimination directly.
 *  2. `load` must never report `Installed` for an image that is not a HotSwan delta. The entry
 *     symbol is the contract, and a successful `dlopen` proves nothing about it.
 *
 * The mangled entry symbol is pinned as a golden string because it is an ABI: in a
 * `-p dynamic_cache` build it is a global (`T`) export, while a `-produce framework` build of the
 * same source keeps every `kfun:` local and would resolve nothing.
 */
class NativeDeltaLoadTest {

    private val scratch = "${tempRoot()}/hotswan-delta-test-$TEST_RUN_TAG"
    private val created = mutableListOf<String>()

    @BeforeTest
    fun setUp() {
        mkdir(scratch, MKDIR_MODE.convert())
        HotSwanNativeDelta.resetForTest()
        HotSwanNativeBlocks.enabled = false
    }

    @AfterTest
    fun tearDown() {
        created.forEach { remove(it) }
        created.clear()
        rmdir(scratch)
        HotSwanNativeDelta.resetForTest()
        HotSwanNativeBlocks.enabled = false
    }

    // ── the entry-point contract ────────────────────────────────────────────────────────────────────

    /**
     * The mangled name is the ABI between a delta image and this runtime, so a change to it must be a
     * deliberate edit to this string and not a side effect of renaming a function. `nm -gU` on a
     * `-p dynamic_cache` image shows
     * `T _kfun:com.skydoves.compose.hotswan.reload.delta#hotswanInstallDeltaV1(){}kotlin.Int`, and `dlsym`
     * takes that name without the platform's leading underscore.
     */
    @Test
    fun theDeltaEntrySymbolIsThePinnedKotlinNativeMangling() {
        assertEquals(
            "kfun:com.skydoves.compose.hotswan.reload.delta#hotswanInstallDeltaV1(){}kotlin.Int",
            HotSwanNativeDelta.ENTRY_SYMBOL,
        )
    }

    // ── the flag ────────────────────────────────────────────────────────────────────────────────────

    /**
     * The flag ships off, and off means no delta code is mapped at all (not "mapped but not
     * installed"). The refusal is the first statement in `load`, before any file is opened, so an app
     * that has not opted in cannot have a reload image in its address space.
     */
    @Test
    fun withTheFlagClearNoDeltaIsOpenedAndNothingIsRetained() {
        val delta = writeMachO("off.hotswandelta", dependencies = listOf(SYSTEM_DEP))

        val outcome = HotSwanNativeDelta.load(delta)

        val refused = assertIs<HotSwanDeltaOutcome.Refused>(outcome)
        assertTrue(
            refused.reason.contains(HOTSWAN_NATIVE_BLOCKS_ENV),
            "the refusal must name the environment variable that arms the path: ${refused.reason}",
        )
        assertTrue(HotSwanNativeDelta.retainedImagePaths.isEmpty(), "nothing may be retained")
        assertNull(HotSwanNativeDelta.pollDirectory(scratch), "discovery is off with the flag clear too")
    }

    // ── preflight: the relocation discriminator ─────────────────────────────────────────────────────

    /** A delta whose only dependencies are the OS is always safe to open: every process shares them. */
    @Test
    fun preflightAcceptsAnImageThatDependsOnlyOnTheOperatingSystem() {
        val delta = writeMachO(
            "system-only.hotswandelta",
            dependencies = listOf(SYSTEM_DEP, "/System/Library/Frameworks/Foundation.framework/Foundation"),
        )

        assertNull(HotSwanNativeDelta.preflight(delta))
    }

    /**
     * The lethal case `preflight` exists for: the dependency is an absolute path to a Kotlin cache
     * dylib that this process has not loaded, which is what a build-directory delta looks like inside
     * a relocated app bundle. It is refused before `dlopen`, so the second Kotlin world is never mapped
     * and the entry is never called.
     */
    @Test
    fun preflightRefusesADeltaNamingAnAbsoluteDependencyThisProcessHasNotLoaded() {
        val unloaded = "$scratch/dyncache/stdlib-cache/bin/libstdlib-cache.dylib"
        val delta = writeMachO("unrelocated.hotswandelta", dependencies = listOf(SYSTEM_DEP, unloaded))

        val reason = assertNotNull(
            HotSwanNativeDelta.preflight(delta),
            "an unrelocated delta must be refused before dlopen",
        )

        assertTrue(reason.contains(unloaded), "the refusal must name the offending path: $reason")
        assertTrue(
            reason.contains("SECOND copy"),
            "the refusal must say what would actually happen, not just 'invalid': $reason",
        )
    }

    /**
     * The other half of the same discriminator, and the reason it is not simply "refuse every absolute
     * path": on a dev machine nothing is relocated, the process loaded those very files, and dyld binds
     * to the images already mapped. A real loaded non-system image path is discovered from dyld here
     * rather than assumed, so the positive control is as real as the negative one.
     */
    @Test
    fun preflightAcceptsAnAbsoluteDependencyThatIsAlreadyLoadedAtThatExactPath() {
        val loaded = assertNotNull(firstNonSystemLoadedImage(), "this process must have a non-system image")
        val delta = writeMachO("relocated.hotswandelta", dependencies = listOf(SYSTEM_DEP, loaded))

        assertNull(
            HotSwanNativeDelta.preflight(delta),
            "a dependency already loaded at that exact path adds no image and must be accepted",
        )
    }

    /**
     * `@rpath` / `@loader_path` / `@executable_path` references are the relocated form: they resolve
     * against the loading context exactly like the images already in the process, which is what the
     * bundle-packaging step produces. They must pass without being on any loaded-image list.
     */
    @Test
    fun preflightAcceptsRelocatedAtPathReferences() {
        val delta = writeMachO(
            "at-path.hotswandelta",
            dependencies = listOf(
                SYSTEM_DEP,
                "@rpath/hotswan-caches/libstdlib-cache.dylib",
                "@loader_path/libinterpreter-runtime-compose-cache.dylib",
                "@executable_path/Frameworks/shared.framework/shared",
            ),
        )

        assertNull(HotSwanNativeDelta.preflight(delta))
    }

    // ── preflight: shape ────────────────────────────────────────────────────────────────────────────

    @Test
    fun preflightRefusesAMissingFileAndANonMachO() {
        assertNotNull(HotSwanNativeDelta.preflight("$scratch/does-not-exist.hotswandelta"))

        val garbage = "$scratch/garbage.hotswandelta"
        writeBytes(garbage, ByteArray(512) { 0x41 })
        val reason = assertNotNull(HotSwanNativeDelta.preflight(garbage))
        assertTrue(reason.contains("not a 64-bit Mach-O"), reason)
    }

    /**
     * A Kotlin/Native image that depends on nothing cannot be a delta: a `-p dynamic_cache` image binds
     * every symbol it uses out of the caches it names. The fixture carries a real (non-dylib) load command
     * so this exercises "parsed the commands, none named an image", not "found no commands at all".
     */
    @Test
    fun preflightRefusesAnImageThatNamesNoDependencies() {
        val bare = writeMachO("bare.hotswandelta", dependencies = emptyList(), padWithUuidCommand = true)

        assertTrue(assertNotNull(HotSwanNativeDelta.preflight(bare)).contains("no dependencies"))
    }

    /**
     * Universal binaries are parsed, not refused. Every dylib Apple ships on disk is fat, so refusing
     * one would be unrelated to the relocation hazard this preflight guards. The fat header is
     * big-endian and the slice is chosen by this process's own `cputype`; getting either wrong yields
     * garbage load commands, so a real universal OS dylib reading as "system-only deps, accepted"
     * checks both.
     */
    @Test
    fun preflightReadsTheMatchingSliceOfARealUniversalDylib() {
        assertNull(
            HotSwanNativeDelta.preflight(SYSTEM_DYLIB_ON_DISK),
            "a real universal OS dylib depends only on the OS and must be accepted",
        )
    }

    /**
     * Runs against a real Mach-O: this process's own executable, whose path dyld reports. It is a
     * well-formed 64-bit Mach-O with real load commands, and it is refused for the one reason that
     * distinguishes it from a delta: `MH_EXECUTE`, not `MH_DYLIB`.
     */
    @Test
    fun preflightRefusesARealMachOThatIsNotADylib() {
        val executable = assertNotNull(dyldImageName(0), "dyld always reports the main executable first")

        val reason = assertNotNull(HotSwanNativeDelta.preflight(executable))

        assertTrue(reason.contains("MH_DYLIB"), "refusal must name the shape it wanted: $reason")
    }

    // ── load: past preflight ────────────────────────────────────────────────────────────────────────

    /**
     * A file can be a plausible Mach-O header and still not be loadable. `load` must surface dyld's own
     * message and retain nothing, since a failed `dlopen` leaves no image to keep alive.
     */
    @Test
    fun anImageThatPassesPreflightButCannotBeLoadedIsRefusedWithDyldsReason() {
        HotSwanNativeBlocks.enabled = true
        val delta = writeMachO("header-only.hotswandelta", dependencies = listOf(SYSTEM_DEP))

        val refused = assertIs<HotSwanDeltaOutcome.Refused>(HotSwanNativeDelta.load(delta))

        assertTrue(refused.reason.contains("dlopen failed"), refused.reason)
        assertTrue(HotSwanNativeDelta.retainedImagePaths.isEmpty(), "a failed dlopen retains nothing")
    }

    /**
     * `load` must never report `Installed` for an image that is not a delta. A real, loadable dylib
     * that does not carry the agreed entry is the exact shape of that mistake, and `dlopen` succeeding
     * says nothing about it. Nothing is retained either: an image that installed no block is not one
     * the registry can point into.
     */
    @Test
    fun aRealDylibWithoutTheDeltaEntryIsRefusedAfterDlopenAndRetainsNothing() {
        HotSwanNativeBlocks.enabled = true
        val system = SYSTEM_DYLIB_ON_DISK

        val outcome = HotSwanNativeDelta.load(system)

        val refused = assertIs<HotSwanDeltaOutcome.Refused>(outcome)
        assertFalse(system in HotSwanNativeDelta.retainedImagePaths, "a non-delta image is not retained")
        assertTrue(
            refused.reason.contains(HotSwanNativeDelta.ENTRY_SYMBOL),
            "the refusal must name the entry it looked for, so a mis-built delta is diagnosable: " +
                refused.reason,
        )
    }

    // ── discovery ───────────────────────────────────────────────────────────────────────────────────

    /** Newest wins, non-delta files are invisible, and an empty directory is `null` rather than an error. */
    @Test
    fun discoveryPicksTheNewestUnloadedDeltaAndIgnoresEverythingElse() {
        assertNull(HotSwanNativeDelta.newestDeltaIn(scratch), "an empty directory yields no delta")
        assertNull(HotSwanNativeDelta.newestDeltaIn("$scratch/no-such-directory"), "and neither does none")

        // A `.framework` delivery belongs to the other path and must stay invisible to this one.
        writeBytes("$scratch/ignored.framework", ByteArray(8))
        val older = "$scratch/older${HotSwanNativeDelta.DELTA_SUFFIX}"
        val newer = "$scratch/newer${HotSwanNativeDelta.DELTA_SUFFIX}"
        writeBytes(older, ByteArray(8))
        writeBytes(newer, ByteArray(8))
        // Explicit mtimes: two files written in the same second are indistinguishable to `stat`, so the
        // ordering rule would be tested by luck rather than by construction.
        setModifiedAt(older, 1_000_000L)
        setModifiedAt(newer, 2_000_000L)

        assertEquals(newer, HotSwanNativeDelta.newestDeltaIn(scratch))
    }

    // ── fixtures ────────────────────────────────────────────────────────────────────────────────────

    private fun writeMachO(
        name: String,
        dependencies: List<String>,
        padWithUuidCommand: Boolean = false,
    ): String {
        val path = "$scratch/$name"
        writeBytes(path, machO64(dependencies, padWithUuidCommand))
        return path
    }

    /**
     * A byte-exact `mach_header_64` plus one `LC_LOAD_DYLIB` per dependency. Hand-built so the parser is
     * driven by the structure it claims to read, and because the unrelocated case cannot be produced
     * any other way inside a unit test.
     */
    private fun machO64(dependencies: List<String>, padWithUuidCommand: Boolean): ByteArray {
        val commands = dependencies.map { name ->
            val bytes = name.encodeToByteArray()
            val size = align8(DYLIB_COMMAND_HEADER + bytes.size + 1)
            ByteArray(size).also { cmd ->
                putU32(cmd, 0, LC_LOAD_DYLIB)
                putU32(cmd, 4, size.toUInt())
                putU32(cmd, 8, DYLIB_COMMAND_HEADER.toUInt()) // dylib.name.offset
                bytes.copyInto(cmd, DYLIB_COMMAND_HEADER)
            }
        } + if (!padWithUuidCommand) {
            emptyList()
        } else {
            listOf(ByteArray(LC_UUID_SIZE).also { putU32(it, 0, LC_UUID); putU32(it, 4, LC_UUID_SIZE.toUInt()) })
        }
        val sizeOfCmds = commands.sumOf { it.size }
        val out = ByteArray(MACH_HEADER_64 + sizeOfCmds)
        putU32(out, 0, 0xfeedfacfu) // MH_MAGIC_64
        putU32(out, 4, 0x0100000Cu) // CPU_TYPE_ARM64
        putU32(out, 8, 0u)
        putU32(out, 12, 6u) // MH_DYLIB
        putU32(out, 16, commands.size.toUInt())
        putU32(out, 20, sizeOfCmds.toUInt())
        var offset = MACH_HEADER_64
        commands.forEach { cmd ->
            cmd.copyInto(out, offset)
            offset += cmd.size
        }
        return out
    }

    private fun writeBytes(path: String, bytes: ByteArray) {
        remove(path)
        val file = fopen(path, "wb") ?: error("cannot create $path")
        try {
            bytes.usePinned { pinned ->
                fwrite(pinned.addressOf(0), 1.convert(), bytes.size.convert(), file)
            }
        } finally {
            fclose(file)
        }
        created += path
    }

    private fun setModifiedAt(path: String, epochSeconds: Long) = memScoped {
        val times = allocArray<timeval>(2)
        repeat(2) { i ->
            times[i].tv_sec = epochSeconds.convert()
            times[i].tv_usec = 0.convert()
        }
        check(utimes(path, times) == 0) { "cannot set mtime on $path" }
    }

    private companion object {
        const val MACH_HEADER_64 = 32
        const val DYLIB_COMMAND_HEADER = 24
        const val LC_LOAD_DYLIB: UInt = 0x0cu
        const val LC_UUID: UInt = 0x1bu
        const val LC_UUID_SIZE = 24
        const val MKDIR_MODE: UInt = 493u // 0755
        const val SYSTEM_DEP = "/usr/lib/libSystem.B.dylib"

        /**
         * A real, on-disk, dependency-light OS dylib, present on macOS and visible to a simulator
         * process through the host's filesystem. Not `libgmalloc`/`libLeaksAtExit`, which replace the
         * allocator when loaded.
         */
        const val SYSTEM_DYLIB_ON_DISK = "/usr/lib/libffi-trampolines.dylib"

        val TEST_RUN_TAG: String = HotSwanNativeDelta.hashCode().toUInt().toString(16)

        fun align8(value: Int): Int = (value + 7) and 7.inv()

        fun putU32(bytes: ByteArray, offset: Int, value: UInt) {
            bytes[offset] = (value and 0xFFu).toByte()
            bytes[offset + 1] = ((value shr 8) and 0xFFu).toByte()
            bytes[offset + 2] = ((value shr 16) and 0xFFu).toByte()
            bytes[offset + 3] = ((value shr 24) and 0xFFu).toByte()
        }

        fun tempRoot(): String = getenv("TMPDIR")?.toKString()?.trimEnd('/') ?: "/tmp"

        // The same `dlsym` reach for dyld the runtime uses; see HotSwanNativeDelta's KDoc for why
        // `_dyld_image_count` is not available as a Kotlin declaration.
        val globalHandle: COpaquePointer? by lazy { dlopen(null, RTLD_NOW) }

        fun dyldImageCount(): Int =
            dlsym(globalHandle, "_dyld_image_count")
                ?.reinterpret<CFunction<() -> UInt>>()?.invoke()?.toInt() ?: 0

        fun dyldImageName(index: Int): String? =
            dlsym(globalHandle, "_dyld_get_image_name")
                ?.reinterpret<CFunction<(UInt) -> CPointer<ByteVar>?>>()
                ?.invoke(index.toUInt())?.toKString()

        fun firstNonSystemLoadedImage(): String? =
            (0 until dyldImageCount()).asSequence()
                .mapNotNull { dyldImageName(it) }
                .firstOrNull { !it.startsWith("/usr/lib/") && !it.startsWith("/System/") }
    }
}
