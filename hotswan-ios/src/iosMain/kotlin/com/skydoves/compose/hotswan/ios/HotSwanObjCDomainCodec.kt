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
@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.skydoves.compose.hotswan.ios

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.DoubleVar
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.ShortVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.Foundation.NSInvocation
import platform.Foundation.NSLog
import platform.Foundation.NSMethodSignature
import platform.Foundation.NSMutableArray
import platform.Foundation.NSValue
import platform.Foundation.pointerValue
import platform.Foundation.valueWithNonretainedObject
import platform.objc.sel_registerName
import platform.posix.RTLD_NOW
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.free

/** Log tag; device-log tooling filters on this string. */
private const val TAG = "HOTSWAN"

/**
 * Exists only so this image can learn its ObjC class-name prefix at runtime: Kotlin/Native exports
 * classes as `<prefix>Name`, and a reload framework's prefix is not known at compile time. Must
 * stay `public` (internal classes are not exported) and must not be renamed. If the prefix cannot
 * be derived, the image has no ObjC export surface and rung 2 reports itself unavailable.
 */
class HotSwanObjCPrefixMarker

// Raw ObjC runtime access through `dlsym`, not the `platform.objc` bindings: materialising a
// Kotlin/Native `ObjCClass` for an arbitrary class can message `NSProxy` subclasses or KVO shells
// and abort through `NSForwarding`. Raw pointers are messaged only once known safe.

private val globalHandle: COpaquePointer? by lazy { dlopen(null, RTLD_NOW) }

private fun sym(name: String): COpaquePointer? = dlsym(globalHandle, name)

private fun sel(name: String): COpaquePointer? = sel_registerName(name)?.reinterpret()

private fun msgId0() = sym("objc_msgSend")
    ?.reinterpret<CFunction<(COpaquePointer?, COpaquePointer?) -> COpaquePointer?>>()

private fun msgVoidId() = sym("objc_msgSend")
    ?.reinterpret<CFunction<(COpaquePointer?, COpaquePointer?, COpaquePointer?) -> Unit>>()

private fun msgIdIdx() = sym("objc_msgSend")
    ?.reinterpret<CFunction<(COpaquePointer?, COpaquePointer?, ULong) -> COpaquePointer?>>()

private fun msgULong0() = sym("objc_msgSend")
    ?.reinterpret<CFunction<(COpaquePointer?, COpaquePointer?) -> ULong>>()

private fun msgBoolId() = sym("objc_msgSend")
    ?.reinterpret<CFunction<(COpaquePointer?, COpaquePointer?, COpaquePointer?) -> Byte>>()

private fun msgByte0() = sym("objc_msgSend")
    ?.reinterpret<CFunction<(COpaquePointer?, COpaquePointer?) -> Byte>>()

private fun msgLongLong0() = sym("objc_msgSend")
    ?.reinterpret<CFunction<(COpaquePointer?, COpaquePointer?) -> Long>>()

private fun msgDouble0() = sym("objc_msgSend")
    ?.reinterpret<CFunction<(COpaquePointer?, COpaquePointer?) -> Double>>()

/**
 * `objc_getClass(name)`, then one message to the class: Kotlin/Native builds an exported class's
 * method list lazily, so `class_copyMethodList` reports nothing until the class is first messaged.
 */
private fun rawClass(name: String): COpaquePointer? {
    val f = sym("objc_getClass")?.reinterpret<CFunction<(CPointer<ByteVar>) -> COpaquePointer?>>()
        ?: return null
    val c = memScoped { f(name.cstr.ptr) } ?: return null
    msgId0()?.invoke(c, sel("class"))
    return c
}

private fun rawClassNameOf(p: COpaquePointer?): String? {
    if (p == null) return null
    val og = sym("object_getClass")?.reinterpret<CFunction<(COpaquePointer?) -> COpaquePointer?>>()
        ?: return null
    val cn = sym("class_getName")?.reinterpret<CFunction<(COpaquePointer?) -> CPointer<ByteVar>?>>()
        ?: return null
    return cn(og(p) ?: return null)?.toKString()
}

