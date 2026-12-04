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

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import platform.Foundation.NSLog
import platform.posix.Dl_info
import platform.posix.dladdr
import platform.posix.getenv

/**
 * Reload diagnostics tracer, off unless `HOTSWAN_DIAG` is set in the process environment.
 *
 * Kotlin/Native links closed-world, so a warm-restart framework carries its own copy of every
 * Kotlin `object`, including [HotSwanBlocks] and [HotSwanReloadServer]. After a warm restart the
 * process holds two live images, and a socket push can be accepted by one image's registry while
 * the visible composition consults the other's. Every line therefore carries `image=<token>`, so
 * whether an install and a consult happened in the same image can be read off two lines. `install`,
 * `consult`, `composition`, `container`, `entry` and `server` lines cover where blocks land and
 * which image builds and hosts the UI.
 *
 * When disabled, each call site costs one volatile read; [imagePath] and [imageToken] are computed
 * lazily on the first emitted line.
 *
 * Enable with `HOTSWAN_DIAG=1` in the app's environment (read once):
 *  - simulator: `SIMCTL_CHILD_HOTSWAN_DIAG=1 xcrun simctl launch --console <udid> <bundleId>`
 *  - Xcode: Scheme ▸ Run ▸ Arguments ▸ Environment Variables.
 * The C environment is shared by every image in the process, so a reload image sees the same flag.
 *
 * Lines go out through single-argument `NSLog` with `%` escaped (see [write]). Nothing here takes
 * part in a reload decision; [logUnconditional] is the shared writer for shipping runtime lines.
 */
object HotSwanReloadDiag {

    /**
     * Whether the tracer emits, initialised once from [HOTSWAN_DIAG_ENV] (see
     * [hotSwanDiagFlagEnabled]). Writable for tests; production never assigns it.
     */
    @Volatile
    var enabled: Boolean = hotSwanDiagFlagEnabled(hotSwanDiagEnvValue())

    @Volatile
    private var sinkRef: ((String) -> Unit)? = null

    /**
     * Where lines go: `null` means `NSLog`. Tests install a collector, and a host may route the
     * stream elsewhere. The sink receives the raw line; `%` escaping applies only to `NSLog`.
     * Assigning re-arms the image banner, so a newly attached sink sees the token explained before
     * its first line.
     */
    var sink: ((String) -> Unit)?
        get() = sinkRef
        set(value) {
            sinkRef = value
            announced = false
        }

    @Volatile
    private var cachedImagePath: String? = null

    @Volatile
    private var cachedImageToken: String? = null

    @Volatile
    private var announced: Boolean = false

    /**
     * Last stamped `consult` per funKey, so a recomposing screen logs only transitions.
     * Copy-on-write behind an [AtomicReference] like [HotSwanBlocks.blocks].
     */
    private val consultStamps = AtomicReference<Map<Int, Long>>(emptyMap())

    /**
     * The Mach-O image this code was linked into (`dladdr` on an anchor in this module), or
     * `"<unknown-image>"`. Correct whatever the packaging (main executable, `<App>.debug.dylib`,
     * embedded or reload framework). Cached after first use.
     */
    val imagePath: String
        get() = cachedImagePath ?: (hotSwanDiagOwnImagePath() ?: "<unknown-image>").also { cachedImagePath = it }

    /**
     * `<identity>@<image file name>`, stamped on every line. The identity hash of this object
     * differs between the base image and a reload image even when their file names match, since
     * each image has its own instance.
     */
    val imageToken: String
        get() = cachedImageToken
            ?: "${hotSwanDiagHex(hashCode())}@${imagePath.substringAfterLast('/')}".also { cachedImageToken = it }

    /** `HOTSWAN DIAG <event> image=<token> <body>`. No-op unless [enabled]. */
    fun log(event: String, body: String) {
        if (!enabled) return
        emit(event, body)
    }

    /**
     * `HOTSWAN DIAG install image=<t> funKey=<k> accepted=<b> blocksIdentity=<h> generationBefore=<n>
     * generationAfter=<n> installedKeys=<n> vpc=<n> ops=<n>`
     *
     * Emitted by [HotSwanBlocks.install] for every outcome. Compare `blocksIdentity` with the
     * `consult` line's to see whether the composition reads the same registry.
     */
    fun logInstall(
        key: Int,
        accepted: Boolean,
        blocksIdentity: Int,
        generationBefore: Int,
        generationAfter: Int,
        installedKeys: Int,
        valueParamCount: Int,
        opCount: Int,
    ) {
        if (!enabled) return
        emit(
            "install",
            "funKey=$key accepted=$accepted blocksIdentity=${hotSwanDiagHex(blocksIdentity)} " +
                "generationBefore=$generationBefore generationAfter=$generationAfter " +
                "installedKeys=$installedKeys vpc=$valueParamCount ops=$opCount",
        )
    }

    /**
     * `HOTSWAN DIAG consult image=<t> funKey=<k> blocksIdentity=<h> generation=<n> hit=<installed|
     * baseline> via=<blockFor|consultValue>`
     *
     * Emitted by [HotSwanBlocks.blockFor] and [HotSwanBlocks.consultValue] at most once per
     * (funKey, generation, hit). An install with `generationAfter=N` never followed by a consult at
     * `generation=N` with the same `blocksIdentity` means the composition never read that install.
     */
    fun logConsultOnce(key: Int, blocksIdentity: Int, generation: Int, installed: Boolean, via: String) {
        if (!enabled) return
        // The hit bit matters because `clear()` drops blocks without bumping generations.
        val stamp = (generation.toLong() shl 1) or (if (installed) 1L else 0L)
        while (true) {
            val cur = consultStamps.load()
            if (cur[key] == stamp) return
            if (consultStamps.compareAndSet(cur, cur + (key to stamp))) break
        }
        emit(
            "consult",
            "funKey=$key blocksIdentity=${hotSwanDiagHex(blocksIdentity)} generation=$generation " +
                "hit=${if (installed) "installed" else "baseline"} via=$via",
        )
    }

