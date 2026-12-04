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

import java.lang.reflect.Method
import java.util.IdentityHashMap

/**
 * Re-runs the `LaunchedEffect` / `DisposableEffect` bodies a reload actually edited.
 *
 * `LaunchedEffect(key1, block)` is `remember(key1) { LaunchedEffectImpl(applyContext, block) }` and
 * `DisposableEffect(key1, effect)` is `remember(key1) { DisposableEffectImpl(effect) }`. Editing only
 * the body leaves the key unchanged, so `remember` returns the impl built the first time and the
 * edited effect never runs, even though the class swapped and the scope re-executed. That is correct
 * Compose semantics but the wrong outcome for a hot reload, where the only alternative is an app
 * restart that re-runs every effect and loses all state.
 *
 * Only an effect whose own block class was pushed with a changed body is restarted
 * ([ClassTable.ComposableKeyDelta.changedProducerIds], the `L:` entries). Re-running an effect can
 * fire analytics, start a request or restart an animation, so untouched effects, and effects whose
 * enclosing file merely changed, are never restarted.
 *
 * The restart is `onForgotten()` followed by `onRemembered()`, the impls' own `RememberObserver`
 * lifecycle:
 *  - `LaunchedEffectImpl` cancels `job` in `onForgotten()` and relaunches `scope.launch(block = task)`
 *    in `onRemembered()`. `scope` is never cancelled by `onForgotten`, and reusing `task` is correct:
 *    a `SuspendLambda` is a template whose `create(...)` makes a fresh continuation, and resuming it
 *    dispatches through the interpreter to the swapped body. That holds only while the template has
 *    the fields the new body reads, so an edit that changes the captures is held back
 *    ([Result.captureChanged]).
 *  - `DisposableEffectImpl` disposes in `onForgotten()` and re-runs the effect in `onRemembered()`.
 *
 * No slot table writes and no group key changes; the old job or disposal is released before the new
 * one starts.
 *
 * A reload that took Compose's structural path (`saveStateAndDisposeForHotReload` or a scoped
 * `invalidateGroupsWithKey`) has already re-created the groups and their effects, so the caller in
 * [HotSwanV2Server] skips the restart there to avoid double-firing.
 */
internal object EffectRestarter {

  private const val TAG = "HotSwanV2"

  /** The two `RememberObserver`s that own an effect body (`androidx.compose.runtime.Effects.kt`). */
  private val EFFECT_IMPL_SIMPLE_NAMES = setOf("LaunchedEffectImpl", "DisposableEffectImpl")

  /**
   * The `RememberObserver` check is the contract about to be invoked. Matching the interface by simple
   * name, rather than by an `androidx.compose.runtime.` prefix, survives repackaging.
   */
  private const val REMEMBER_OBSERVER_SIMPLE_NAME = "RememberObserver"

  /** Holders that wrap a `RememberObserver` are Compose internals; unwrapping stays in this package. */
  private const val COMPOSE_RUNTIME_PACKAGE = "androidx.compose.runtime."

  /**
   * @param restarted one line per effect re-run, `<implSimpleName>#<identity>(<blockClass>)`.
   * @param failed one line per effect that matched an edited block but could not be restarted, so a
   *   caller never turns "could not re-run it" into silence.
   */
  internal class Result(
    val restarted: List<String>,
    val failed: List<String>,
    /** How many `LaunchedEffectImpl`/`DisposableEffectImpl` instances the walk saw. */
    val effectImplsSeen: Int = 0,
    /**
     * What each of those effects holds as its block, resolved the way the match resolves it (carrier
     * internal name for an interpreter carrier, else the JVM class name). Capped. Lets a no-match
     * report say "saw N effects holding these, none matched" instead of reading like nothing to do.
     */
    val blockIdentities: List<String> = emptyList(),
    /**
     * Distinct `androidx.compose.runtime` slot-value shapes the walk passed over, capped. Names the
     * wrapper when a Compose version stores `RememberObserver`s somewhere [effectImplIn] does not reach.
     */
    val slotShapes: List<String> = emptyList(),
    /**
     * True when the restarter is switched off, so a caller does not report "nothing matched" for a
     * feature that never ran.
     */
    val disabled: Boolean = false,
    /** With `onlyLive`: edited effects Compose had already forgotten because a replaced group held them. */
    val forgotten: Int = 0,
    /**
     * Edited effects not restarted because the edit changed what their block captures: the block was
     * built by the old version, and the new body would read a field it does not hold, or holds with
     * another type (for example `mutableStateOf("abc")` edited to `mutableIntStateOf(7)`). Compose
     * re-creates such an effect itself when its key changes; with `onlyLive`, these are the ones it did
     * not.
     */
    val captureChanged: List<HeldEffect> = emptyList(),
  ) {
    val isEmpty: Boolean get() = restarted.isEmpty() && failed.isEmpty() && captureChanged.isEmpty()
  }