private fun methodNames(cls: COpaquePointer): List<String> {
    val cml = sym("class_copyMethodList")
        ?.reinterpret<CFunction<(COpaquePointer?, CPointer<UIntVar>) -> CPointer<COpaquePointerVar>?>>()
        ?: return emptyList()
    val mgn = sym("method_getName")?.reinterpret<CFunction<(COpaquePointer?) -> COpaquePointer?>>()
        ?: return emptyList()
    val sgn = sym("sel_getName")?.reinterpret<CFunction<(COpaquePointer?) -> CPointer<ByteVar>?>>()
        ?: return emptyList()
    val out = ArrayList<String>()
    memScoped {
        val n = alloc<UIntVar>()
        val list = cml(cls, n.ptr) ?: return out
        for (i in 0 until n.value.toInt()) {
            val m = list[i] ?: continue
            out += sgn(mgn(m))?.toKString() ?: continue
        }
        free(list)
    }
    return out
}

private fun hasClassMethod(cls: COpaquePointer, selector: String): Boolean {
    val gcm = sym("class_getClassMethod")
        ?.reinterpret<CFunction<(COpaquePointer?, COpaquePointer?) -> COpaquePointer?>>() ?: return false
    return gcm(cls, sel(selector)) != null
}

private fun typeEncoding(cls: COpaquePointer, selector: String): String? {
    val gim = sym("class_getInstanceMethod")
        ?.reinterpret<CFunction<(COpaquePointer?, COpaquePointer?) -> COpaquePointer?>>() ?: return null
    val mte = sym("method_getTypeEncoding")
        ?.reinterpret<CFunction<(COpaquePointer?) -> CPointer<ByteVar>?>>() ?: return null
    return mte(gim(cls, sel(selector)) ?: return null)?.toKString()
}

private fun isKindOf(p: COpaquePointer?, className: String): Boolean {
    val c = rawClass(className) ?: return false
    return (msgBoolId()?.invoke(p, sel("isKindOfClass:"), c) ?: 0).toInt() != 0
}

/**
 * `NSMethodSignature`s cached per type encoding. The C buffer is never freed because
 * `NSMethodSignature` is not documented to copy it; the set of encodings is small and fixed.
 */
private val signatureCache = LinkedHashMap<String, NSMethodSignature?>()

private fun signatureFor(encoding: String): NSMethodSignature? {
    // `containsKey`, not `getOrPut`, so unparseable (null) encodings are cached too.
    if (signatureCache.containsKey(encoding)) return signatureCache[encoding]
    val bytes = encoding.encodeToByteArray()
    val buf = nativeHeap.allocArray<ByteVar>(bytes.size + 1)
    for (i in bytes.indices) buf[i] = bytes[i]
    buf[bytes.size] = 0
    val sig = runCatching { NSMethodSignature.signatureWithObjCTypes(buf) }.getOrNull()
    signatureCache[encoding] = sig
    return sig
}

/** The ObjC `id` of a Kotlin object, without any Kotlin/Native-side conversion of the result. */
private fun objcPtr(any: Any?): COpaquePointer? =
    runCatching { NSValue.valueWithNonretainedObject(any).pointerValue }.getOrNull()

/** Converts a raw `id` into whatever this image's Kotlin runtime makes of it. */
private fun kotlinFrom(p: COpaquePointer?): Any? {
    if (p == null) return null
    val holder = NSMutableArray()
    msgVoidId()?.invoke(objcPtr(holder), sel("addObject:"), p) ?: return null
    return runCatching { holder.objectAtIndex(0uL) }.getOrNull()
}

// The recipe grammar (pure; unit-testable without the ObjC runtime):
//
//   n                                   null
//   i<int>;   q<long>;   d<double>;     signed integers / floating point
//   b<0|1>;                             boolean
//   s<len>;<chars>                      String
//   m<objCType><text>;                  a boxed number (a nullable Kotlin primitive)
//   e<len>;<stem><len>;<entry>          enum entry, by name (ordinals are not edit-stable)
//   a<count>;<node>*                    List / NSArray
//   k<len>;<stem><count>;(<len>;<field><node>)*   an object, by designated initializer + setters
//   o<len>;<stem>                       a Kotlin `object` singleton (`+shared`)
//
// Lengths are decimal and always terminated by ';', so the reader never guesses and a malformed
// recipe fails closed instead of reading past its own bounds.

/** Bounded, index-checked reader: a corrupt or truncated recipe must fail, never crash. */
internal class HotSwanRecipeReader(val s: String) {
    var i = 0

    fun ch(): Char? = if (i < s.length) s[i++] else null

    fun num(): String? {
        val j = s.indexOf(';', i)
        if (j < 0) return null
        val r = s.substring(i, j)
        i = j + 1
        return r
    }

