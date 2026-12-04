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
@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package com.skydoves.compose.hotswan.reload

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.RTLD_LOCAL
import platform.posix.RTLD_NOW
import platform.posix.SEEK_SET
import platform.posix.closedir
import platform.posix.dlerror
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.free
import platform.posix.fseek
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.realpath
import platform.posix.stat

/**
 * Loads a reload delta image and lets it install its compiled `@Composable` bodies: preflight,
 * `dlopen`, `dlsym`, retain, then invoke on the composition thread. The delta calls
 * [HotSwanBlocks.installNative] itself.
 *
 * A delta is a `-p dynamic_cache` image of the edited module, built against the dynamic-cache
 * closure the process already loaded, so its `HotSwanBlocks` is the running one. It exports one
 * entry, `com.skydoves.compose.hotswan.reload.delta.hotswanInstallDeltaV1(): Int`, which calls
 * `installNative` once per body and returns how many were installed. Its mangled name,
 * [ENTRY_SYMBOL], is the ABI (`@CName` does not survive in `dynamic_cache`), and `V1` changes with
 * the entry's shape. Keys need no negotiation: both sides derive `funKey` ([hotswanFunKey]) from
 * the declaration.
 *
 * Enforced here:
 *  1. **An unrelocated delta kills the process.** It bakes absolute build paths to its cache
 *     dylibs; in a process using relocated copies, dyld maps a second Kotlin world and the first
 *     call crashes. [preflight] refuses unloaded absolute dependencies before `dlopen`, and [load]
 *     refuses without calling the entry if `dlopen` added more than one image.
 *  2. **An image is never unloaded**, since the registry may hold its functions: no `dlclose`, and
 *     the handle is retained before the entry runs.
 *  3. **The entry runs on the composition thread**, because `installNative` writes Compose state.
 *
 * The checks concern the image, not the body (see [HotSwanBlocks.installNative]). Off unless
 * [HotSwanNativeBlocks.enabled]; with the flag clear nothing is opened or mapped.
 */
object HotSwanNativeDelta {

    /**
     * The `dlsym` name of the delta's install entry: the Kotlin/Native mangling of
     * `com.skydoves.compose.hotswan.reload.delta.hotswanInstallDeltaV1(): Int`. No leading
     * underscore, because `dlsym` takes the C name.
     */
    const val ENTRY_SYMBOL: String =
        "kfun:com.skydoves.compose.hotswan.reload.delta#hotswanInstallDeltaV1(){}kotlin.Int"

    /**
     * The file suffix [pollDirectory] discovers: a single Mach-O file, not a `.framework`
     * directory.
     */
    const val DELTA_SUFFIX: String = ".hotswandelta"

    private val retained = AtomicReference<Map<String, COpaquePointer>>(emptyMap())

    /**
     * Every delta image this process has mapped, by path. Only grows (see constraint 2 in the class
     * KDoc); exposed so "a refusal leaks nothing" can be tested.
     */
    val retainedImagePaths: Set<String> get() = retained.load().keys

