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

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Packages the iOS dynamic-cache topology into an `.app` bundle: embeds the dynamic Kotlin framework, ships the cache
 * closure beside it, rewrites every absolute `install_name` into a bundle-relative `@rpath`, verifies nothing still
 * points at a build directory, and signs nested code before the bundle.
 *
 * The other half, driving `konanc` from the Gradle-resolved klib closure, is [HotSwanIosDynamicCacheTask] and
 * [HotSwanIosDynamicFrameworkTask], whose outputs are this task's inputs. All three are registered together when the
 * dynamic-cache topology is on (`hotswanIosDynamicCache`, on by default).
 */
@DisableCachingByDefault(because = "Rewrites and re-signs the built .app bundle in place; the bundle is not a declared output")
public abstract class HotSwanIosDynamicCachePackageTask : DefaultTask() {

  /** Root of the three-directory layout: `deps/`, `app/`, `reload/`. */
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.ABSOLUTE)
  public abstract val cacheRoot: DirectoryProperty

  /** The dynamic `<name>.framework` produced against `app/` + `deps/`. */
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.ABSOLUTE)
  public abstract val frameworkDirectory: DirectoryProperty

  /** The built `<App>.app` to package into, modified in place. */
  @get:Internal
  public abstract val appBundle: DirectoryProperty

  /**
   * Whether this task was named on the command line or reached as a finalizer, which decides whether a missing `.app`
   * is a failure or a skip (see [IosDynamicFrameworkPackaging.packageTaskRequestedByName]). Computed from
   * `startParameter.taskNames` at configuration, which the configuration cache already keys on, as a plain `Boolean`.
   */
  @get:Input
  @get:Optional
  public abstract val requestedByName: Property<Boolean>

  /**
   * Xcode splits an app into a thin launcher plus `<App>.debug.dylib`. When present it is re-signed after the nested
   * code and before the bundle seal. When unset the bundle is searched for one: `dyld` rejects a re-linked but unsigned
   * debug dylib with "Trying to load an unsigned library", and signing the bundle alone does not fix it.
   */
  @get:Internal
  public abstract val appDebugDylib: RegularFileProperty

  /**
   * The generated host-framework stubs a cache build linked against. Their binaries ship inside the bundle alongside
   * the caches; see [IosDynamicFrameworkPackaging.stubBinariesOf].
   */
  @get:Internal
  public abstract val stubFrameworkDir: DirectoryProperty

  /** Sub-directory of `Frameworks` the cache closure ships in. */
  @get:Input
  @get:Optional
  public abstract val cacheSubdirectory: Property<String>

  /** Codesign identity; `-` is the ad-hoc identity the simulator accepts. */
  @get:Input
  @get:Optional
  public abstract val signingIdentity: Property<String>

  /**
   * Xcode's own environment, so the developer does not have to name the `.app`.
   *
   * `BUILT_PRODUCTS_DIR` + `WRAPPER_NAME` are exported to every build phase, and the `Compile Kotlin` phase runs Gradle
   * as a child process, so when this task is reached from that phase the bundle path is known. Injected as a property
   * rather than read from `System.getenv()` so the resolution is a testable pure function
   * ([IosDynamicFrameworkPackaging.xcodeAppBundleOrNull]). `@Internal`: this task mutates a bundle with no tracked
   * output.
   */
  @get:Internal
  public abstract val buildEnvironment: MapProperty<String, String>

  /**
   * Turns the reload-delta tier off for this build and says why, without failing it.
   *
   * `lifecycle`, not `warn`: this is an Xcode build's own log, Xcode does not pass `-q`, and the developer needs to see
   * the message when it applies. Skipping is safe because nothing downstream pretends the tier is on.
   */
  private fun tierOff(reason: String) {
    logger.lifecycle(
      "HotSwan iOS: the reload delta tier is OFF for this build — $reason.\n" +
        "  Your app is unaffected and hot reload still works through the full warm restart. If this is " +
        "the first build after enabling the topology, build once more: Xcode has to relink the app " +
        "against the dynamic framework this build just produced.",
    )
  }

  /**
   * No `.app` could be resolved: a named skip for a build that never asked for this task, and an instructive failure
   * for one that did (see [IosDynamicFrameworkPackaging.packageTaskRequestedByName]).
   *
   * Worded like the sibling `not packaging the dynamic cache closure` skip rather than like [tierOff], whose
   * "build once more" remedy is about Xcode relinking and would be wrong here.
   */
  private fun noAppBundle() {
    val howToName = "To package from the command line, run this task by name with " +
      "-P$PROP_IOS_APP_BUNDLE=<absolute path to YourApp.app>."
    if (requestedByName.getOrElse(false)) {
      throw GradleException(
        "HotSwan iOS: no app bundle to package into. Inside Xcode this is taken from BUILT_PRODUCTS_DIR " +
          "/ WRAPPER_NAME automatically; from the command line, pass " +
          "-P$PROP_IOS_APP_BUNDLE=<absolute path to YourApp.app>.",
      )
    }
    logger.lifecycle(
      "HotSwan iOS: not packaging the dynamic cache closure — this build did not come from Xcode, so " +
        "there is no `.app` to package into (BUILT_PRODUCTS_DIR / WRAPPER_NAME are Xcode's own, and " +
        "nothing exported them) and this task was not asked for by name.\n" +
        "  Your build and your app are unaffected: the fast delta tier is off for THIS build only, hot " +
        "reload still works through the full warm restart, and your next Xcode build packages it again. " +
        howToName,
    )
  }

  @TaskAction
  public fun packageBundle() {
    val layout = IosDynamicCacheLayout(cacheRoot.get().asFile)
    val environment = buildEnvironment.getOrElse(emptyMap())
    // A skip, never a refusal (see [IosDynamicFrameworkPackaging.xcodePackagingSkipReason]): Xcode's one Gradle hook
    // serves every destination and configuration, so a device or Release build must pass this step rather than fail.
    IosDynamicFrameworkPackaging.xcodePackagingSkipReason(environment)?.let { skip ->
      logger.lifecycle("HotSwan iOS: not packaging the dynamic cache closure — $skip.")
      return
    }
    val insideXcode = IosDynamicFrameworkPackaging.xcodeAppBundleOrNull(environment) != null
    // `-PhotswanIosAppBundle` takes precedence: it is the only channel a CLI run has.
    //
    // No bundle is a skip for a build that never asked for this task and a failure for one that did. The step is a
    // finalizer of `embedAndSignAppleFrameworkForXcode`, so any non-Xcode driver of that task (such as IntelliJ's KMP
    // "run iOS app") arrives here with no BUILT_PRODUCTS_DIR and must not fail. A developer who typed the task name
    // gets the instructive failure, since for them a silent no-op would be worse.
    val bundle = appBundle.orNull?.asFile
      ?: IosDynamicFrameworkPackaging.xcodeAppBundleOrNull(environment)
      ?: return noAppBundle()
    val framework = frameworkDirectory.get().asFile
    val subdir = cacheSubdirectory.orNull ?: IosCacheRelocation.DEFAULT_SUBDIR
    val identity = signingIdentity.orNull ?: "-"

    val caches = IosDynamicFrameworkPackaging.cacheDylibsOf(layout)
    val stubs = IosDynamicFrameworkPackaging.stubBinariesOf(stubFrameworkDir.orNull?.asFile)
    val dylibs = caches + stubs
    if (caches.isEmpty()) {
      // Reached when the cache build degraded (see HotSwanIosDynamicCacheTask); throwing here would undo that degrade.
      return tierOff(
        "no dynamic cache dylibs under ${layout.deps.path} or ${layout.app.path} — the closure was not " +
          "built, so there is nothing to package",
      )
    }
    val debugDylib = appDebugDylib.orNull?.asFile
      ?: IosDynamicFrameworkPackaging.debugDylibOf(bundle)

    // A bundle whose app binary absorbed the Kotlin world takes the whole closure and reports success, yet every delta
    // then fails on the device with `symbol not found in flat namespace`. Two checks answer this:
    //  - causal, always: is the framework handed to Xcode a dynamic Mach-O? A static `ar` archive is what the linker
    //    absorbs. This is answerable in Xcode's first build phase, the only place this step runs automatically.
    //  - observational, when the app binary already exists (a CLI run after the build, or an incremental Xcode build):
    //    what did the linker actually do? Stronger, so it is asked whenever it can be.
    //
    // Both refuse the tier rather than failing the build. The statically-linked check fires on the first build after
    // the topology is enabled (the bundle still holds the previous static app binary until Xcode relinks), so failing
    // would break every such first build. Skipping is safe: an unpackaged closure cannot produce a wrong screen,
    // because the runtime refuses by name a delta it cannot resolve.
    val shippedFrameworkBinary = File(framework, framework.name.removeSuffix(".framework"))
    IosDynamicFrameworkPackaging
      .nonDynamicFrameworkRefusal(
        IosDynamicFrameworkPackaging.machOHeaderOf(shippedFrameworkBinary),
        framework.name,
      )
      ?.let { return tierOff(it) }

    // Do the two tasks agree? Both checks above are also satisfied by a dynamic framework HotSwan delivered in an
    // earlier build: being dynamic is a fact about the file, and the app binary's `@rpath/<Name>.framework/<Name>` is a
    // fact about Xcode's last link. Neither tells "the framework this build linked" from an older one.
    // [HotSwanIosDynamicFrameworkTask] records a delivery only when the dynamic link succeeded and drops the record
    // when it degrades, so reading that record makes the two tasks one decision.
    if (!IosDeliveredArtifacts.records(
        IosDeliveredArtifacts.read(iosDeliveredFrameworkStamp(layout.root)),
        shippedFrameworkBinary,
      )
    ) {
      return tierOff(iosUndeliveredFrameworkRefusal(framework.name))
    }

    // Is every image in the closure one dyld can load? Cheap (16 bytes per image): the framework loads all of them by
    // `@rpath`, so a single image that is not a Mach-O dylib means `Library not loaded` at launch.
    IosDynamicFrameworkPackaging.unloadableCacheImageRefusal(dylibs)?.let { return tierOff(it) }

    debugDylib?.let { appBinary ->
      val loadCommands = runCatching { IosMachOTools.readImage(appBinary).loadCommands }
        .getOrElse { failure ->
          return tierOff(
            "could not read the load commands of ${appBinary.name} (${failure.message}), so it cannot be " +
              "shown that this bundle is able to load a reload delta at all",
          )
        }
      IosDynamicFrameworkPackaging
        .staticallyLinkedBundleRefusal(loadCommands, framework.name)
        ?.let { return tierOff(it) }
    }

    // Only now may the step be skipped. The checks above run on every build, including one about to be skipped: they
    // are cheap and are the reason this task exists.
    //
    // What is skipped is the copying, relocating and signing of the closure into a bundle that already carries exactly
    // it. The bundle is `@Internal` and can never be a Gradle output (Xcode owns it, outside the build directory), so
    // the check is made against the bundle itself: every file this task last wrote must still be there, with the same
    // length and mtime. A deleted framework, a replaced bundle or an Xcode clean therefore packages again.
    val stamp = File(
      temporaryDir,
      STAMP_PREFIX + IosDeliveredArtifacts.fingerprint(listOf(bundle.path)) + STAMP_SUFFIX,
    )
    val inputs = IosDeliveredArtifacts.fingerprint(
      buildList {
        add("bundle=${bundle.path}")
        add("subdir=$subdir")
        add("identity=$identity")
        add("insideXcode=$insideXcode")
        // The app's own debug dylib is deliberately not an input: this step signs it, so counting it as an input would
        // make every packaging run invalidate the next ("what it is built from changed"). It is recorded below as
        // delivered instead, so Xcode relinking the app binary still triggers a repackage and re-sign.
        IosDeliveredArtifacts
          .identitiesOf(listOf(File(framework, framework.name.removeSuffix(".framework"))) + dylibs)
          .forEach { add(it.render()) }
      },
    )
    val drift = IosDeliveredArtifacts.driftReason(IosDeliveredArtifacts.read(stamp), inputs)
    if (drift == null) {
      logger.lifecycle(
        "HotSwan iOS: ${bundle.name} already carries this cache closure (${caches.size} dylibs + " +
          "${stubs.size} stub(s) + ${framework.name}, verified in place), nothing to package.",
      )
      return
    }
    logger.info("HotSwan iOS: packaging ${bundle.name} because $drift.")

    val plan = IosDynamicFrameworkPackaging.plan(bundle, framework, dylibs, debugDylib, subdir)

    // 1. copy
    IosDynamicFrameworkPackaging.cacheDir(bundle, subdir).deleteRecursively()
    for (copy in plan.copies) {
      copy.to.parentFile.mkdirs()
      if (copy.from.isDirectory) {
        copy.to.deleteRecursively()
        copy.from.copyRecursively(copy.to, overwrite = true)
        IosDynamicFrameworkPackaging.STRIPPED_FROM_EMBEDDED_FRAMEWORK
          .forEach { File(copy.to, it).deleteRecursively() }
      } else {
        copy.from.copyTo(copy.to, overwrite = true)
      }
    }

    // 2. rewrite ids and cross-references, and 3. assert none survived
    val names = dylibs.map { it.name }.toSet()
    val embeddedFramework = File(IosDynamicFrameworkPackaging.frameworksDir(bundle), framework.name)
    val frameworkBinary = File(embeddedFramework, framework.name.substringBefore(".framework"))
    val images = buildList {
      plan.copies.drop(1).forEach { add(it.to) }
      if (frameworkBinary.isFile) add(frameworkBinary)
    }
    // Steps 2-4 are the one step on this path that may not degrade (see [iosBundlePackagingFailure]). Everything above
    // refuses the tier and lets the build through; from here the writes land inside the developer's `.app`, in place.
    try {
      IosMachOTools.relocate(
        images = images,
        cacheBasenames = names,
        subdir = subdir,
        keepsOwnIdentity = setOf(frameworkBinary.name),
      )

      // 4. Sign nested code first, then the bundle, except inside Xcode, where the bundle is not this task's to seal:
      //    the
      // app binary is not linked yet, so `codesign` on the `.app` would fail or seal a bundle Xcode is about to change,
      // and Xcode's final `CodeSign` step recomputes the seal over everything present. Nested code is still signed
      // here, because `dyld` refuses an unsigned library and Xcode signs only the nested code its own phases know
      // about.
      val signable = plan.signOrder.filter { it.exists() }
        .filterNot { insideXcode && it == bundle }
      signable.forEach { IosMachOTools.sign(it, identity) }
    } catch (failure: Exception) {
      throw GradleException(
        iosBundlePackagingFailure(bundle.name, failure.message ?: failure.toString()),
        failure,
      )
    }

    // Recorded last, after relocation and signing, so it describes the bundle as handed over.
    IosDeliveredArtifacts.write(
      stamp,
      IosDeliveredArtifacts.Stamp(
        inputs = inputs,
        delivered = IosDeliveredArtifacts.identitiesOf(
          plan.copies.flatMap { copy -> copy.to.walkTopDown().filter { it.isFile }.toList() } +
            listOfNotNull(debugDylib),
        ),
      ),
    )
    pruneDeadDeliveryStamps(stamp)

    logger.lifecycle(
      "HotSwan iOS: packaged ${caches.size} cache dylibs (${plan.cacheBytes / 1048576} MB) + " +
        "${stubs.size} host-framework stub(s) + ${framework.name} into ${bundle.name}, " +
        "0 references left in a build directory" +
        if (insideXcode) " (nested code signed; the bundle seal is Xcode's)" else "",
    )
  }

  /**
   * Drops the delivery stamps that can never permit a skip again, keeping [current] and every stamp whose bundle is
   * still on disk.
   *
   * One stamp is written per distinct `.app` path (its name is a digest of it), because the same task packages into a
   * different bundle for every DerivedData location, scheme and destination, and one shared stamp would repackage the
   * whole closure on every switch. Without pruning, a regenerated DerivedData would leave old stamps behind forever.
   *
   * The rule is [IosDeliveredArtifacts.driftReason]'s, read one step further: a stamp permits a skip only while every
   * recorded file is still where HotSwan left it. If none of them is even present, the bundle is gone and the stamp can
   * only ever say "do the work", so deleting it changes no decision. A stamp with one surviving file is kept. A stamp
   * this version cannot parse already reads as "no delivery recorded", so it is removed too.
   *
   * Best-effort: housekeeping must never turn a completed packaging into a failed build.
   */
  internal fun pruneDeadDeliveryStamps(current: File) {
    runCatching {
      current.parentFile?.listFiles { f ->
        f.isFile && f != current && f.name.startsWith(STAMP_PREFIX) && f.name.endsWith(STAMP_SUFFIX)
      }.orEmpty().forEach { candidate ->
        val recorded = IosDeliveredArtifacts.read(candidate)
        val bundleStillThere = recorded != null &&
          recorded.delivered.any { File(it.path).exists() }
        if (!bundleStillThere) {
          logger.info("HotSwan iOS: dropping {} — the bundle it recorded is gone.", candidate.name)
          candidate.delete()
        }
      }
    }
  }

  internal companion object {
    internal const val STAMP_PREFIX: String = "delivered-"
    internal const val STAMP_SUFFIX: String = ".stamp"
  }
}