    fun str(): String? {
        val n = num()?.toIntOrNull() ?: return null
        if (n < 0 || i + n > s.length) return null
        val r = s.substring(i, i + n)
        i += n
        return r
    }
}

internal fun StringBuilder.putRecipeStr(s: String) {
    append(s.length).append(';').append(s)
}

/**
 * Rung 2 of the domain ladder: Kotlin/Native's ObjC export used as a reflection surface.
 *
 * Every public class of a framework's own module is exported with a designated initializer
 * mirroring the primary constructor, a getter per property and a setter per `var`. The old image
 * writes a text recipe (class stem plus field values); the new image finds its own class with
 * `objc_getClass(<prefix><stem>)` and rebuilds the object through its own initializer, with no
 * `@Serializable`, codegen or registration.
 *
 * Only ObjC-exported classes qualify: classes from a non-exported dependency klib need
 * `export(project(...))` or `-Xexport-library`. Test executables expose no export surface, so under
 * unit tests this rung reports itself unavailable.
 */
internal object HotSwanObjCDomainCodec {

    /** Bounds recursion into a pathological object graph. */
    private const val MAX_DEPTH = 16

    /** Bounds one recipe, so a runaway graph cannot grow `hotswan_state.bin` without limit. */
    private const val MAX_RECIPE_CHARS = 256 * 1024

    private const val MARKER_SUFFIX = "HotSwanObjCPrefixMarker"

    private var prefixResolved = false
    private var prefix: String? = null

    /** This image's ObjC class-name prefix, or `null` without an export surface. Cached. */
    fun exportPrefix(): String? {
        if (prefixResolved) return prefix
        prefixResolved = true
        val name = rawClassNameOf(objcPtr(HotSwanObjCPrefixMarker()))
        // An empty prefix would make every Foundation object look like an exported Kotlin class
        // (`NSDate` would encode as a `k` node), so it means the marker was not exported.
        prefix = if (name != null && name.length > MARKER_SUFFIX.length && name.endsWith(MARKER_SUFFIX)) {
            name.dropLast(MARKER_SUFFIX.length)
        } else {
            NSLog(
                "$TAG domain: rung 2 (ObjC-export reflection) is UNAVAILABLE in this image " +
                    "(marker class reported as '$name'). Domain objects that are not @Serializable " +
                    "cannot cross a reload here; export the module's classes to Objective-C to enable it.",
            )
            null
        }
        return prefix
    }

    /** Why rung 2 refused [value], folded into the ladder's one-line refusal report. */
    fun refusalReason(value: Any): String {
        val p = exportPrefix() ?: return "this image has no ObjC export surface"
        val objcName = rawClassNameOf(objcPtr(value)) ?: return "no ObjC representation"
        if (!objcName.startsWith(p)) return "'$objcName' is not an exported class of this image"
        val cls = rawClass(objcName) ?: return "'$objcName' is not registered with the ObjC runtime"
        if (designatedInit(cls) == null && !hasClassMethod(cls, "shared")) {
            return "'$objcName' publishes no designated initializer (methods=${methodNames(cls).take(6)})"
        }
        return "a member of '$objcName' is not representable (a lambda or a live handle)"
    }

    /** The encode side: a codec for [value]'s class, or `null` when rung 2 cannot reach it. */
    fun codecFor(value: Any): HotSwanDomainCodec? {
        val p = exportPrefix() ?: return null
        val objcName = rawClassNameOf(objcPtr(value)) ?: return null
        if (!objcName.startsWith(p)) return null
        val stem = objcName.substring(p.length)
        val cls = rawClass(objcName) ?: return null
        if (designatedInit(cls) == null && !hasClassMethod(cls, "shared")) return null
        // Probe once: a class whose schema is published but whose contents are not representable (a
        // property holding a lambda) must be refused here, not half-encoded on the first save tick.
        if (recipeFor(value) == null) return null
        return codecForStem(stem)
    }

    /** The decode side: a codec for a recipe stem, or `null` when this image has no such class. */
    fun codecForStem(stem: String): HotSwanDomainCodec? {
        val p = exportPrefix() ?: return null
        rawClass(p + stem) ?: return null
        return HotSwanDomainCodec(
            typeId = stem,
            rung = RUNG_OBJC,
            encode = { recipeFor(it) ?: error("recipe unavailable for $stem") },
            decode = { fromRecipe(it) },
            source = stem,
        )
    }