    /**
     * Loads a reload delta and lets it install its own compiled bodies, refusing at the first step
     * that cannot be shown safe.
     *
     * [runOnComposeThread] must run its block synchronously on the composition thread, since the
     * outcome reports how many blocks were installed. The default runs inline, which is correct
     * only for a caller already on that thread.
     */
    fun load(path: String, runOnComposeThread: (block: () -> Unit) -> Unit = { it() }): HotSwanDeltaOutcome {
        if (!HotSwanNativeBlocks.enabled) {
            return refuse(
                path,
                HotSwanDeltaRefusal.FLAG_OFF,
                "the native-block path is OFF — set $HOTSWAN_NATIVE_BLOCKS_ENV=1 in the app process " +
                    "environment to enable it. No delta code was mapped into this process",
            )
        }
        if (path in retained.load()) {
            return refuse(
                path,
                HotSwanDeltaRefusal.ALREADY_LOADED,
                "this exact image is already loaded; a delta path must be unique per push",
            )
        }
        preflightResult(path)?.let { (cause, reason) -> return refuse(path, cause, reason) }

        // RTLD_LOCAL: the delta binds into the host, but nothing must bind into the delta.
        // Successive deltas export the same `kfun:` names, and a global namespace would pick
        // between generations.
        val before = dyldImageCount()
        val handle = dlopen(path, RTLD_NOW or RTLD_LOCAL)
            ?: return refuse(
                path,
                HotSwanDeltaRefusal.DLOPEN_FAILED,
                "dlopen failed: ${dlerror()?.toKString() ?: "unknown error"}",
            )
        val loadedImages = dyldImageCount() - before
        if (loadedImages > 1) {
            // Call nothing in it: an unrelocated delta brought a second Kotlin world and would
            // crash at the first call. It stays mapped but is not retained, since nothing points
            // into it.
            return refuse(
                path,
                HotSwanDeltaRefusal.UNRELOCATED,
                "loading it brought $loadedImages images into the process instead of 1 — the delta is not " +
                    "relocated against the images this process already loaded, so it carries a SECOND copy " +
                    "of the Kotlin world. Its entry was NOT called",
            )
        }
        val entry = dlsym(handle, ENTRY_SYMBOL)
            ?: return refuse(
                path,
                HotSwanDeltaRefusal.ENTRY_MISSING,
                "the image carries no `$ENTRY_SYMBOL` export, so it is not a HotSwan reload delta " +
                    "(${dlerror()?.toKString() ?: "no dlerror"})",
            )
        // Retain before the invoke: once the entry runs, `blocks` may hold code from this image,
        // even if the entry then throws.
        while (true) {
            val cur = retained.load()
            if (retained.compareAndSet(cur, cur + (path to handle))) break
        }

        var installed = 0
        var failure: Throwable? = null
        // The keys this delta writes (see [HotSwanDeltaOutcome.Installed.keys]). Block objects are
        // compared rather than key sets, because re-installing a body over a previous one adds no
        // key.
        val blocksBefore = HotSwanBlocks.installedBlocks()
        runOnComposeThread {
            try {
                installed = entry.reinterpret<CFunction<() -> Int>>()()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                failure = t
            }
        }
        failure?.let {
            return refuse(
                path,
                HotSwanDeltaRefusal.ENTRY_THREW,
                "the delta's install entry threw ${it::class.simpleName} (${it.message}); any block it " +
                    "installed before throwing is subject to the ordinary post-settle slot gate",
            )
        }
        // A delta that installed nothing is a refusal, not a success with zero blocks: every step
        // succeeded but the screen did not change.
        if (installed <= 0) {
            return refuse(
                path,
                HotSwanDeltaRefusal.ZERO_INSTALL,
                "its install entry ran but installed 0 blocks — every `installNative` call in it was " +
                    "refused (see the per-key rejection lines above). The composition is unchanged",
            )
        }
        HotSwanReloadDiag.log(
            "native-delta",
            "loaded path=$path blocks=$installed images=+$loadedImages",
        )
        return HotSwanDeltaOutcome.Installed(
            blocks = installed,
            imagePath = path,
            keys = HotSwanBlocks.installedBlocks()
                .filter { (key, block) -> blocksBefore[key] !== block }
                .keys,
        )
    }

    /**
     * The pre-`dlopen` half of constraint 1: returns a refusal reason, or `null` when the image may
     * be opened. Parses the Mach-O load commands directly (asking dyld would map the image) and
     * accepts a dependency only if it is a system path, a relocated
     * `@rpath`/`@loader_path`/`@executable_path` reference, or an absolute path already loaded.
     * Fails closed if dyld cannot be probed.
     */
    fun preflight(path: String): String? = preflightResult(path)?.second

