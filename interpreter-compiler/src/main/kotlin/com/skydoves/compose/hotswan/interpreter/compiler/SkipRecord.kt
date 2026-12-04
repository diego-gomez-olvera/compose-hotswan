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

/**
 * A stable, machine-readable category for why [ClassSplitter] skipped a user declaration (left it
 * native instead of building an `_INTERP` sibling). The [code] is the contract in
 * `skipped-patterns.json` and the `SKIPPED` compiler line: add constants, never repurpose one.
 *
 * The first constants are fail-safe refusals; the rest are the structural verdicts of
 * [ClassSplitter.ineligibilityOf]. [reportedToUser] decides whether the refusal manifest (one IDE
 * warning per edited file) mentions it. Common structural verdicts (nested classes,
 * `sealed interface`s, preview annotations) sit in files with live composables and are nothing the
 * user can act on, so they stay silent. The flag has no default, so each new constant must choose.
 * It is enforced by `ClassSplitter.recordIneligibility` / `recordFacadeIneligibility`; fail-safe
 * codes are always recorded.
 */
internal enum class SkipReasonCode(val code: String, val reportedToUser: Boolean) {
  /**
   * An exception was thrown while constructing the sibling (deep copy, retarget, constructor-helper
   * synthesis). The catch-all for extension-time throws not classified further;
   * [SkipRecord.exceptionClass] and [SkipRecord.detail] carry the specifics. Example: a
   * `android.view.View` subclass tripping an `AssertionError` inside the sibling build.
   */
  EXTENSION_EXCEPTION("EXTENSION_EXCEPTION", reportedToUser = true),

  /**
   * The built sibling failed Kotlin's own IR validator (`IrValidatorKt.validateIr`): a structural
   * inconsistency the JVM backend would reject downstream (unbound symbol, ill-typed node, broken
   * parent or scope). The general net for backend-invalid IR.
   */
  INVALID_IR("INVALID_IR", reportedToUser = true),

  /**
   * A real `IrConstructor` emitted on the sibling has the wrong number of delegating constructor
   * calls. The JVM backend requires exactly one per constructor ("Expected exactly one delegating
   * constructor call but N encountered").
   */
  CTOR_NO_DELEGATION("CTOR_NO_DELEGATION", reportedToUser = true),

  /**
   * A `hotswanInit` static constructor helper re-emitted a non-`Any` super-constructor call whose
   * argument constructs an object (`super(object : Cb { ... })`). A `NEW` followed by the super
   * `<init>` inside a static method fails verification ("Expected value generated with NEW").
   * Simple arguments (`RadialEmitter : Emitter(cfg)`) are fine. The class's own delegation is now
   * emitted alone in `hotswanInit$super`, so this fires only for a local class in the constructor body
   * whose own constructor delegates to a non-`Any` super.
   */
  HELPER_SUPER_CTOR_NEW_ARG("HELPER_SUPER_CTOR_NEW_ARG", reportedToUser = true),

  /**
   * A `hotswanInit` static constructor helper re-emitted a non-`Any` super-constructor call whose
   * receiver is the carrier (`self`) parameter instead of a freshly `NEW`ed reference, which the
   * JVM verifier rejects (JVMS 4.10.2.4). Example:
   * `SourceConfigStore : ConfigStore(context, "source_" + id)`,
   * a computed super argument whose super yields no helper to redirect to. The gate
   * (`isInstanceShadowEligibleForCtorCopy`) normally prevents this shape; this code is the
   * backstop.
   *
   * A super chain whose super has its own helper (`RadialEmitter : Emitter(val cfg)`) is not
   * flagged: its `_INTERP` is only interpreted, so the redirect resolves at runtime, unless the
   * helper also contains a coroutine ([HELPER_SUPER_CTOR_COROUTINE_ANALYSED]).
   */
  HELPER_SUPER_CTOR_ON_CARRIER("HELPER_SUPER_CTOR_ON_CARRIER", reportedToUser = true),