    /** Decomposes [value] into a recipe, or `null` if any part is not representable. */
    fun recipeFor(value: Any): String? = autoreleasepool {
        val sb = StringBuilder()
        val ok = runCatching { encodeId(objcPtr(value), sb, 0) }.getOrElse { false }
        if (ok && sb.length <= MAX_RECIPE_CHARS) sb.toString() else null
    }

    /** Rebuilds an instance in this image from a recipe, or `null` when anything is missing. */
    fun fromRecipe(recipe: String): Any? = autoreleasepool {
        val keeper = NSMutableArray()
        val built = runCatching { decodeNode(HotSwanRecipeReader(recipe), keeper, 0) }.getOrNull()
        kotlinFrom(built)
    }

    // Encode.

    private fun encodeId(p: COpaquePointer?, out: StringBuilder, depth: Int): Boolean {
        if (depth > MAX_DEPTH || out.length > MAX_RECIPE_CHARS) return false
        if (p == null) { out.append('n'); return true }
        if (isKindOf(p, "NSString")) {
            val s = kotlinFrom(p) as? String ?: return false
            out.append('s'); out.putRecipeStr(s); return true
        }
        if (isKindOf(p, "NSNumber")) {
            // Only a nullable Kotlin primitive reaches this arm. Carry the box class's own stem
            // (`Int`, `Boolean`, ...) rather than `objCType`: Kotlin/Native converts a Foundation
            // `NSNumber` by `objCType` alone (`'c'` is ambiguous between `Byte` and `Boolean`), so
            // the far side rebuilds this image's own box class instead. A genuine Foundation
            // `NSNumber` is refused because its Kotlin type is unknown.
            val boxName = rawClassNameOf(p) ?: return false
            val pfx = exportPrefix() ?: return false
            if (!boxName.startsWith(pfx)) return false
            val stem = boxName.substring(pfx.length)
            val text = when (stem) {
                "Boolean" -> {
                    val f = msgByte0() ?: return false
                    if (f(p, sel("boolValue")).toInt() != 0) "1" else "0"
                }
                "Float", "Double" -> {
                    val f = msgDouble0() ?: return false
                    f(p, sel("doubleValue")).toString()
                }
                "Byte", "UByte", "Short", "UShort", "Int", "UInt", "Long", "ULong" -> {
                    val f = msgLongLong0() ?: return false
                    f(p, sel("longLongValue")).toString()
                }
                else -> return false
            }
            out.append('m'); out.putRecipeStr(stem); out.putRecipeStr(text)
            return true
        }
        if (isKindOf(p, "NSArray")) {
            val count = (msgULong0()?.invoke(p, sel("count")) ?: return false).toInt()
            out.append('a').append(count).append(';')
            for (k in 0 until count) {
                val e = msgIdIdx()?.invoke(p, sel("objectAtIndex:"), k.toULong())
                if (!encodeId(e, out, depth + 1)) return false
            }
            return true
        }
        val objcName = rawClassNameOf(p) ?: return false
        val p0 = exportPrefix() ?: return false
        if (!objcName.startsWith(p0)) return false
        val stem = objcName.substring(p0.length)
        // A Kotlin enum entry is carried by name, never by ordinal, so an edit that reorders the
        // entries cannot silently restore a different one.
        if (p0.isNotEmpty() && isKindOf(p, p0 + "KotlinEnum")) {
            val name = kotlinFrom(msgId0()?.invoke(p, sel("name"))) as? String ?: return false
            out.append('e'); out.putRecipeStr(stem); out.putRecipeStr(name); return true
        }
        val cls = rawClass(objcName) ?: return false
        // A Kotlin `object` (`+shared`) is carried as a bare stem, so the far side returns its own
        // singleton and `===` still holds; checked before the initializer lookup.
        if (hasClassMethod(cls, "shared")) { out.append('o'); out.putRecipeStr(stem); return true }
        // The method list is copied once per object and threaded through, because
        // `class_copyMethodList` allocates and this runs on every save tick.
        val methods = methodNames(cls)
        val init = designatedInit(methods) ?: return false
        val ctorParams = paramsOfInit(init)
        val fields = ctorParams + settableExtras(methods, ctorParams)
        out.append('k'); out.putRecipeStr(stem); out.append(fields.size).append(';')
        for (f in fields) {
            out.putRecipeStr(f)
            if (!encodeGetter(p, cls, methods, f, out, depth)) return false
        }
        return true
    }

