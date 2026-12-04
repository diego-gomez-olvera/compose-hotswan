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

import java.io.File
import java.util.Properties
import java.util.zip.ZipFile

/** One klib in the closure: its `unique_name`, its file, and its direct `depends`. */
public data class IosKlibNode(
  val uniqueName: String,
  val file: File,
  val dependencies: List<String>,
)

/**
 * The Kotlin/Native klib closure a `konanc` dynamic-cache build is driven from, resolved out of Gradle.
 *
 * The natural Gradle source is the native compilation's `compileDependencyFiles`, which is a superset of what
 * `konanc` receives: besides the real `-library` klibs it holds every platform klib the Kotlin/Native
 * distribution ships for the target. Building a dynamic cache for all of them would cost several times what is
 * needed, so platform klibs are pulled in only where a manifest's `depends` reaches one.
 *
 * `compileDependencyFiles` may only be read at execution time: it maps through
 * `downloadKotlinNativeDistribution`, and querying it during configuration fails with
 * "Querying the mapped value of task … before task … has completed is not supported".
 *
 * `konanc` needs (a) caches built dependencies-first, because a cache records the bitcode dependencies of
 * everything it was built against, and (b) the transitive, not direct, `-l` set on every cache build: the
 * compiler's `CachedBitcodeDependenciesComputer` walks the whole reachable graph and reports
 * `Unknown library: <name>` when one is missing. [topologicalOrder] and [transitiveDependenciesOf] answer those
 * two questions.
 */