  /** An effect [Result.captureChanged] holds back: [label] names it and the fields that differ. */
  internal class HeldEffect(val impl: Any, val label: String)

  private val EMPTY = Result(emptyList(), emptyList())

  /** Cap on [Result.blockIdentities] and [Result.slotShapes]. */
  private const val IDENTITY_SAMPLE_CAP = 12

  /**
   * Restarts every effect in [snapshot] whose block is an instance of one of [changedLambdaClasses]
   * (JVM internal names, `a/b/C$d$1`).
   *
   * [snapshot] is the pre-reload slot walk, taken before any invalidation, so every impl in it was
   * built by the running composition and none was just re-created by Compose. Never throws; a Compose
   * version without these classes matches nothing.
   */
  fun restartEditedEffects(
    snapshot: SlotPreservation.Snapshot?,
    changedLambdaClasses: Set<String>,
    /**
     * Package a remember-order holder must be in before [effectImplIn] looks inside it. A parameter
     * only so tests can exercise the holder path without defining classes in `androidx.compose.runtime`,
     * which would shadow the real ones. Production never passes it.
     */
    holderPackage: String = COMPOSE_RUNTIME_PACKAGE,
    /**
     * Restart only effects Compose still remembers. For a reload that replaced some groups, run after
     * its recompose: effects in those groups were forgotten and their replacements already run the new
     * body, so restarting the old impls would start it twice.
     */
    onlyLive: Boolean = false,
    /**
     * The current [InterpretedClass.finalFieldLayout] of a class by internal name, for a block that is
     * an ART instance (a shim kept in the APK whose `create` dispatches to the swapped body). Null when
     * there is no interpreted class, so the instance runs its own code.
     */
    currentLayout: (String) -> Set<String>? = { null },
  ): Result {
    if (snapshot == null || changedLambdaClasses.isEmpty()) return EMPTY
    if (!enabled()) return Result(emptyList(), emptyList(), disabled = true)
    val captureCheck = captureCheckEnabled()
    val changedBinaryNames = changedLambdaClasses.mapTo(HashSet()) { it.replace('/', '.') }
    val seen = IdentityHashMap<Any, Boolean>()
    val restarted = ArrayList<String>()
    val failed = ArrayList<String>()
    var effectImplsSeen = 0
    var forgotten = 0
    val captureChanged = ArrayList<HeldEffect>()
    val blockIdentities = LinkedHashSet<String>()
    val slotShapes = LinkedHashSet<String>()
    for (composition in snapshot.compositions) {
      for (group in composition.groups) {
        for (slot in group.data) {
          if (slot == null) continue
          if (slot.javaClass.name.startsWith(holderPackage) && slotShapes.size < IDENTITY_SAMPLE_CAP) {
            slotShapes += slot.javaClass.simpleName
          }
          val impl = effectImplIn(slot, holderPackage) ?: continue
          if (seen.put(impl, true) != null) continue
          effectImplsSeen++
          if (blockIdentities.size < IDENTITY_SAMPLE_CAP) blockIdentities += describeBlocks(impl)
          val block = editedBlockOf(impl, changedLambdaClasses, changedBinaryNames) ?: continue
          val label = "${impl.javaClass.simpleName}#${Integer.toHexString(System.identityHashCode(impl))}(${block.className})"
          if (onlyLive) {
            when (isRemembered(impl)) {
              false -> {
                forgotten++
                continue
              }
              null -> {
                failed += "$label (could not tell whether Compose still remembers it)"
                continue
              }
              true -> Unit
            }
          }
          val drift = if (captureCheck) captureDrift(block.template, currentLayout) else null
          if (drift != null) {
            captureChanged += HeldEffect(impl, "$label [$drift]")
            continue
          }
          if (restart(impl)) restarted += label else failed += label
        }
      }
    }
    return Result(
      restarted,
      failed,
      effectImplsSeen,
      blockIdentities.toList(),
      slotShapes.toList(),
      forgotten = forgotten,
      captureChanged = captureChanged,
    )
  }

  /** What Compose did with held effects once it recomposed. */
  internal class AfterRecompose(
    /** Still the impl the old version built: its key did not change and its group stayed. */
    val kept: List<HeldEffect>,
    /** Forgotten: re-created on the new body by a key change or a replaced group, or off screen. */
    val forgotten: Int,
    /** The impl's remembered state could not be read, so neither of the above can be said. */
    val unknown: List<HeldEffect>,
  )

  fun afterRecompose(held: List<HeldEffect>): AfterRecompose {
    val kept = ArrayList<HeldEffect>()
    val unknown = ArrayList<HeldEffect>()
    var forgotten = 0
    for (h in held) {
      when (isRemembered(h.impl)) {
        true -> kept += h
        false -> forgotten++
        null -> unknown += h
      }
    }
    return AfterRecompose(kept, forgotten, unknown)
  }