    /**
     * [preflight] with the refusal classified for the delivery contract.
     * [HotSwanDeltaRefusal.MALFORMED] (not a delta at all; rebuild or re-deliver) and
     * [HotSwanDeltaRefusal.UNRELOCATED] (a delta that would have killed the process; relocate it)
     * have opposite remedies, so callers must not tell them apart by matching the message.
     */
    internal fun preflightResult(path: String): Pair<HotSwanDeltaRefusal, String>? {
        val head = readMachOCommands(path)
            ?: return HotSwanDeltaRefusal.MALFORMED to "cannot read a Mach-O header from '$path'"
        head.error?.let { return HotSwanDeltaRefusal.MALFORMED to it }
        if (head.dependencies.isEmpty()) {
            return HotSwanDeltaRefusal.MALFORMED to
                "the image declares no dependencies at all, so it cannot be a Kotlin/Native delta"
        }
        val loaded = loadedImagePaths()
        val offenders = head.dependencies.filter { dep ->
            !isSystemPath(dep) && !dep.startsWith("@") && canonicalPath(dep) !in loaded
        }
        if (offenders.isEmpty()) return null
        val sample = offenders.take(3).joinToString(", ")
        val alsoLoadedElsewhere = offenders.count { dep ->
            val name = dep.substringAfterLast('/')
            loaded.any { it.substringAfterLast('/') == name }
        }
        return HotSwanDeltaRefusal.UNRELOCATED to buildString {
            append("it names ${offenders.size} absolute dependency path(s) that are NOT loaded in this ")
            append("process ($sample")
            if (offenders.size > 3) append(", …")
            append("). Loading it would map a SECOND copy of the Kotlin world and kill the process at the ")
            append("first call — the delta must be relocated to the images this process actually loaded")
            if (alsoLoadedElsewhere > 0) {
                append(". $alsoLoadedElsewhere of them ARE loaded under a different path, which is exactly ")
                append("the relocated-bundle case")
            }
        }
    }

    /**
     * The cache closure a delta binds to: its absolute, non-system dependencies, canonicalised, or
     * `null` when the file is not a parseable Mach-O. Preflight checks only that they are loaded;
     * the delivery contract (`hotSwanJudgeDelta`) uses them to check that they are still the images
     * the delta was compiled against.
     */
    fun declaredClosure(path: String): List<String>? {
        val head = readMachOCommands(path) ?: return null
        if (head.error != null) return null
        return head.dependencies
            .filter { !isSystemPath(it) && !it.startsWith("@") }
            .map(::canonicalPath)
            .distinct()
    }

    /**
     * Loads the newest not-yet-loaded [DELTA_SUFFIX] file in [directory] through [load], or returns
     * `null` when there is none. Not the production trigger: it cannot judge provenance, ack, or
     * refuse a delta only once; the container's `HotSwanReloadContainerViewController.pollDelta`
     * does and calls [load] directly. Kept for a host with no container, and tests.
     */
    fun pollDirectory(
        directory: String,
        runOnComposeThread: (block: () -> Unit) -> Unit = { it() },
    ): HotSwanDeltaOutcome? {
        if (!HotSwanNativeBlocks.enabled) return null
        val newest = newestDeltaIn(directory) ?: return null
        return load(newest, runOnComposeThread)
    }

    /**
     * The newest `<directory>/<name>[DELTA_SUFFIX]` not already retained, by modification time;
     * separate from [pollDirectory] so the selection rule is testable without `dlopen`.
     */
    fun newestDeltaIn(directory: String): String? {
        val dir = opendir(directory) ?: return null
        val candidates = mutableListOf<String>()
        try {
            while (true) {
                val e = readdir(dir) ?: break
                val name = e.pointed.d_name.toKString()
                if (name.endsWith(DELTA_SUFFIX)) candidates += "$directory/$name"
            }
        } finally {
            closedir(dir)
        }
        val already = retained.load()
        return candidates.filter { it !in already }.maxByOrNull { modifiedAt(it) }
    }