  /**
   * A helper [HELPER_SUPER_CTOR_ON_CARRIER] allows is still checked at compile time when the class
   * has a suspend lambda in a property initializer or `init {}`: kotlinc's coroutine codegen
   * analyses `hotswanInit` and fails the build with an `AnalyzerException` ("Expected value
   * generated with NEW"). Requires both the carrier super call and a suspend construct; either
   * alone compiles. Since `hotswanInit$super` holds the class's own delegation, it fires only for a local
   * class in the constructor body, as [HELPER_SUPER_CTOR_NEW_ARG] does.
   */
  HELPER_SUPER_CTOR_COROUTINE_ANALYSED("HELPER_SUPER_CTOR_COROUTINE_ANALYSED", reportedToUser = true),

  /**
   * The class's constructor code (a property initializer, an `init` block, a constructor default) creates a local
   * class or anonymous object HotSwan copies for the constructor helper or the sibling's fields, and the copy cannot
   * compile to the class the APK has: it holds a suspend function (one continuation class gets a state machine per
   * copy, which D8 rejects, #39) or, from Kotlin 2.4, a suspend lambda or callable reference (named
   * after the copy, which the APK strips: `NoClassDefFoundError`). See `ClassSplitter.uncopyableLocalClassIn`.
   * Reported: declaring the object as a named nested class makes the class hot-reloadable.
   */
  UNCOPYABLE_LOCAL_CLASS("UNCOPYABLE_LOCAL_CLASS", reportedToUser = true),

  /**
   * A `SyntheticAccessorLowering` assertion the sibling's `IMPLICIT_CAST` cannot prevent: a
   * synthesized `access$<member>` whose receiver is `<Class>_INTERP` (which extends `Any`) for a
   * member inherited from an external framework or library supertype ("Dispatch receiver type
   * <Class>_INTERP is not a subtype of <externalSuper>"). That lowering runs after this extension,
   * so the detector [ClassSplitter.wouldTripViewReceiverSubtype] predicts it.
   *
   * With an external class supertype, the class is refused only when a body to be copied (a) calls
   * `super.<method>()` (a runtime hazard, needed even for public members such as
   * `Fragment.onViewCreated`) or (b) reads a non-public inherited member (the compile hazard).
   * Other framework subclasses (`ViewModel`, `Modifier.Node`, `RoomDatabase`, ...) are admitted.
   * The code keeps its name for tooling although it covers every framework supertype, not only
   * `View`.
   */
  VIEW_RECEIVER_SUBTYPE("VIEW_RECEIVER_SUBTYPE", reportedToUser = true),

  /**
   * The same backend assertion with only user supertypes: a method or accessor references (`::member`) or reads the
   * field of a `protected` member declared on a superclass in another package. The sibling shares the subclass's
   * package but not its supertypes, so the member is not accessible to it ([ClassSplitter.protectedSuperMemberAcrossPackage],
   * #50). A plain call is cast and stays hot-reloadable; only such a method stays native. Reported: an
   * `internal` or `public` member, or both classes in one package, makes it hot-reloadable.
   */
  PROTECTED_ACROSS_PACKAGE("PROTECTED_ACROSS_PACKAGE", reportedToUser = true),

  /**
   * Copying a property accessor whose body lifts a local or anonymous class
   * (`val x get() = object : AbstractList<...>() { ... }`) would make the backend name the lifted
   * class `<File>Kt_INTERP$<get-x>$1`, and `<` `>` are invalid in a class name (`ClassCodegen`
   * throws). The method is skipped (`whyCannotCopyToSibling` and `shouldRewrite`) and stays native;
   * the rest of the file is unaffected. Accessors without a lifted class are fine.
   */
  INVALID_SIBLING_NAME("INVALID_SIBLING_NAME", reportedToUser = true),

  /**
   * A generic declaration cannot be copied to the `_INTERP` sibling (`whyCannotCopyToSibling`
   * returns `SkipReason.TypeParam`), so it stays native and its edits need a full build. Reported
   * because it is common and otherwise invisible, unlike the other `SkipReason`s (unused,
   * unreachable, recorded elsewhere, or rare). Do not report the others without measuring first.
   */
  GENERIC_DECLARATION("GENERIC_DECLARATION", reportedToUser = true),