  /**
   * The fields the class [template] now runs declares that [template] was not built with, as
   * `-built +now` entries ([InterpretedClass.layoutEntry]), or null when it holds them all. A field
   * only the template has is never read by the new body, so a removed capture still restarts.
   *
   * A carrier keeps the layout it was built under. An ART instance is read off its own class: a
   * suspend lambda kept in the APK is a shim whose `create` dispatches to the swapped body, so it
   * needs the same check.
   */
  private fun captureDrift(template: Any, currentLayout: (String) -> Set<String>?): String? {
    val carrier = runCatching { InterpreterInstance.resolveInstance(template) }.getOrNull()
    val built: Set<String>
    val now: Set<String>
    if (carrier != null) {
      built = carrier.builtFinalFields
      now = carrier.ic.finalFieldLayout
    } else {
      now = currentLayout(template.javaClass.name.replace('.', '/')) ?: return null
      built = artFinalFieldLayout(template.javaClass)
    }
    if (built === now) return null
    val missing = now - built
    if (missing.isEmpty()) return null
    val names = missing.mapTo(HashSet()) { it.substringBefore(':') }
    val replaced = built.filter { it.substringBefore(':') in names }
    return (replaced.map { "-$it" } + missing.map { "+$it" }).sorted().joinToString(" ")
  }