    /** Test-only reset of the bookkeeping. Unloads nothing (see constraint 2). */
    fun resetForTest() {
        retained.store(emptyMap())
    }

    // Refusal.

    private fun refuse(
        path: String,
        cause: HotSwanDeltaRefusal,
        reason: String,
    ): HotSwanDeltaOutcome.Refused {
        val line = "a reload delta at '$path' was refused: $reason"
        HotSwanReloadDiag.logUnconditional("HOTSWAN native-delta [${cause.name}] $line")
        return HotSwanDeltaOutcome.Refused(line, cause)
    }

    // dyld. `_dyld_image_count` and `_dyld_get_image_name` are not exposed in Kotlin/Native's
    // `platform.posix`, so they are reached through `dlsym`, as `HotSwanObjCDomainCodec` does for
    // the ObjC runtime.

    private val globalHandle: COpaquePointer? by lazy { dlopen(null, RTLD_NOW) }

    private fun dyldImageCount(): Int =
        dlsym(globalHandle, "_dyld_image_count")
            ?.reinterpret<CFunction<() -> UInt>>()?.invoke()?.toInt() ?: -1

    private fun dyldImageName(index: Int): String? =
        dlsym(globalHandle, "_dyld_get_image_name")
            ?.reinterpret<CFunction<(UInt) -> CPointer<ByteVar>?>>()
            ?.invoke(index.toUInt())?.toKString()

    /** Every mapped image, canonicalised so a symlinked path still reads as loaded. */
    private fun loadedImagePaths(): Set<String> {
        val n = dyldImageCount()
        if (n <= 0) return emptySet()
        val out = HashSet<String>(n * 2)
        for (i in 0 until n) dyldImageName(i)?.let { out += canonicalPath(it) }
        return out
    }

    private fun canonicalPath(path: String): String {
        val resolved = realpath(path, null) ?: return path
        return try {
            resolved.toKString()
        } finally {
            free(resolved)
        }
    }

    /** Modification time in seconds, or 0 when the file cannot be stat'ed (it then sorts last). */
    private fun modifiedAt(path: String): Long = memScoped {
        val info = alloc<stat>()
        if (platform.posix.stat(path, info.ptr) != 0) 0L else info.st_mtimespec.tv_sec
    }

    // Mach-O.

    private class MachOCommands(
        val error: String?,
        val dependencies: List<String> = emptyList(),
    )

    private const val MH_MAGIC_64: UInt = 0xfeedfacfu
    private const val MH_CIGAM_64: UInt = 0xcffaedfeu
    private const val FAT_MAGIC: UInt = 0xcafebabeu
    private const val FAT_CIGAM: UInt = 0xbebafecau
    private const val MH_DYLIB: UInt = 6u
    private const val MACH_HEADER_64_SIZE: Int = 32
    private const val FAT_ARCH_SIZE: Int = 20
    private const val MAX_FAT_ARCHES: Int = 32

    // The four load commands that name another image; LC_REQ_DYLD (0x80000000) is folded into the
    // constants that carry it.
    private const val LC_LOAD_DYLIB: UInt = 0x0cu
    private const val LC_LOAD_WEAK_DYLIB: UInt = 0x80000018u
    private const val LC_REEXPORT_DYLIB: UInt = 0x8000001fu
    private const val LC_LOAD_UPWARD_DYLIB: UInt = 0x80000023u