  /**
   * A function whose return type names a local or anonymous class (`private fun make() = object : X {}`) stays native.
   * Rewritten, its declared type is the `_INTERP` sibling's copy of the class, which the APK strips: on a device the
   * call failed with `TypeNotPresentException` and blanked the screen around it, and in Compose Preview the compiled
   * twin built its own copy and failed the cast.
   */
  ESCAPING_LOCAL_CLASS("ESCAPING_LOCAL_CLASS", reportedToUser = true),

  /**
   * A top-level `object` implementing `android.os.Parcelable` is not siblinged even with
   * `instrumentObjects` on, because `Parcel` can re-create it outside the interpreter.
   * `Serializable` is not gated (Voyager's `Screen` extends it), since instrumentation leaves
   * construction and `readResolve` alone.
   */
  OBJECT_SERIALIZABLE_IDENTITY("OBJECT_SERIALIZABLE_IDENTITY", reportedToUser = true),

  // ── The structural verdicts of [ClassSplitter.ineligibilityOf] ──
  // Each leaves the declaration native and unreloadable; these codes make that visible.

  /**
   * The user's own opt-out: a `hotSwanCompiler { exclude("...") }` pattern or `@HotPathArt`.
   * Reported, because it only fires for projects that configure an exclusion, only on a file just
   * edited, and an `exclude("com.foo.**")` also disables top-level composables in the package
   * ([EXCLUDED_FILE_FACADE]). The phrase points at the build script.
   */
  EXCLUDED_BY_CONFIG("EXCLUDED_BY_CONFIG", reportedToUser = true),

  /**
   * The same `exclude(...)` patterns matched a file facade (`<File>Kt`), so every top-level
   * function in that file, including every top-level `@Composable`, stays native
   * (`ClassSplitter.rewriteUserClassBodies`'s branch (a)).
   *
   * Separate from [EXCLUDED_BY_CONFIG] because the subject differs (a file's top-level functions,
   * not a class) and the consequence is larger: this is the only refusal that disables the primary
   * hot-reload path. Reported for that reason.
   */
  EXCLUDED_FILE_FACADE("EXCLUDED_FILE_FACADE", reportedToUser = true),

  /**
   * A framework entry subclass (`Application`, `Service`, `BroadcastReceiver`, `ContentProvider`,
   * `AppComponentFactory`, `androidx.startup.Initializer`). Android creates these before
   * `HotSwanV2Initializer` installs the dispatcher, so it stays native (see `FRAMEWORK_ENTRY_FQNS`
   * in [ClassSplitter]). Reported: rare, and never in files with composables.
   */
  FRAMEWORK_ENTRY_SUBCLASS("FRAMEWORK_ENTRY_SUBCLASS", reportedToUser = true),

  /**
   * The package matches `ClassSplitter.FRAMEWORK_PREFIXES` (`java.`, `kotlin.`, `android.`,
   * `androidx.`, ...), so the class and its file facade are never collected. Reported: rare, and
   * otherwise undiscoverable.
   */
  FRAMEWORK_PACKAGE_PREFIX("FRAMEWORK_PACKAGE_PREFIX", reportedToUser = true),

  /**
   * Nested, inner, local or anonymous (`parent !is IrFile` / `isInner` / `name.isSpecial`).
   *
   * Not reported: common, dominated by `sealed` hierarchy members (`HomeUiState.Loading`),
   * `Companion`s and `kotlinx.serialization` `$serializer`s (no body to lose), and co-located with
   * live composables. See the enum KDoc.
   */
  NESTED_OR_LOCAL_CLASS("NESTED_OR_LOCAL_CLASS", reportedToUser = false),

  /**
   * `interface`, `enum class`, enum entry and `annotation class` always, and `object` when
   * `instrumentObjects` is off (it defaults to on).
   *
   * Not reported: common, dominated by the `sealed interface`s whose members are covered above,
   * plus preview annotation classes (`ThemePreviews`, `DevicePreviews`). Most files with this
   * verdict carry no reported one, so reporting it would add warnings to many files that otherwise
   * have none, including files with live composables.
   */
  UNSUPPORTED_CLASS_KIND("UNSUPPORTED_CLASS_KIND", reportedToUser = false),

