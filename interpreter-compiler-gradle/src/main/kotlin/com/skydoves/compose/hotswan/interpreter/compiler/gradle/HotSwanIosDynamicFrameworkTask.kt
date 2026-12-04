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

import org.gradle.api.GradleException
import org.gradle.api.Task
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.specs.Spec
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Links the app's Kotlin framework as a dynamic framework that consumes the app's own module from `app/` and
 * the whole closure from `deps/`, replacing KGP's `-Xinclude=`d static framework in place.
 *
 * Writing over KGP's own `linkDebugFramework…` output directory is what makes the topology need no Xcode
 * project change: the consumer's build phase already calls `embedAndSignAppleFrameworkForXcode`, which copies
 * whatever framework sits there. The result loads the cache closure via `LC_LOAD_DYLIB`s that
 * [HotSwanIosDynamicCachePackageTask] then relocates.
 *
 * [outputFramework] is another task's declared output, so it cannot be this one's (two tasks declaring the
 * same directory are both permanently out of date). Without an output a task is never `UP-TO-DATE`, so
 * up-to-dateness is answered here: Gradle decides the declared inputs ([klibFiles], [appKlibFiles],
 * [exportedKlibs], [extraCompilerArguments]), and [relinkReason] answers for the `@Internal` half Gradle cannot
 * see: the cache closure, the generated stubs, and the framework itself.
 *
 * Skipping also matters for KGP's link task: this relink makes that task's output "changed", so relinking
 * unconditionally would make the two alternate forever on a no-op build.
 */
@DisableCachingByDefault(because = "Writes into KGP's link output directory, which is another task's declared output, so it declares none of its own")
public abstract class HotSwanIosDynamicFrameworkTask : HotSwanIosNativeCacheTask() {

  init {
    // A named class, not a lambda: this Spec is serialized into the configuration cache entry.
    outputs.upToDateWhen(DeliveredFrameworkIsStillOurs())
  }

  /** Where `<baseName>.framework` is written, normally KGP's own binary output directory. */
  @get:Internal
  public abstract val outputFramework: DirectoryProperty

