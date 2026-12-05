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

import com.skydoves.compose.hotswan.protocol.BaselineFileName

/**
 * Platform-agnostic source of the interpreter baseline `.class` bytes.
 *
 * The baseline is the compiler-emitted bytecode the runtime registers so an instrumented app runs
 * (every `Interpreter.dispatch(...)` stub resolves): on Android each class when the app first runs it,
 * on desktop all of them at launch. On Android it ships in the APK under
 * `assets/[BaselineClassNaming.CLASSES_DIR]/` and is read through `AssetManager`
 * ([AssetManagerBytesSource]); on desktop it ships as classpath resources under the same relative path
 * ([ClasspathBytesSource]). This interface keeps the bootstrap code free of platform APIs.
 */
public interface ClassBytesSource {
  /**
   * Every baseline class, as raw bytes. Empty when no module contributed a baseline (the runtime is
   * present but nothing was instrumented).
   */
  public fun loadAll(): List<ByteArray>

  /**
   * One baseline class by JVM internal name (for example `com/skydoves/FooKt$Bar$1`), or null if
   * absent. Used to register a single class on demand.
   */
  public fun loadOne(internalName: String): ByteArray?

  /**
   * The internal names of all baseline classes, from a listing or index with no byte reads, so it is
   * cheap on the main thread. Lets an on-demand miss for a native class skip a pointless [loadOne].
   */
  public fun listNames(): Set<String>
}

/**
 * Naming convention shared by every [ClassBytesSource]: each baseline class is stored flat under
 * [CLASSES_DIR], named by its dotted FQN with `$` kept, plus [BYTES_SUFFIX]
 * (`com/skydoves/Foo$m$1` to `com.skydoves.Foo$m$1.bytes`). FQNs are unique, so every module's
 * classes share one directory. The file name is cosmetic: `ClassTable.installOrSwapFromBytecode`
 * keys on the internal name in the constant pool.
 *
 * The suffix is `.bytes`, not `.class`, because tools special-case `.class` resources: AGP's
 * Java-resource merge drops them (leaving the index without any byte files, so every dispatch would
 * return type defaults), relocators try to rewrite them, and IDE indexers treat them as classes.
 * Producers and consumers all derive names from here; never hardcode the suffix.
 */
@InternalHotSwanApi
public object BaselineClassNaming {
  /** Relative directory the `package<Variant>InterpAssets` task writes the baseline into. */
  public const val CLASSES_DIR: String = "hotswan-v2/classes"

  /**
   * Extension of one flattened baseline entry. Not `.class`: see the class KDoc.
   */
  public const val BYTES_SUFFIX: String = BaselineFileName.SUFFIX

  /**
   * Classpath path of the baseline index (one internal name per line), written next to
   * [CLASSES_DIR] by the desktop packaging task. [ClasspathBytesSource] cannot list resources inside a
   * jar, so it enumerates from this index; Android's `AssetManager` can list directories and ignores
   * it.
   */
  public const val INDEX_RESOURCE_PATH: String = "hotswan-v2/classes.index"

  /**
   * `com/skydoves/Foo$m$1` → `com.skydoves.Foo$m$1.bytes`; a name too long for a file system is shortened with a
   * hash. See [BaselineFileName], which the packaging tasks call too.
   */
  public fun internalNameToFileName(internalName: String): String = BaselineFileName.of(internalName)

  /**
   * `com.skydoves.Foo$m$1.bytes` → `com/skydoves/Foo$m$1`, or null if not a baseline entry name or a shortened one,
   * whose name only its bytes carry ([internalNameOf]).
   */
  public fun fileNameToInternalName(fileName: String): String? = BaselineFileName.internalNameOrNull(fileName)

  /** Whether [fileName] is a baseline entry, shortened or not. */
  public fun isEntryFileName(fileName: String): Boolean = BaselineFileName.isEntry(fileName)

  /** The internal name of entry [fileName], reading [readBytes] only for a shortened name. */
  public fun internalNameOf(fileName: String, readBytes: () -> ByteArray?): String? =
    BaselineFileName.internalNameOf(fileName, readBytes)
}