    private fun readMachOCommands(path: String): MachOCommands? {
        val sliceStart = machOSliceOffset(path) ?: 0
        val header = readBytes(path, sliceStart, MACH_HEADER_64_SIZE) ?: return null
        if (header.size < MACH_HEADER_64_SIZE) return MachOCommands("'$path' is too small to be a Mach-O")
        when (val magic = u32(header, 0)) {
            MH_MAGIC_64 -> Unit
            MH_CIGAM_64 -> return MachOCommands(
                "'$path' is a byte-swapped Mach-O (foreign endianness), which no Apple target produces",
            )
            else -> return MachOCommands(
                "'$path' is not a 64-bit Mach-O (magic 0x${magic.toString(16)})",
            )
        }
        val fileType = u32(header, 12)
        if (fileType != MH_DYLIB) {
            return MachOCommands(
                "'$path' is a Mach-O of type $fileType, not MH_DYLIB — a reload delta is a dylib " +
                    "(`-p dynamic_cache`), never an executable or a bundle",
            )
        }
        val ncmds = u32(header, 16).toInt()
        val sizeOfCmds = u32(header, 20).toInt()
        if (ncmds <= 0 || sizeOfCmds <= 0) return MachOCommands("'$path' declares no load commands")
        val cmds = readBytes(path, sliceStart + MACH_HEADER_64_SIZE, sizeOfCmds)
            ?: return MachOCommands("'$path' is truncated: its $sizeOfCmds bytes of load commands are absent")
        if (cmds.size < sizeOfCmds) {
            return MachOCommands("'$path' is truncated: load commands are $sizeOfCmds bytes, read ${cmds.size}")
        }

        val deps = mutableListOf<String>()
        var offset = 0
        repeat(ncmds) {
            if (offset + 8 > cmds.size) return MachOCommands("'$path' has a load command past the end")
            val cmd = u32(cmds, offset)
            val size = u32(cmds, offset + 4).toInt()
            if (size < 8 || offset + size > cmds.size) {
                return MachOCommands("'$path' has a malformed load command (size $size at offset $offset)")
            }
            if (cmd == LC_LOAD_DYLIB || cmd == LC_LOAD_WEAK_DYLIB ||
                cmd == LC_REEXPORT_DYLIB || cmd == LC_LOAD_UPWARD_DYLIB
            ) {
                val nameOffset = u32(cmds, offset + 8).toInt()
                if (nameOffset in 8 until size) {
                    deps += cString(cmds, offset + nameOffset, offset + size)
                }
            }
            offset += size
        }
        return MachOCommands(error = null, dependencies = deps)
    }

    /**
     * Byte offset of the slice this process would load, or `null` for a thin file (offset 0).
     *
     * Deltas are always thin, but universal dylibs are common and being fat is no reason to refuse.
     * The FAT header is big-endian. The slice is chosen by `cputype` alone, read from this
     * process's main executable; the dependency list is the same for `arm64` and `arm64e`.
     */
    private fun machOSliceOffset(path: String): Int? {
        val header = readBytes(path, 0, 8) ?: return null
        if (header.size < 8) return null
        val magic = u32(header, 0)
        if (magic != FAT_MAGIC && magic != FAT_CIGAM) return null
        val count = beU32(header, 4).toInt()
        if (count <= 0 || count > MAX_FAT_ARCHES) return null
        val table = readBytes(path, 8, count * FAT_ARCH_SIZE) ?: return null
        if (table.size < count * FAT_ARCH_SIZE) return null
        val want = processCpuType() ?: return null
        for (i in 0 until count) {
            val base = i * FAT_ARCH_SIZE
            if (beU32(table, base) == want) return beU32(table, base + 8).toInt()
        }
        return null
    }

    /** This process's `cputype`, read off the main executable's own Mach-O header. */
    private fun processCpuType(): UInt? {
        val executable = dyldImageName(0) ?: return null
        val header = readBytes(executable, 0, MACH_HEADER_64_SIZE) ?: return null
        if (header.size < MACH_HEADER_64_SIZE || u32(header, 0) != MH_MAGIC_64) return null
        return u32(header, 4)
    }

    private fun isSystemPath(path: String): Boolean =
        path.startsWith("/usr/lib/") || path.startsWith("/System/")

    private fun u32(bytes: ByteArray, offset: Int): UInt =
        (bytes[offset].toUInt() and 0xFFu) or
            ((bytes[offset + 1].toUInt() and 0xFFu) shl 8) or
            ((bytes[offset + 2].toUInt() and 0xFFu) shl 16) or
            ((bytes[offset + 3].toUInt() and 0xFFu) shl 24)