  /**
   * Klibs whose public API must appear on the framework's ObjC surface, i.e. the binary's resolved
   * `export` configuration. HotSwan's own iOS runtime is on it, which is how the container factory
   * reaches Swift.
   */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.ABSOLUTE)
  public abstract val exportedKlibs: ConfigurableFileCollection

  /** Extra `konanc` arguments, e.g. the consumer's `-Xbinary=` options. */
  @get:Input
  @get:Optional
  public abstract val extraCompilerArguments: ListProperty<String>

  @TaskAction
  public fun linkFramework() {
    // Skip by name, never fail, as [HotSwanIosDynamicCacheTask.buildCaches] does: `newDriver()` refuses with
    // [IosDynamicCacheUnavailable] for a module that legitimately has no linkable topology (no klib, no readable
    // `unique_name`, an incomplete closure, or no derivable Kotlin/Native distribution), and this task is
    // registered on every module. The reason text is a complete sentence.
    val driver = try {
      newDriver()
    } catch (unavailable: IosDynamicCacheUnavailable) {
      logger.lifecycle("HotSwan iOS: no reload-delta topology for this module — ${unavailable.reason}")
      // Do not record a delivery: the stamp is how the next build tells HotSwan's framework from KGP's.
      return
    }
    val framework = outputFramework.get().asFile
    val outcome = driver.linkFramework(
      outputFramework = framework,
      exportedKlibs = exportedKlibs.files.filter { it.exists() }.sortedBy { it.path },
      placeholderSource = File(temporaryDir, "hotswan-framework-placeholder.kt"),
      extraArguments = extraCompilerArguments.getOrElse(emptyList()),
      // The undo log for the swap, and the one fact the driver cannot work out itself: whether the framework in
      // KGP's output directory right now is one HotSwan recorded delivering.
      ordinary = IosOrdinaryFramework(
        shadow = iosOrdinaryFrameworkShadow(cacheRoot.get().asFile, framework.name),
        outputIsHotSwansOwn = frameworkIsHotSwansOwn(framework),
      ),
    )
    when (outcome) {
      is IosDynamicCacheDriver.FrameworkLink.Linked -> recordDelivery()
      // Degrade, never fail. The degrade is transactional: the driver either never displaced the ordinary
      // framework or has put it back. Failing would break the developer's Xcode build over a reload feature.
      // Dropping the stamp is required: it is how the next build, and the packaging task in this one, tell
      // HotSwan's framework from KGP's.
      is IosDynamicCacheDriver.FrameworkLink.Refused -> {
        stampFile().delete()
        logger.warn(
          "hotswan-ios: the reload delta topology is OFF for this build — ${outcome.reason}\n" +
            "  Your app is unaffected: " +
            (
              if (outcome.restoredOrdinaryFramework) {
                "the ordinary ${framework.name} has been put back where the reload topology had " +
                  "replaced it, so it builds against that"
              } else {
                "it builds against the ordinary framework"
              }
              ) +
            ", and hot reload falls back to the full warm restart.",
        )
      }
      // The one arm that may not degrade: what is on disk is HotSwan's own dynamic framework from an earlier
      // build, there is no ordinary one to hand back, and shipping it means a green build and an app that dies at
      // launch. It is removed so the next build links the ordinary framework and succeeds.
      is IosDynamicCacheDriver.FrameworkLink.Unrecoverable -> {
        framework.deleteRecursively()
        stampFile().delete()
        throw GradleException(iosStrandedDynamicFrameworkFailure(framework.name, outcome.reason))
      }
    }
  }

  /**
   * Records the framework just linked, so the next build can tell it apart from one KGP's own link task wrote
   * over it. The counterpart of [relinkReason].
   */
  internal fun recordDelivery() {
    val framework = outputFramework.get().asFile
    IosDeliveredArtifacts.write(
      stampFile(),
      IosDeliveredArtifacts.Stamp(
        inputs = untrackedInputFingerprint(),
        delivered = IosDeliveredArtifacts.identitiesOf(listOf(frameworkBinary(framework))),
      ),
    )
  }

  /**
   * Why the framework has to be linked again, or `null` when the one on disk is still exactly the one this task
   * produced from these inputs.
   *
   * Every uncertainty is a reason to link: no stamp, a changed cache closure, a missing framework, or different
   * bytes. KGP's own link task writes a static `ar` archive to this path whenever it runs (and the Xcode build
   * runs it), so the Mach-O filetype is checked too, the same question
   * [IosDynamicFrameworkPackaging.nonDynamicFrameworkRefusal] refuses on.
   */
  internal fun relinkReason(): String? {
    val framework = outputFramework.orNull?.asFile ?: return "no output framework is configured"
    val binary = frameworkBinary(framework)
    IosDynamicFrameworkPackaging
      .nonDynamicFrameworkRefusal(IosDynamicFrameworkPackaging.machOHeaderOf(binary), framework.name)
      ?.let { return it }
    return IosDeliveredArtifacts.driftReason(
      stamp = IosDeliveredArtifacts.read(stampFile()),
      inputs = untrackedInputFingerprint(),
    )
  }

  /**
   * Whether the framework in KGP's output directory right now is HotSwan's rather than the ordinary one. Two
   * answers, combined, because each is wrong on its own.
   *
   * The delivery stamp is precise (it names the exact bytes), but it is absent in states that really occur: a
   * stamp from an older HotSwan stored elsewhere, a hand-cleaned `build/tmp`, a stamp deleted by an earlier
   * degrade. Treating a dynamic framework as "the ordinary one" would keep it aside to be handed back later.
   *
   * So the structural answer is checked too, needing no history: only a HotSwan framework loads dependencies out
   * of the dynamic-cache root; KGP's framework never has an `LC_LOAD_DYLIB` pointing there.
   *
   * Unreadable answers `true`, the safe direction on both sides of the call: a framework that cannot be shown to
   * be the ordinary one is not kept as one, and a refusal that cannot restore says so instead of degrading.
   */
  private fun frameworkIsHotSwansOwn(framework: File): Boolean {
    val binary = frameworkBinary(framework)
    if (!binary.isFile) return false
    if (IosDeliveredArtifacts.records(IosDeliveredArtifacts.read(stampFile()), binary)) return true
    return runCatching {
      val root = cacheRoot.get().asFile.path
      IosMachOTools.readImage(binary).loadCommands.any { it.startsWith(root) }
    }.getOrDefault(true)
  }

  private fun frameworkBinary(framework: File): File =
    File(framework, framework.name.removeSuffix(".framework"))

  internal fun stampFile(): File = iosDeliveredFrameworkStamp(cacheRoot.get().asFile)

  /**
   * Everything this link depends on that Gradle is not told about: the `@Internal` properties and the products
   * of the cache task.
   */
  private fun untrackedInputFingerprint(): String {
    val layout = IosDynamicCacheLayout(cacheRoot.get().asFile)
    return IosDeliveredArtifacts.fingerprint(
      buildList {
        add("target=${targetName.get()}")
        add("threads=${backendThreads.orNull}")
        add("konan=${konanHome.orNull?.asFile?.path}")
        add("output=${outputFramework.get().asFile.path}")
        add("args=${extraCompilerArguments.getOrElse(emptyList()).joinToString(" ")}")
        IosDeliveredArtifacts
          .identitiesOf(
            IosDynamicFrameworkPackaging.cacheDylibsOf(layout) +
              IosDynamicFrameworkPackaging.stubBinariesOf(stubFrameworkDir.orNull?.asFile),
          )
          .forEach { add(it.render()) }
      },
    )
  }

  /**
   * `outputs.upToDateWhen` is what makes a task with no declared outputs skippable: Gradle honours it, a change
   * in the declared inputs still wins, and it notices when the artifact itself is gone.
   */
  private class DeliveredFrameworkIsStillOurs : Spec<Task> {
    override fun isSatisfiedBy(task: Task): Boolean {
      val reason = (task as HotSwanIosDynamicFrameworkTask).relinkReason() ?: return true
      task.logger.info("HotSwan iOS: linking ${task.outputFramework.get().asFile.name} because $reason.")
      return false
    }
  }
}