  /** [InterpretedClass.finalFieldLayout] of an ART class, read off its declared fields. */
  internal fun artFinalFieldLayout(cls: Class<*>): Set<String> =
    cls.declaredFields
      .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && java.lang.reflect.Modifier.isFinal(it.modifiers) }
      .mapTo(HashSet()) { f ->
        val generic = f.genericType
        InterpretedClass.layoutEntry(
          f.name,
          org.objectweb.asm.Type.getDescriptor(f.type),
          if (generic is Class<*>) null else jvmSignature(generic),
        )
      }

  /** A reflected type in the JVM's signature syntax, as a `Signature` attribute writes it. */
  private fun jvmSignature(t: java.lang.reflect.Type): String = when (t) {
    is Class<*> -> org.objectweb.asm.Type.getDescriptor(t)
    is java.lang.reflect.ParameterizedType -> {
      val raw = t.rawType as Class<*>
      val owner = t.ownerType
      val head = if (owner is java.lang.reflect.ParameterizedType) {
        jvmSignature(owner).dropLast(1) + "." + raw.simpleName
      } else {
        "L" + raw.name.replace('.', '/')
      }
      head + t.actualTypeArguments.joinToString("", "<", ">") { jvmSignature(it) } + ";"
    }
    is java.lang.reflect.WildcardType -> when {
      t.lowerBounds.isNotEmpty() -> "-" + jvmSignature(t.lowerBounds[0])
      t.upperBounds.isEmpty() || t.upperBounds[0] == Any::class.java -> "*"
      else -> "+" + jvmSignature(t.upperBounds[0])
    }
    is java.lang.reflect.TypeVariable<*> -> "T" + t.name + ";"
    is java.lang.reflect.GenericArrayType -> "[" + jvmSignature(t.genericComponentType)
    else -> t.typeName
  }

  /**
   * What an effect impl holds, in the terms the match uses, so a diagnostic line can be compared with
   * the pushed class names: a carrier reports the interpreted class it stands for, anything else its
   * JVM class name.
   */
  private fun describeBlocks(impl: Any): String {
    val parts = ArrayList<String>(2)
    for (f in impl.javaClass.declaredFields) {
      if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
      val v = runCatching {
        f.isAccessible = true
        f.get(impl)
      }.getOrNull() ?: continue
      val carried = runCatching { InterpreterInstance.resolveInstance(v)?.ic?.internalName }.getOrNull()
      if (carried != null) parts += "${f.name}=carrier:$carried" else parts += "${f.name}=${v.javaClass.name}"
    }
    return impl.javaClass.simpleName + "{" + parts.joinToString(",") + "}"
  }

  private fun isEffectImpl(v: Any): Boolean =
    v.javaClass.simpleName in EFFECT_IMPL_SIMPLE_NAMES && implementsRememberObserver(v.javaClass)

  /**
   * The effect impl a slot stands for: the value itself, or the one Compose wrapped in a
   * remember-order holder. The link-buffer slot table (Compose 1.11) stores a `RememberObserver`
   * inside a holder (the `LinkRememberObserverHolder` family), so testing slot values directly finds
   * nothing.
   *
   * Looks one level deep and only into `androidx.compose.runtime` types, so it never wanders into
   * user objects and stays bounded on large trees.
   */
  private fun effectImplIn(v: Any, holderPackage: String): Any? {
    if (isEffectImpl(v)) return v
    if (!v.javaClass.name.startsWith(holderPackage)) return null
    for (f in v.javaClass.declaredFields) {
      if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
      val inner = runCatching {
        f.isAccessible = true
        f.get(v)
      }.getOrNull() ?: continue
      if (isEffectImpl(inner)) return inner
    }
    return null
  }

  private fun implementsRememberObserver(cls: Class<*>): Boolean {
    var c: Class<*>? = cls
    while (c != null) {
      if (c.interfaces.any { it.simpleName == REMEMBER_OBSERVER_SIMPLE_NAME }) return true
      c = c.superclass
    }
    return false
  }

  /**
   * The effect's block, when it is one of the classes this push edited.
   *
   * Reads every declared field rather than `task` / `effect` by name: those are private fields of a
   * library we do not control, and matching on the value is version-proof and exact.
   *
   * Both carrier shapes must be tried, and the second is the common one on Android. The build strips
   * lambda classes from the installed DEX, so an interpreted `NEW Foo${'$'}bar${'$'}1` produces an
   * [InterpreterInstance], which reaches Compose as a `java.lang.reflect.Proxy` whose class name
   * matches nothing. [InterpreterInstance.resolveInstance] unwraps every carrier kind back to the
   * interpreted class it stands for.
   */
  private fun editedBlockOf(
    impl: Any,
    changedInternalNames: Set<String>,
    changedBinaryNames: Set<String>,
  ): EditedBlock? {
    for (f in impl.javaClass.declaredFields) {
      if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
      val value = runCatching {
        f.isAccessible = true
        f.get(impl)
      }.getOrNull() ?: continue
      // A block class that is still in the installed DEX: a real ART instance.
      if (value.javaClass.name in changedBinaryNames) return EditedBlock(value.javaClass.name, value)
      // The usual case on Android: an interpreter carrier standing in for a stripped class.
      val carried = runCatching { InterpreterInstance.resolveInstance(value)?.ic?.internalName }.getOrNull()
      if (carried != null && carried in changedInternalNames) return EditedBlock(carried.replace('/', '.'), value)
    }
    return null
  }

  /** The block an effect impl holds: its class's binary name, and the instance a restart relaunches. */
  private class EditedBlock(val className: String, val template: Any)

  /**
   * Whether Compose still remembers [impl]: `onForgotten` nulls `LaunchedEffectImpl.job` and
   * `DisposableEffectImpl.onDispose`, and `onRemembered` sets them. Null when the field cannot be read.
   */
  private fun isRemembered(impl: Any): Boolean? {
    val field = when (impl.javaClass.simpleName) {
      "LaunchedEffectImpl" -> "job"
      "DisposableEffectImpl" -> "onDispose"
      else -> return null
    }
    return runCatching { impl.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(impl) != null }
      .getOrNull()
  }

  /** `onForgotten()` then `onRemembered()`; see the class KDoc for why that pair is the restart. */
  private fun restart(impl: Any): Boolean = runCatching {
    val forgotten = observerMethod(impl.javaClass, "onForgotten") ?: return false
    val remembered = observerMethod(impl.javaClass, "onRemembered") ?: return false
    forgotten.invoke(impl)
    remembered.invoke(impl)
    true
  }.onFailure {
    HotLog.w(TAG, "EffectRestarter: ${impl.javaClass.name} restart failed (${it.javaClass.simpleName}: ${it.message})")
  }.getOrDefault(false)

  private fun observerMethod(cls: Class<*>, name: String): Method? {
    var c: Class<*>? = cls
    while (c != null) {
      c.declaredMethods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() }
        ?.let { return it.apply { isAccessible = true } }
      c = c.superclass
    }
    return null
  }

  /**
   * On by default; opt out with `adb shell setprop debug.hotswan.effectrestart false` (or
   * `-Dhotswan.effectrestart=false` off-device). Off means a reload can report success while the
   * effect body the user just wrote never runs.
   */
  private fun enabled(): Boolean = switchOn("effectrestart")

  /**
   * Kill switch for [Result.captureChanged]: `adb shell setprop debug.hotswan.effectCaptureCheck false`
   * (`-Dhotswan.effectCaptureCheck=false` off-device) restarts such an effect anyway.
   */
  private fun captureCheckEnabled(): Boolean = switchOn("effectCaptureCheck")

  private fun switchOn(name: String): Boolean {
    val v = runCatching {
      val systemProperties = Class.forName("android.os.SystemProperties")
      val get = systemProperties.getMethod("get", String::class.java, String::class.java)
      (get.invoke(null, "debug.hotswan.$name", "true") as? String)?.lowercase() ?: "true"
    }.getOrDefault(System.getProperty("hotswan.$name", "true"))
    return v !in setOf("false", "0", "off", "no")
  }
}