    /**
     * The selector that reads property [name]. Kotlin/Native renames a property that collides with
     * an `NSObject` member (`description` becomes `description_`), and the unmangled selector would
     * return the `toString()` text instead.
     */
    private fun getterSelector(methods: List<String>, name: String): String =
        if (methods.contains(name + "_")) name + "_" else name

    private fun encodeGetter(
        p: COpaquePointer,
        cls: COpaquePointer,
        methods: List<String>,
        name: String,
        out: StringBuilder,
        depth: Int,
    ): Boolean {
        val selector = getterSelector(methods, name)
        val sig = signatureFor(typeEncoding(cls, selector) ?: return false) ?: return false
        val inv = NSInvocation.invocationWithMethodSignature(sig)
        inv.setSelector(sel_registerName(selector))
        return memScoped {
            val self = alloc<COpaquePointerVar>()
            self.value = p
            inv.setArgument(self.ptr, 0)
            inv.invoke()
            when (sig.methodReturnType?.toKString()?.firstOrNull()) {
                'i' -> {
                    val b = alloc<IntVar>(); inv.getReturnValue(b.ptr)
                    out.append('i').append(b.value).append(';'); true
                }
                'q', 'l' -> {
                    val b = alloc<LongVar>(); inv.getReturnValue(b.ptr)
                    out.append('q').append(b.value).append(';'); true
                }
                's' -> {
                    val b = alloc<ShortVar>(); inv.getReturnValue(b.ptr)
                    out.append('i').append(b.value).append(';'); true
                }
                'd' -> {
                    val b = alloc<DoubleVar>(); inv.getReturnValue(b.ptr)
                    out.append('d').append(b.value).append(';'); true
                }
                'f' -> {
                    val b = alloc<FloatVar>(); inv.getReturnValue(b.ptr)
                    out.append('d').append(b.value).append(';'); true
                }
                // `'B'` (C `bool`) is a Kotlin `Boolean` and `'c'` (`int8_t`) a Kotlin `Byte`. They
                // are distinguishable on arm64 and must not be grouped, or a `Byte` of 5 would
                // encode as `true` and restore as 1.
                'B' -> {
                    val b = alloc<ByteVar>(); inv.getReturnValue(b.ptr)
                    out.append('b').append(if (b.value.toInt() != 0) 1 else 0).append(';'); true
                }
                'c' -> {
                    val b = alloc<ByteVar>(); inv.getReturnValue(b.ptr)
                    out.append('i').append(b.value.toInt()).append(';'); true
                }
                '@' -> {
                    val b = alloc<COpaquePointerVar>(); inv.getReturnValue(b.ptr)
                    encodeId(b.value, out, depth + 1)
                }
                // Anything else (a struct return, a block, an unmapped primitive) is refused whole.
                else -> false
            }
        }
    }

    /** The initializer with the most parameters, which mirrors the primary constructor. */
    private fun designatedInit(methods: List<String>): String? =
        methods.filter { it.startsWith("initWith") && it.endsWith(":") }
            .maxByOrNull { s -> s.count { it == ':' } }

    private fun designatedInit(cls: COpaquePointer): String? = designatedInit(methodNames(cls))

    private fun paramsOfInit(init: String): List<String> =
        init.dropLast(1).split(':').mapIndexed { i, p ->
            if (i == 0) p.removePrefix("initWith").replaceFirstChar { c -> c.lowercaseChar() } else p
        }

    /**
     * `var` properties that are not constructor parameters (getter, possibly mangled, plus
     * `setX:`).
     */
    private fun settableExtras(methods: List<String>, ctorParams: List<String>): List<String> {
        val all = methods.toSet()
        return all.filter { it.startsWith("set") && it.endsWith(":") && it.count { c -> c == ':' } == 1 }
            .map { it.removePrefix("set").removeSuffix(":").replaceFirstChar { c -> c.lowercaseChar() } }
            .filter { it.isNotEmpty() && it !in ctorParams && (all.contains(it) || all.contains(it + "_")) }
            .sorted()
    }

    // Decode.

    /** One decoded recipe node: either a primitive (kept unboxed for `setArgument`) or an `id`. */
    private class Node(val tag: Char, val l: Long = 0, val d: Double = 0.0, val p: COpaquePointer? = null)