public class IosKlibClosure private constructor(
  /** Every resolved klib, keyed by `unique_name`, in a deterministic (sorted) iteration order. */
  public val nodes: Map<String, IosKlibNode>,
  /**
   * The [resolve] roots that carried no readable klib manifest, in the order they were given.
   *
   * A root is mandatory, while a [resolve] `libraries` entry is not: a native compile classpath legitimately
   * carries entries that are not klibs, so those are skipped silently. Skipping a root the same way would
   * produce a closure that looks complete but lacks the library the caller asked to build, failing deep inside
   * `konanc` or producing a cache that links and then misbehaves. So the drop is recorded and the caller
   * ([iosDynamicCacheDriver]) names it. Empty on every well-formed closure.
   */
  public val unreadableRoots: List<File> = emptyList(),
) {

  public val size: Int get() = nodes.size

  public operator fun get(uniqueName: String): IosKlibNode? = nodes[uniqueName]

  /** The `unique_name` the closure resolved for [klib], or `null` when it is not part of it. */
  public fun uniqueNameOf(klib: File): String? {
    val target = klib.absoluteFile.normalize().path
    return nodes.values.firstOrNull { it.file.absoluteFile.normalize().path == target }?.uniqueName
  }

  /**
   * Every klib reachable from [uniqueName] excluding itself, breadth-first: the `-l` set one cache build needs.
   */
  public fun transitiveDependenciesOf(uniqueName: String): List<String> {
    val out = mutableListOf<String>()
    val seen = mutableSetOf<String>()
    val queue = ArrayDeque(nodes[uniqueName]?.dependencies.orEmpty())
    while (queue.isNotEmpty()) {
      val next = queue.removeFirst()
      if (next == uniqueName || next in seen) continue
      val node = nodes[next] ?: continue
      seen += next
      out += next
      queue.addAll(node.dependencies)
    }
    return out
  }

  /** `-l <path>` pairs for [transitiveDependenciesOf]. */
  public fun libraryArgumentsOf(uniqueName: String): List<String> =
    transitiveDependenciesOf(uniqueName).flatMap { listOf("-l", nodes.getValue(it).file.path) }

  /** Dependencies-first build order over the whole closure. Cycles are broken, never thrown on. */
  public fun topologicalOrder(): List<String> {
    val out = mutableListOf<String>()
    val done = mutableSetOf<String>()
    val onStack = mutableSetOf<String>()
    fun visit(name: String) {
      if (name in done || name in onStack) return
      onStack += name
      nodes[name]?.dependencies?.forEach { if (it in nodes) visit(it) }
      onStack -= name
      done += name
      out += name
    }
    nodes.keys.sorted().forEach(::visit)
    return out
  }

  /**
   * [topologicalOrder] partitioned into levels that may be built concurrently: every member of level *k*
   * depends only on members of levels `< k`, so everything inside one level is independent.
   *
   * A cold closure is many sequential `konanc` invocations of several seconds each. Because caches must be
   * built dependencies-first, a naive `parallelStream()` over [topologicalOrder] is wrong, not merely racy;
   * levels give the same guarantee with parallelism.
   *
   * Shape guarantees, relied on by the caller and pinned by tests:
   *  - every name in [names] appears exactly once, and only names in [names];
   *  - concatenating the levels yields a valid dependencies-first order;
   *  - each level is sorted and levels are emitted in ascending order, so a build log is deterministic.
   *
   * Cycles are broken rather than thrown on, matching [topologicalOrder]: if a round makes no progress, the
   * remaining names are emitted as one final level in sorted order instead of hanging (a klib closure with a
   * cycle is already outside what `konanc` accepts). Pure.
   */
  public fun dependencyLevels(names: Collection<String> = nodes.keys): List<List<String>> {
    val remaining = names.filter { it in nodes }.toMutableSet()
    val levels = mutableListOf<List<String>>()
    while (remaining.isNotEmpty()) {
      // A dependency outside `names` can never be placed, so it must not hold its dependent back; only
      // in-closure deps this call is building are barriers.
      val ready = remaining.filter { name ->
        nodes.getValue(name).dependencies.none { it in remaining && it != name }
      }.sorted()
      if (ready.isEmpty()) {
        // No progress means a cycle among the survivors. Emit them together rather than looping forever.
        levels += remaining.sorted()
        break
      }
      levels += ready
      remaining -= ready.toSet()
    }
    return levels
  }

  /**
   * The Kotlin/Native distribution root the closure was resolved against, derived from the klibs that live
   * inside it (`<konanHome>/klib/common/stdlib`, `<konanHome>/klib/platform/<target>/<name>`). `null` when no
   * such entry is present.
   *
   * Deriving it beats guessing a `~/.konan/kotlin-native-prebuilt-<host>-<version>` path: it is the
   * distribution this Gradle build actually resolved, including a `kotlin.native.home` override. A `klib`
   * directory on the way up is not sufficient (a project output sits at
   * `build/classes/kotlin/<target>/main/klib/<name>`), so a candidate is accepted only when it holds the
   * compiler.
   */
  public fun konanHome(): File? = nodes.values
    .sortedBy { it.uniqueName }
    .firstNotNullOfOrNull { node -> distributionRootOf(node.file) }

  public companion object {
    /** Every klib the Kotlin/Native distribution ships for a target carries this name prefix. */
    public const val PLATFORM_UNIQUE_NAME_PREFIX: String = "org.jetbrains.kotlin.native.platform."

    private const val KLIB_DIR = "klib"
    private const val KONAN_COMPILER_PATH = "bin/konanc"
    private const val MANIFEST_ENTRY = "default/manifest"
    private const val UNIQUE_NAME_KEY = "unique_name"
    private const val DEPENDS_KEY = "depends"

    /** Is [uniqueName] one of the Kotlin/Native distribution's platform klibs? */
    public fun isPlatformLibrary(uniqueName: String): Boolean =
      uniqueName.startsWith(PLATFORM_UNIQUE_NAME_PREFIX)

    /**
     * The Kotlin/Native distribution [klib] lives in (the nearest enclosing `klib` directory whose parent
     * carries the compiler), or `null` for a klib that is not part of one.
     */
    public fun distributionRootOf(klib: File): File? {
      var dir: File? = klib.absoluteFile.normalize().parentFile
      while (dir != null) {
        val home = dir.parentFile
        if (dir.name == KLIB_DIR && home != null && File(home, KONAN_COMPILER_PATH).isFile) return home
        dir = dir.parentFile
      }
      return null
    }

    /**
     * A klib `default/manifest` as properties, for both shapes found on a native compile classpath: a zip-form
     * `*.klib` (published and cinterop libraries) and a directory-form klib (the distribution's platform
     * libraries and project outputs). Anything unreadable yields `null`, since a compile classpath
     * legitimately carries entries that are not klibs.
     *
     * `Properties.load` un-escapes the `\:` in `unique_name=org.jetbrains.compose.ui\:ui` and in every entry of
     * the whitespace-separated `depends` list.
     */
    public fun readManifest(klib: File): Properties? {
      val text: String? = when {
        !klib.exists() -> null
        klib.isDirectory -> File(klib, MANIFEST_ENTRY).takeIf { it.isFile }
          ?.let { runCatching { it.readText() }.getOrNull() }
        else -> runCatching {
          ZipFile(klib).use { zip ->
            zip.getEntry(MANIFEST_ENTRY)?.let { entry ->
              zip.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
            }
          }
        }.getOrNull()
      }
      val manifest = text ?: return null
      return runCatching { Properties().apply { load(manifest.reader()) } }.getOrNull()
    }

    /** The [IosKlibNode] for [klib], or `null` when it carries no readable `unique_name`. */
    public fun nodeOf(klib: File): IosKlibNode? {
      val manifest = readManifest(klib) ?: return null
      val uniqueName = manifest.getProperty(UNIQUE_NAME_KEY)?.trim()?.takeIf { it.isNotEmpty() }
        ?: return null
      val depends = manifest.getProperty(DEPENDS_KEY).orEmpty()
        .split(Regex("\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
      return IosKlibNode(uniqueName, klib.absoluteFile.normalize(), depends)
    }

    /**
     * Resolves the closure the cache builds need out of a Gradle-resolved klib set.
     *
     * @param libraries every candidate klib, typically the native compilation's `compileDependencyFiles`
     *   (a superset; see the class doc).
     * @param roots klibs that must be in the closure whatever their kind, such as the app's own module output.
     *   The non-platform entries of [libraries] are roots as well, so the result is the real `-library` set
     *   plus exactly the platform klibs it transitively reaches.
     *
     * The first entry wins when two files claim the same `unique_name` (a stale duplicate on the classpath
     * must not displace the live one), and [roots] are indexed first. A root without a readable manifest lands
     * in [unreadableRoots] instead of being skipped, so the caller can refuse by name.
     */
    public fun resolve(libraries: Iterable<File>, roots: Iterable<File> = emptyList()): IosKlibClosure {
      val index = LinkedHashMap<String, IosKlibNode>()
      val rootNames = LinkedHashSet<String>()
      val unreadableRoots = mutableListOf<File>()
      for (root in roots) {
        val node = nodeOf(root)
        if (node == null) {
          unreadableRoots += root.absoluteFile.normalize()
          continue
        }
        index.putIfAbsent(node.uniqueName, node)
        rootNames += node.uniqueName
      }
      for (library in libraries) {
        val node = nodeOf(library) ?: continue
        index.putIfAbsent(node.uniqueName, node)
        if (!isPlatformLibrary(node.uniqueName)) rootNames += node.uniqueName
      }

      val reachable = LinkedHashSet<String>()
      val queue = ArrayDeque(rootNames)
      while (queue.isNotEmpty()) {
        val name = queue.removeFirst()
        if (!reachable.add(name)) continue
        index[name]?.dependencies?.forEach { if (it in index) queue.addLast(it) }
      }
      val resolved = reachable.sorted().mapNotNull { index[it] }.associateBy { it.uniqueName }
      return IosKlibClosure(resolved, unreadableRoots)
    }

    /**
     * Every node's dependencies that are nowhere in the closure. A cache build with a missing transitive
     * dependency fails deep inside `konanc` with `Unknown library: <name>`, so naming the gap up front is worth
     * the walk.
     */
    public fun missingDependencies(closure: IosKlibClosure): Map<String, List<String>> =
      closure.nodes.values
        .associate { node -> node.uniqueName to node.dependencies.filter { it !in closure.nodes } }
        .filterValues { it.isNotEmpty() }

    /**
     * The native archives that implement a klib's cinterop stubs (the `.a` files under
     * `targets/<target>/included`), extracted out of a zip-form klib into [extractRoot] when needed.
     *
     * Under static caches these are only linked into the final binary. A dynamic cache is a real dylib that
     * links now, so a klib's own archives have to go into it, or its symbols are left to a flat-namespace
     * lookup nothing satisfies.
     */
    public fun includedArchives(klib: File, extractRoot: File): List<File> {
      if (!klib.exists()) return emptyList()
      if (klib.isDirectory) {
        return klib.walkTopDown()
          .filter { it.isFile && it.extension == "a" && it.parentFile?.name == "included" }
          .sortedBy { it.name }
          .toList()
      }
      val entries = runCatching {
        ZipFile(klib).use { zip ->
          zip.entries().asSequence()
            .filter { it.name.contains("/included/") && it.name.endsWith(".a") }
            .map { it.name }
            .sorted()
            .toList()
        }
      }.getOrDefault(emptyList())
      if (entries.isEmpty()) return emptyList()
      val out = File(extractRoot, klib.name + ".included")
      out.mkdirs()
      return runCatching {
        ZipFile(klib).use { zip ->
          entries.map { name ->
            val destination = File(out, name.substringAfterLast('/'))
            if (!destination.isFile) {
              zip.getInputStream(zip.getEntry(name)).use { input ->
                destination.outputStream().use { output -> input.copyTo(output) }
              }
            }
            destination
          }
        }
      }.getOrDefault(emptyList())
    }
  }
}