    /** Big-endian read, for the FAT header and its arch table. */
    private fun beU32(bytes: ByteArray, offset: Int): UInt =
        ((bytes[offset].toUInt() and 0xFFu) shl 24) or
            ((bytes[offset + 1].toUInt() and 0xFFu) shl 16) or
            ((bytes[offset + 2].toUInt() and 0xFFu) shl 8) or
            (bytes[offset + 3].toUInt() and 0xFFu)

    private fun cString(bytes: ByteArray, from: Int, until: Int): String {
        var end = from
        while (end < until && bytes[end] != 0.toByte()) end++
        return bytes.decodeToString(from, end)
    }

    private fun readBytes(path: String, offset: Int, count: Int): ByteArray? {
        if (count <= 0) return ByteArray(0)
        val file = fopen(path, "rb") ?: return null
        try {
            if (offset > 0 && fseek(file, offset.convert(), SEEK_SET) != 0) return null
            val buffer = ByteArray(count)
            val read = buffer.usePinned { pinned ->
                fread(pinned.addressOf(0), 1.convert(), count.convert(), file).toInt()
            }
            return if (read <= 0) null else if (read == count) buffer else buffer.copyOf(read)
        } finally {
            fclose(file)
        }
    }
}

/**
 * The result of [HotSwanNativeDelta.load]. A refusal always leaves the composition as it was; for
 * an unrelocated image, the entry was never called.
 */
sealed interface HotSwanDeltaOutcome {

    /**
     * [blocks] compiled bodies were installed by the delta's entry from the image at [imagePath].
     *
     * @property keys the keys whose block object changed while the entry ran (added or replaced).
     *   The delivery contract watches them so a delta reverted by the slot gate or containment is
     *   not acked `delta-installed`. A block another writer installs meanwhile is watched too,
     *   which only errs toward not claiming success.
     */
    data class Installed(
        val blocks: Int,
        val imagePath: String,
        val keys: Set<Int> = emptySet(),
    ) : HotSwanDeltaOutcome

    /**
     * Nothing was installed. [reason] explains why for the device log, and [cause] says the same
     * for machines (see [HotSwanDeltaRefusal]).
     */
    data class Refused(val reason: String, val cause: HotSwanDeltaRefusal) : HotSwanDeltaOutcome
}

/**
 * Why a delta was refused, in machine-readable form for the delivery contract, which turns an
 * outcome into one ack token for the host; dispatching on the prose reason would couple the wire to
 * a sentence. Finer than the ack vocabulary: [DLOPEN_FAILED] and [ENTRY_MISSING] share one ack
 * token (as the `.framework` path folds a failed `dlopen` into `entry-missing`), but stay distinct
 * here for the log.
 */
enum class HotSwanDeltaRefusal {

    /** [HotSwanNativeBlocks.enabled] is clear, so nothing was opened. */
    FLAG_OFF,

    /** This exact path is already mapped; a delta path must be unique per push. */
    ALREADY_LOADED,

    /** Not a delta: unreadable, wrong magic, not `MH_DYLIB`, truncated, or no dependencies. */
    MALFORMED,

    /**
     * The image names absolute dependencies this process has not loaded (caught before `dlopen`),
     * or opening it added more than one image (caught before the entry was called). Either way it
     * would have brought a second copy of the Kotlin world.
     */
    UNRELOCATED,

    /** `dlopen` itself failed; the file never became an image. */
    DLOPEN_FAILED,

    /** The image loaded and carries no [HotSwanNativeDelta.ENTRY_SYMBOL] export. */
    ENTRY_MISSING,

    /** The entry was called and threw. */
    ENTRY_THREW,

    /** The entry ran and installed no blocks: every `installNative` call in it was refused. */
    ZERO_INSTALL,
}