  /**
   * `@JvmInline value class`: inlined at every call site, so hot-reloading its members has almost
   * no user-visible value (see the rationale at the `cls.isValue` gate).
   *
   * Not reported: rare, and typically declared in files that carry `@Composable`s.
   */
  VALUE_CLASS("VALUE_CLASS", reportedToUser = false),

  /**
   * Non-`DEFINED` IR origin (compiler-synthesized carriers, lowered lambdas) or an already
   * `_INTERP`-suffixed name.
   *
   * Not reported, and not a loss: the user cannot edit a declaration they did not write.
   */
  SYNTHETIC_ORIGIN("SYNTHETIC_ORIGIN", reportedToUser = false),
}

/**
 * A stable, machine-readable category for why [ReloadableAdapterInjector] left a `@Composable`
 * native instead of turning it into a reloadable adapter (a `HotSwanBlocks.blockFor(K)` site). Such
 * a composable still works but is not socket-reloadable, so on iOS its edits take the warm restart.
 * The [code] is written to `op-stream-adapter-exclusions.json`; add constants, never repurpose one.
 * Kept separate from [SkipReasonCode], whose domain (classes [ClassSplitter] could not sibling)
 * consumers already rely on.
 *
 * [reportedToUser] is `true` for skips that would surprise the user (they edited a composable and
 * nothing moved). It is `false` for [EXIT_THUNK_TARGET] (handled by the thunk injector, not
 * refused), for [NON_UNIT_RETURN] (a value helper's edits reach the screen through its caller, and
 * it is the most frequent reason), and for reasons not observed in practice.
 */
internal enum class AdapterSkipReasonCode(val code: String, val reportedToUser: Boolean) {
  /**
   * The composable does not return `Unit` (`@Composable fun rememberFoo(): Foo`). The adapter's
   * `ComposableLambda.invoke(p1..pN, c, changed)` ABI has no return channel, so a value-returning
   * composable is a helper, never a reload site. Structural: lifting it needs a different adapter
   * shape.
   */
  NON_UNIT_RETURN("NON_UNIT_RETURN", reportedToUser = false),

  /** No `IrBlockBody` (expression body, expect or abstract): nothing to extract. */
  NO_BLOCK_BODY("NO_BLOCK_BODY", reportedToUser = false),

  /**
   * The composable is a `@ComposableThunk` exit target, owned by [ComposableThunkInjector] rather
   * than a reload subject. Deliberate, not a gap.
   */
  EXIT_THUNK_TARGET("EXIT_THUNK_TARGET", reportedToUser = false),

  /**
   * The lowered body already calls `HotSwanBlocks.blockFor`, i.e. it is a hand-written HotSwan
   * adapter, so blanket mode does not wrap it again (that would give one composable two registry
   * keys). The composable is still reloadable through its own `blockFor` key.
   *
   * Only `blockFor` counts. `rememberComposableLambda` / `composableLambda` must not: Compose's own
   * lowering emits them for every non-inline `@Composable` lambda argument
   * (`Scaffold(topBar = { ... })`, trailing content slots), and that wrap is unrelated to HotSwan
   * wrapping the function's own body.
   */
  BODY_HAS_ADAPTER_RUNTIME("BODY_HAS_ADAPTER_RUNTIME", reportedToUser = false),

  /** The declaration has no resolvable FQN, so no stable funKey can be formed. */
  NO_FQ_NAME("NO_FQ_NAME", reportedToUser = false),

  /**
   * No `Composer` parameter: the function was not Compose-lowered when this pass ran (the plugin
   * ordering check would normally have failed first). Defensive.
   */
  NOT_COMPOSE_LOWERED("NOT_COMPOSE_LOWERED", reportedToUser = false),