    private fun decodeNode(r: HotSwanRecipeReader, keeper: NSMutableArray, depth: Int): COpaquePointer? =
        decode(r, keeper, depth)?.p

    private fun decode(r: HotSwanRecipeReader, keeper: NSMutableArray, depth: Int): Node? {
        if (depth > MAX_DEPTH) return null
        return when (r.ch()) {
            'n' -> Node('n')
            'i' -> r.num()?.toLongOrNull()?.let { Node('i', it) }
            'q' -> r.num()?.toLongOrNull()?.let { Node('q', it) }
            'd' -> r.num()?.toDoubleOrNull()?.let { Node('d', d = it) }
            'b' -> r.num()?.toLongOrNull()?.let { Node('b', it) }
            's' -> r.str()?.let { Node('@', p = nsString(it, keeper)) }
            'm' -> {
                // Rebuild this image's own box class through its own `initWith<Kind>:`; see the
                // encode-side note for why a Foundation `NSNumber` would restore the wrong Kotlin
                // type.
                val stem = r.str() ?: return null
                val text = r.str() ?: return null
                val node = when (stem) {
                    "Boolean" -> Node('b', l = if (text == "1") 1L else 0L)
                    "Float", "Double" -> {
                        val d = text.toDoubleOrNull() ?: return null
                        Node('d', l = d.toLong(), d = d)
                    }
                    else -> {
                        val l = text.toLongOrNull() ?: return null
                        Node('q', l = l, d = l.toDouble())
                    }
                }
                constructBox(stem, node)?.let { Node('@', p = it) }
            }
            'e' -> {
                val stem = r.str() ?: return null
                val entry = r.str() ?: return null
                enumEntry(stem, entry)?.let { Node('@', p = it) }
            }
            'o' -> {
                val stem = r.str() ?: return null
                val cls = rawClass((exportPrefix() ?: return null) + stem) ?: return null
                msgId0()?.invoke(cls, sel("shared"))?.let { Node('@', p = it) }
            }
            'a' -> {
                // A negative count is refused, not treated as empty: `repeat(-1)` is a silent
                // no-op, so a corrupt recipe would restore an empty collection presented as real
                // state.
                val n = r.num()?.toIntOrNull()?.takeIf { it >= 0 && it <= MAX_RECIPE_CHARS } ?: return null
                val array = NSMutableArray()
                val arrayPtr = objcPtr(array) ?: return null
                val add = msgVoidId() ?: return null
                repeat(n) {
                    val e = decode(r, keeper, depth + 1) ?: return null
                    add(arrayPtr, sel("addObject:"), e.p ?: return null)
                }
                keeper.addObject(array)
                Node('@', p = arrayPtr)
            }
            'k' -> {
                val stem = r.str() ?: return null
                // Same fail-closed rule as the list arm: a negative field count would construct an
                // object from no fields and pass it off as restored state.
                val n = r.num()?.toIntOrNull()?.takeIf { it >= 0 && it <= MAX_RECIPE_CHARS } ?: return null
                val names = ArrayList<String>(n)
                val values = ArrayList<Node>(n)
                repeat(n) {
                    names += r.str() ?: return null
                    values += decode(r, keeper, depth + 1) ?: return null
                }
                construct(stem, names, values)?.let { Node('@', p = it) }
            }
            else -> null
        }
    }

    private fun nsString(s: String, keeper: NSMutableArray): COpaquePointer? {
        keeper.addObject(s)
        return msgIdIdx()?.invoke(objcPtr(keeper), sel("objectAtIndex:"), keeper.count - 1uL)
    }

    /** An enum entry of this image's own enum class, matched by name through `+entries`. */
    private fun enumEntry(stem: String, entry: String): COpaquePointer? {
        val cls = rawClass((exportPrefix() ?: return null) + stem) ?: return null
        val entries = msgId0()?.invoke(cls, sel("entries")) ?: return null
        val n = (msgULong0()?.invoke(entries, sel("count")) ?: return null).toInt()
        for (i in 0 until n) {
            val e = msgIdIdx()?.invoke(entries, sel("objectAtIndex:"), i.toULong()) ?: continue
            if (kotlinFrom(msgId0()?.invoke(e, sel("name"))) as? String == entry) return e
        }
        return null
    }