    /**
     * `HOTSWAN DIAG gate image=<t> funKey=<k> verdict=<accept|revert> reason=<r>`: the slot-shape
     * gate's post-settle verdict ([HotSwanBlocks.finishReloadGate]).
     */
    fun logGate(key: Int, accepted: Boolean, reason: String) {
        if (!enabled) return
        emit("gate", "funKey=$key verdict=${if (accepted) "accept" else "revert"} reason=$reason")
    }

    /**
     * `HOTSWAN DIAG gate-shape image=<t> funKey=<k> <root=i/n divergeAt=x
     * baselineLen=n reloadedLen=n baseline=<types…> reloaded=<types…>>`
     *
     * One line per root group, emitted on both verdicts whenever the reloaded slot shape differs
     * from the baseline. It shows which slot moved, which separates a tolerated tail omission (see
     * `CompositionShape.ownSlotsAlignWith`) from real corruption.
     */
    fun logGateShapeDiff(key: Int, accepted: Boolean, rootDiffs: List<String>) {
        if (!enabled) return
        val verdict = if (accepted) "accept" else "revert"
        if (rootDiffs.isEmpty()) {
            emit("gate-shape", "funKey=$key verdict=$verdict <no roots>")
            return
        }
        for (line in rootDiffs) emit("gate-shape", "funKey=$key verdict=$verdict $line")
    }

    /**
     * `HOTSWAN DIAG revert image=<t> funKey=<k> cause=<c> blocksIdentity=<h> generationAfter=<n>
     * installedKeys=<n>`: a key's block was dropped and its composable sent back to the compiled
     * baseline (gate mismatch or crash containment).
     */
    fun logRevert(key: Int, cause: String, blocksIdentity: Int, generationAfter: Int, installedKeys: Int) {
        if (!enabled) return
        emit(
            "revert",
            "funKey=$key cause=$cause blocksIdentity=${hotSwanDiagHex(blocksIdentity)} " +
                "generationAfter=$generationAfter installedKeys=$installedKeys",
        )
    }

    /**
     * Writes [line] regardless of [enabled], for runtime lines that must reach a default device log
     * because something the user asked for did not happen (a reload discarded by the state-safety
     * gate, or per-key crash containment in [HotSwanBlocks.revertToBaseline] and
     * [HotSwanBlocks.containInterpretedFailure]). Going through here keeps the `NSLog` escaping in
     * one place and makes the text assertable through [sink]. Not prefixed with `HOTSWAN DIAG`.
     */
    fun logUnconditional(line: String) {
        write(line)
    }

    /**
     * Drops the `consult` dedup stamps. Called from [HotSwanBlocks.clear], after which a stale
     * stamp would swallow the next run's first consult line.
     */
    internal fun clearConsultStamps() {
        consultStamps.store(emptyMap())
    }

    private fun emit(event: String, body: String) {
        // The banner precedes the first line, so every `image=<token>` can be traced to a binary.
        if (!announced) {
            announced = true
            write("HOTSWAN DIAG image image=$imageToken path=$imagePath")
        }
        write("HOTSWAN DIAG $event image=$imageToken $body")
    }

    private fun write(line: String) {
        val target = sinkRef
        // Single-arg NSLog with '%' escaped: NSLog parses its argument as a format string, and the
        // vararg form traps on Kotlin/Native.
        if (target == null) NSLog(line.replace("%", "%%")) else target(line)
    }
}

/**
 * The environment variable that arms [HotSwanReloadDiag]. Read from the C environment, which every
 * image in the process shares, so one setting arms both the base and the reload image.
 */
const val HOTSWAN_DIAG_ENV: String = "HOTSWAN_DIAG"

/**
 * Whether [raw] (the `HOTSWAN_DIAG` value) turns tracing on. Absent, empty, `0`, `false`, `no` and
 * `off` are off; anything else is on.
 */
fun hotSwanDiagFlagEnabled(raw: String?): Boolean {
    val value = raw?.trim() ?: return false
    if (value.isEmpty()) return false
    return !value.equals("0", ignoreCase = true) &&
        !value.equals("false", ignoreCase = true) &&
        !value.equals("no", ignoreCase = true) &&
        !value.equals("off", ignoreCase = true)
}

/** The raw `HOTSWAN_DIAG` value from the process environment, or null when unset. */
private fun hotSwanDiagEnvValue(): String? = getenv(HOTSWAN_DIAG_ENV)?.toKString()

/** Unsigned hex, so an identity hash reads like an address. */
private fun hotSwanDiagHex(value: Int): String = "0x" + value.toUInt().toString(16)

/**
 * The Mach-O image this module was linked into, via `dladdr` on an anchor function. Derived here
 * rather than shared with the iOS module because this module holds [HotSwanBlocks], whose image is
 * the one being traced.
 */
private fun hotSwanDiagOwnImagePath(): String? = memScoped {
    val info = alloc<Dl_info>()
    if (dladdr(staticCFunction(::hotSwanDiagImageAnchor), info.ptr) == 0) return@memScoped null
    info.dli_fname?.toKString()
}

/** Address-only anchor for [hotSwanDiagOwnImagePath]; never called. */
private fun hotSwanDiagImageAnchor() = Unit
