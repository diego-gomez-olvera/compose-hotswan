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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.util.dump
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import java.security.MessageDigest

/**
 * What a module can put inside another module's bytecode, and therefore what a module-local push must
 * not silently leave behind.
 *
 * Rebuilding only the edited module is much cheaper than dragging the application module through the
 * reload (the app module's KSP re-runs on an upstream ABI change even when its own sources did not
 * move). But some of a module's code does not live in that module at runtime:
 *
 *  - an `inline` function is compiled into every call site, in whichever module the caller lives;
 *  - a `const val` is folded into every read of it.
 *
 * Change either and the downstream bytecode is stale. Pushing only the edited module would keep the old
 * copy running behind a successful reload.
 *
 * The surface maps a declaration's fully-qualified name to a hash of what gets copied downstream (an
 * inline function's body, a `const val`'s value). Two surfaces compare like this:
 *
 *  - identical, or only additions: [Verdict.MODULE_LOCAL_SAFE]. A declaration that did not exist
 *    cannot already be inlined anywhere.
 *  - anything changed or removed: [Verdict.DOWNSTREAM_AFFECTED], and the reload must also build and
 *    push the downstream modules.
 *
 * The unknown case is always [Verdict.DOWNSTREAM_AFFECTED]. A missing or unreadable surface is not
 * evidence of safety; like the emitted-class fingerprints, the fallback ships more, never less.
 */
internal object CrossModuleSurface {

  /**
   * Collect what this module can put in someone else's bytecode: every `inline` function's body and
   * every `const val`'s value, keyed by fully-qualified name.
   *
   * `private` declarations are collected too. They cannot be called downstream, but recording them is
   * free and keeps the gate correct without depending on the visibility rules.
   *
   * The hash is over the IR dump. If that text were unstable between two compiles of identical source,
   * the verdict would degrade to [Verdict.DOWNSTREAM_AFFECTED] (slower, never wrong);
   * `aSecondCompileOfTheSameSourceProducesTheSameSurface` guards against that.
   */
  @OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)
  fun surfaceOf(moduleFragment: IrModuleFragment): Map<String, String> {
    val out = sortedMapOf<String, String>()
    moduleFragment.transform(
      object : IrElementTransformerVoid() {
        override fun visitSimpleFunction(declaration: IrSimpleFunction): IrStatement {
          if (declaration.isInline) {
            declaration.fqNameWhenAvailable?.asString()?.let { name ->
              out[name] = hash(declaration.body?.dump().orEmpty())
            }
          }
          return super.visitSimpleFunction(declaration)
        }

        override fun visitProperty(declaration: IrProperty): IrStatement {
          if (declaration.isConst) {
            declaration.fqNameWhenAvailable?.asString()?.let { name ->
              out[name] = hash(declaration.backingField?.initializer?.expression?.dump().orEmpty())
            }
          }
          return super.visitProperty(declaration)
        }
      },
      null,
    )
    return out
  }

  private fun hash(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
      .joinToString("") { "%02x".format(it) }.take(32)

  /** The path tail relative to the module's `build/` dir, next to the other manifests. */
  const val RELATIVE_PATH: String = "generated/hotswan-v2/cross-module-surface.json"

  /**
   * `<module>/build/[RELATIVE_PATH]`, found by walking up from kotlinc's class-output directory to the
   * nearest `build` ancestor (the same walk as [LiteralKeyManifest.dirFor]).
   */
  fun outputFileFor(outputDirectory: java.io.File): java.io.File {
    var dir: java.io.File? = outputDirectory.absoluteFile
    while (dir != null) {
      if (dir.name == "build") return java.io.File(dir, RELATIVE_PATH)
      dir = dir.parentFile
    }
    return java.io.File(outputDirectory.absoluteFile, RELATIVE_PATH)
  }

  /** Bump only on an incompatible schema change. */
  const val SCHEMA_VERSION: Int = 1

  enum class Verdict {
    /** Nothing a downstream module could have inlined has changed. */
    MODULE_LOCAL_SAFE,

    /** Something inlinable changed or disappeared, so downstream bytecode may be stale. */
    DOWNSTREAM_AFFECTED,
  }

  /**
   * Compares the surface the app was last built with against the one this compile produced. A null
   * [committed] (nothing recorded) is [Verdict.DOWNSTREAM_AFFECTED]; see the class KDoc.
   */
  fun verdict(committed: Map<String, String>?, current: Map<String, String>): Verdict {
    if (committed == null) return Verdict.DOWNSTREAM_AFFECTED
    for ((name, hash) in committed) {
      val now = current[name] ?: return Verdict.DOWNSTREAM_AFFECTED
      if (now != hash) return Verdict.DOWNSTREAM_AFFECTED
    }
    return Verdict.MODULE_LOCAL_SAFE
  }

  /** The names that make [verdict] return [Verdict.DOWNSTREAM_AFFECTED], for the message only. */
  fun offenders(committed: Map<String, String>?, current: Map<String, String>): List<String> {
    if (committed == null) return emptyList()
    return committed.entries
      .filter { (name, hash) -> current[name] != hash }
      .map { (name, _) -> name }
      .sorted()
  }

  /** Serialize a surface. One line per entry so a diff of two builds is readable. */
  fun serialize(surface: Map<String, String>): String = buildString {
    append("{\n  \"schemaVersion\": ").append(SCHEMA_VERSION).append(",\n  \"surface\": {\n")
    val entries = surface.entries.sortedBy { it.key }
    entries.forEachIndexed { index, (name, hash) ->
      append("    \"").append(name).append("\": \"").append(hash).append('"')
      if (index != entries.lastIndex) append(',')
      append('\n')
    }
    append("  }\n}\n")
  }

  /** Parse what [serialize] wrote, or `null` for anything this cannot read. Never throws. */
  fun parse(text: String?): Map<String, String>? {
    if (text.isNullOrBlank()) return null
    return runCatching {
      val version = Regex("\"schemaVersion\"\\s*:\\s*(\\d+)").find(text)?.groupValues?.get(1)?.toInt()
      if (version != SCHEMA_VERSION) return null
      val body = text.substringAfter("\"surface\"", "").substringAfter('{', "").substringBeforeLast('}')
      Regex("\"([^\"]+)\"\\s*:\\s*\"([^\"]+)\"").findAll(body)
        .associate { it.groupValues[1] to it.groupValues[2] }
    }.getOrNull()
  }
}