    /**
     * Rebuilds one of Kotlin/Native's primitive box classes through its own `initWith<Kind>:`, so
     * it unboxes to the declared Kotlin type. See the `'m'` note in [encodeId].
     */
    private fun constructBox(stem: String, node: Node): COpaquePointer? {
        val cls = rawClass((exportPrefix() ?: return null) + stem) ?: return null
        val init = designatedInit(cls) ?: return null
        return construct(stem, paramsOfInit(init), listOf(node))
    }

    /** Builds a genuine instance through this image's own compiled initializer. */
    private fun construct(stem: String, names: List<String>, values: List<Node>): COpaquePointer? {
        val cls = rawClass((exportPrefix() ?: return null) + stem) ?: return null
        val init = designatedInit(cls) ?: return null
        val ctorParams = paramsOfInit(init)
        val sig = signatureFor(typeEncoding(cls, init) ?: return null) ?: return null
        val instance = msgId0()?.invoke(cls, sel("alloc")) ?: return null
        val inv = NSInvocation.invocationWithMethodSignature(sig)
        inv.setSelector(sel_registerName(init))
        var result: COpaquePointer? = null
        memScoped {
            val self = alloc<COpaquePointerVar>()
            self.value = instance
            inv.setArgument(self.ptr, 0)
            ctorParams.forEachIndexed { i, param ->
                val at = names.indexOf(param)
                if (at < 0) return@memScoped
                val type = sig.getArgumentTypeAtIndex((i + 2).toULong())?.toKString() ?: return@memScoped
                if (!setArgument(inv, (i + 2).toLong(), type, values[at], this)) return@memScoped
            }
            inv.invoke()
            val ret = alloc<COpaquePointerVar>()
            inv.getReturnValue(ret.ptr)
            result = ret.value
        }
        val built = result ?: return null
        // Non-constructor `var`s go through their setters; a setter that cannot be driven leaves
        // that property at its default instead of failing the whole object.
        for (extra in names.filter { it !in ctorParams }) {
            val setter = "set" + extra.replaceFirstChar { it.uppercaseChar() } + ":"
            val ssig = signatureFor(typeEncoding(cls, setter) ?: continue) ?: continue
            val sinv = NSInvocation.invocationWithMethodSignature(ssig)
            sinv.setSelector(sel_registerName(setter))
            memScoped {
                val self = alloc<COpaquePointerVar>()
                self.value = built
                sinv.setArgument(self.ptr, 0)
                val type = ssig.getArgumentTypeAtIndex(2uL)?.toKString() ?: return@memScoped
                if (setArgument(sinv, 2, type, values[names.indexOf(extra)], this)) sinv.invoke()
            }
        }
        return built
    }

    /**
     * Whether a recipe node of kind [tag] may fill a parameter with ObjC encoding [type], so a
     * recipe written before a schema edit is refused instead of passing 0 or nil into the wrong
     * slot. Numeric kinds are accepted for any numeric parameter.
     */
    private fun argumentAccepts(type: Char, tag: Char): Boolean = when (type) {
        '@' -> tag == '@' || tag == 'n'
        'i', 'q', 'l', 's', 'd', 'f', 'B', 'c' -> tag == 'i' || tag == 'q' || tag == 'd' || tag == 'b'
        else -> false
    }

    private fun setArgument(inv: NSInvocation, index: Long, type: String, v: Node, scope: MemScope): Boolean {
        if (!argumentAccepts(type.firstOrNull() ?: return false, v.tag)) return false
        with(scope) {
            when (type.firstOrNull()) {
                'i' -> { val b = alloc<IntVar>(); b.value = v.l.toInt(); inv.setArgument(b.ptr, index) }
                'q', 'l' -> { val b = alloc<LongVar>(); b.value = v.l; inv.setArgument(b.ptr, index) }
                's' -> { val b = alloc<ShortVar>(); b.value = v.l.toShort(); inv.setArgument(b.ptr, index) }
                'd' -> { val b = alloc<DoubleVar>(); b.value = v.d; inv.setArgument(b.ptr, index) }
                'f' -> { val b = alloc<FloatVar>(); b.value = v.d.toFloat(); inv.setArgument(b.ptr, index) }
                'B', 'c' -> { val b = alloc<ByteVar>(); b.value = v.l.toByte(); inv.setArgument(b.ptr, index) }
                '@' -> { val b = alloc<COpaquePointerVar>(); b.value = v.p; inv.setArgument(b.ptr, index) }
                else -> return false
            }
        }
        return true
    }
}