/**
 * Why the relocate/sign half of packaging fails the build when every other step on this path refuses the tier instead,
 * and the message that makes failing actionable.
 *
 * The other steps can degrade because they are stageable: [IosDynamicCacheDriver.linkFramework] links into a sibling
 * directory and swaps only with a proven binary, a refused cache build leaves KGP's framework untouched, and the checks
 * return before a byte is written. This half writes inside the developer's `.app`: it rewrites the install names of the
 * closure already copied into `Frameworks/`, and `signOrder` ends with the app's own `<App>.debug.dylib` and the
 * bundle. There is no staging copy; the app binary is Xcode's product.
 *
 * A half-completed run leaves a broken bundle: images whose `LC_LOAD_DYLIB`s still point at absolute build-directory
 * paths, which resolve on the simulator, so a second copy of the Kotlin world loads and the process dies at the first
 * call; or an unsigned nested image, which `dyld` refuses. Neither is visible at build time, so degrading would mean a
 * green build and an app that crashes on launch.
 *
 * Failing is recoverable: the delivery stamp is written last, so a failed run records nothing and the next build
 * repackages from scratch. The last sentence of the message gives the way out for a broken toolchain.
 */
internal fun iosBundlePackagingFailure(bundleName: String, detail: String): String =
  "HotSwan iOS: could not finish packaging the reload topology into $bundleName — $detail\n" +
    "  This is the one step of the reload-delta leg that cannot be skipped: it relocates and signs the " +
    "cache closure ALREADY COPIED INTO your .app, in place, with no staging copy to fall back to. Left " +
    "half-done the bundle would build green and then die at launch or on the first Kotlin call, so " +
    "stopping here is the safe direction.\n" +
    "  Nothing is lost: no delivery was recorded, so the next build packages the bundle again from " +
    "scratch. To keep building while you fix the toolchain, put `hotswanIosDynamicCache=false` in " +
    "gradle.properties — your app then builds on the ordinary static framework and hot reload falls " +
    "back to the full warm restart."

/**
 * The framework in the build directory is not one HotSwan delivered, so its closure is not this step's to ship.
 *
 * A tier-off, not a failure: nothing has been written into the `.app` yet, an unpackaged closure cannot produce a wrong
 * screen (the runtime refuses by name a delta it cannot resolve), and the build must not fail over a reload feature.
 * The message names the two states that reach here, since they need different things: a build that just degraded needs
 * no action, while a first build after enabling the topology needs one more build.
 */
internal fun iosUndeliveredFrameworkRefusal(frameworkName: String): String =
  "$frameworkName in the build directory is not the framework this build's dynamic link delivered, so " +
    "the cache closure beside it is not the closure that framework loads. Two builds reach here and " +
    "neither is a problem in your project: the dynamic link REFUSED earlier in this same build (it says " +
    "so, one line up) and the ordinary framework is back in place — nothing more to do; or this is the " +
    "first build after the topology was enabled, in which case build once more"

/** Mirrors `InterpreterCompilerGradlePlugin.PROP_IOS_APP_BUNDLE`, for the message only. */
private const val PROP_IOS_APP_BUNDLE: String = "hotswanIosAppBundle"