  /**
   * A `@Composable` whose receiver the adapter cannot serve, or whose name is not unique.
   *
   * Extension and context receivers are admitted (`AdapterExclusionCensusTest` checks this sentence
   * against `RECEIVER_KEY_ADMISSION_ENABLED`): the key carries a receiver token and
   * the receiver is threaded as a block parameter. See `ReloadableAdapterInjector`'s admission
   * comment. Refused: a dispatch receiver whose body reads `this` (unless it is an `object`), since
   * capturing it would make the baseline non-singleton and loop; and names that are not unique
   * (members of anonymous or local classes, receiver types without an identifying token).
   */
  RECEIVER_CAPTURE("RECEIVER_CAPTURE", reportedToUser = true),

  /**
   * A member `@Composable` whose body contains a `super.` call. A super call is a non-virtual
   * dispatch only legal inside its own class body; moving it into the extracted baseline lambda
   * would need the backend's synthetic accessors, which are produced by a later lowering this pass
   * cannot observe. Left native rather than reasoned about on two backends; it is rare in practice.
   *
   * Kept separate from [RECEIVER_CAPTURE] so it stays measurable: the two would need different
   * fixes.
   */
  RECEIVER_SUPER_CALL("RECEIVER_SUPER_CALL", reportedToUser = false),

  /** More source value parameters than any `ComposableLambda.invoke` overload supports (0..18). */
  ARITY_UNSUPPORTED("ARITY_UNSUPPORTED", reportedToUser = true),

  /** A surviving frontend default with no `$default` synthetic parameter: an unexpected shape. */
  DEFAULT_NO_SYNTHETIC("DEFAULT_NO_SYNTHETIC", reportedToUser = false),

  /**
   * The body has no `startRestartGroup` envelope and no `$composer` local, i.e. it is not a
   * Compose-lowered restartable composable (a hand-lowered or non-restartable shape). Benign: the
   * pass is fine, this declaration was never adaptable.
   *
   * Contrast [COMPOSER_HOLDER_UNRECOGNIZED], the pathological counterpart.
   */
  NO_COMPOSER_LOCAL("NO_COMPOSER_LOCAL", reportedToUser = false),

  /**
   * The body has a `startRestartGroup` envelope, so it is a restartable composable, but neither
   * known composer-holder shape matched (see `ReloadableAdapterInjector.composerHolderOf`). That
   * means HotSwan does not understand this Compose version's lowering and every composable in the
   * module declines, so `ReloadableAdapterInjector.reportExclusions` escalates it separately. Never
   * repurpose.
   */
  COMPOSER_HOLDER_UNRECOGNIZED("COMPOSER_HOLDER_UNRECOGNIZED", reportedToUser = false),

  /** No recognizable `startRestartGroup` / `endRestartGroup` envelope (not restartable). */
  NO_RESTART_GROUP_ENVELOPE("NO_RESTART_GROUP_ENVELOPE", reportedToUser = true),

  /**
   * A `@Composable` or `CompositionLocal`-valued default argument (`= LocalX.current`,
   * `= someViewModel()`), which opens a slotted `startDefaults()...endDefaults()` group. Relocating
   * that group would perturb the slot structure, so the composable is left native.
   */
  COMPOSABLE_DEFAULT_GROUP("COMPOSABLE_DEFAULT_GROUP", reportedToUser = false),

  /**
   * A default whose expression touches the composer but opens no `startDefaults()` group, typically
   * `p = remember { ... }`, which Compose lowers to `$composer.cache(false) { ... }` in the execute
   * branch. The static-defaults lift must not move such a slot writer. Same policy as
   * [COMPOSABLE_DEFAULT_GROUP], separate code because the fix would differ.
   */
  SLOT_WRITING_DEFAULT("SLOT_WRITING_DEFAULT", reportedToUser = true),

  /** A `$default` parameter but no isolable executed branch (and no `startDefaults` group). */
  DEFAULT_NO_EXEC_BRANCH("DEFAULT_NO_EXEC_BRANCH", reportedToUser = false),

  /** A `$default` parameter but no recognizable `if ($default and <bit> != 0) p = <default>`. */
  DEFAULT_INIT_UNRECOGNIZED("DEFAULT_INIT_UNRECOGNIZED", reportedToUser = false),