/**
 * Where the framework delivery is recorded: under the topology's own cache root, not in either task's
 * `temporaryDir`.
 *
 * Two tasks read it: [HotSwanIosDynamicFrameworkTask] ("must this link run again?") and
 * [HotSwanIosDynamicCachePackageTask], which must know whether the framework it is about to ship a cache
 * closure for is the one the task ahead of it delivered. A task's `temporaryDir` is private to it, while
 * `cacheRoot` is shared by both, per target like the framework, and owned by HotSwan.
 */
internal fun iosDeliveredFrameworkStamp(cacheRoot: File): File =
  File(cacheRoot, "delivered-framework.stamp")

/**
 * Where [IosOrdinaryFramework] keeps the framework KGP linked while HotSwan's dynamic one occupies the
 * output directory.
 *
 * Under `cacheRoot` and not beside the output: that directory is KGP's link task's declared output, and anything
 * of HotSwan's inside it would make Gradle see that task's output as changed on every build.
 */
internal fun iosOrdinaryFrameworkShadow(cacheRoot: File, frameworkName: String): File =
  File(File(cacheRoot, "ordinary-framework"), frameworkName)

/**
 * The message for the one framework-link failure that may not degrade.
 *
 * Degrading is only safe while what is left on disk is what the ordinary build would have produced. When the
 * link refuses and the framework in KGP's output directory is HotSwan's own from an earlier build, it loads its
 * cache closure by `@rpath/hotswan-caches/…`, and the build that was supposed to produce that closure just
 * refused. Shipping it would build green and `dyld` would kill the app at launch with `Library not loaded`
 * ([iosBundlePackagingFailure] makes the same judgement at the packaging site).
 *
 * This failure is self-healing: the stranded framework is deleted before this is thrown, so KGP's link task
 * relinks the ordinary framework on the next build.
 */
internal fun iosStrandedDynamicFrameworkFailure(frameworkName: String, reason: String): String =
  "HotSwan iOS: the reload delta topology could not be linked, and the $frameworkName left in the " +
    "build directory was HotSwan's own from an earlier build — $reason\n" +
    "  That framework loads its cache closure through `@rpath/hotswan-caches/…`, and this is the build " +
    "that was meant to produce that closure. Handing it to Xcode would build green and then kill the " +
    "app at launch with `Library not loaded`, so the build stops here instead — the one direction that " +
    "is not silently wrong.\n" +
    "  It has been removed, so the NEXT build links the ordinary framework and succeeds with the reload " +
    "tier simply off. To keep the tier off for good, put `hotswanIosDynamicCache=false` in " +
    "gradle.properties: your app then builds on the ordinary framework and hot reload falls back to the " +
    "full warm restart."