  /** The `$default` init references a non-parameter local the splice would delete. */
  DEFAULT_INIT_FOREIGN_CAPTURE("DEFAULT_INIT_FOREIGN_CAPTURE", reportedToUser = false),

  /** The deep copy of the body lost its `$composer` local. Defensive; should be unreachable. */
  COPY_LOST_COMPOSER_LOCAL("COPY_LOST_COMPOSER_LOCAL", reportedToUser = false),

  /** The pure user body could not be isolated from the skip envelope. */
  NO_ISOLABLE_USER_BODY("NO_ISOLABLE_USER_BODY", reportedToUser = false),

  /**
   * The body returns early, so Compose emits a second `endRestartGroup()?.updateScope { ... }`
   * inside the relocated region; relocating it would close the group twice and dropping it would
   * delete the guard clause. Left native when the exit cannot be rewritten.
   */
  EARLY_RETURN_GROUP_EXIT("EARLY_RETURN_GROUP_EXIT", reportedToUser = true),

  /**
   * The extracted and remapped baseline still references an outer local of the enclosing function
   * that the adapter cannot remap (typically a skippable `$dirty` forwarded to a child, or a
   * captured enclosing `val`). Lifting it out would leave a dangling free variable and fail IR
   * validation, so the composable is left native.
   */
  BASELINE_FOREIGN_CAPTURE("BASELINE_FOREIGN_CAPTURE", reportedToUser = false),
}

/**
 * One adapter exclusion, the function-level analogue of [SkipRecord], written to
 * `op-stream-adapter-exclusions.json` (see [AdapterSubjectsManifestWriter.renderExclusions]).
 *
 * @property key the reloadable-subject key (as in `op-stream-adapter-subjects.json`), or null
 *   without an FQN.
 * @property fqName the composable's FQN (falls back to the simple name).
 * @property reasonCode stable enum string (see [AdapterSkipReasonCode]).
 * @property detail the actionable message.
 * @property sourceFile the `.kt` the composable came from, if known.
 * @property callers sorted FQNs of the composables calling this one. The iOS delta router needs
 *   this edge (carrying a caller above a callee excluded for `EARLY_RETURN_GROUP_EXIT` would
 *   crash), and it is recorded for every reason so the host can filter. Defaulted, so older readers
 *   see "no edge known".
 */
internal data class AdapterExclusionRecord(
  val key: String?,
  val fqName: String,
  val reasonCode: AdapterSkipReasonCode,
  val detail: String,
  val sourceFile: String?,
  val callers: List<String> = emptyList(),
)

/**
 * One structured, self-describing skip record. Serialized into `skipped-patterns.json` (see
 * [SkipLogWriter]) for tooling to parse, and reported as one `INFO` compiler line.
 *
 * @property fqClassName the FQN of the skipped user class.
 * @property reasonCode stable enum string (see [SkipReasonCode]).
 * @property detail human, assertion or exception message: the actionable specifics.
 * @property sourceFile the `.kt` the class came from (best effort; may be null for synthesized
 *   files).
 * @property superClass the class's declared superclass FQN, or null if `Any`.
 * @property stage which guard caught it: `"extension"` (a throw during the build) or `"validation"`
 *   (rejected before being added).
 * @property exceptionClass the thrown exception's class name when [stage] is `"extension"`, else
 *   null.
 * @property sourceRanges where the refused code sits in [sourceFile] (one range for a declaration, one per top-level
 *   declaration for a file facade), or empty when there is no user-written text to compare; [SkipManifest]
 *   fingerprints it, so a reload can tell an edit inside the declaration from one beside it. Not in
 *   `skipped-patterns.json`.
 */
internal data class SkipRecord(
  val fqClassName: String,
  val reasonCode: SkipReasonCode,
  val detail: String,
  val sourceFile: String?,
  val superClass: String?,
  val stage: String,
  val exceptionClass: String?,
  val sourceRanges: List<IntRange> = emptyList(),
)
