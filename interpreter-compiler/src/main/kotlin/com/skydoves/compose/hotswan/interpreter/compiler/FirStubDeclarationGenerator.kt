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

import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.extensions.FirDeclarationGenerationExtension

/**
 * FIR declaration phase. Intentionally emits nothing for user classes.
 *
 * The user's source class `Foo` acts as the stub: the IR phase rewrites its method bodies in place to
 * dispatch through `InterpreterDispatcher`, and the original bodies live in a synthetic IR-only sibling
 * `Foo_INTERP` that FIR never sees. Annotation processors (KAPT, KSP, Hilt, Room) therefore see the
 * user's declarations unchanged and need no synthesized declarations.
 *
 * A future synthetic class that processors must see at FIR time would be generated here
 * (`getTopLevelClassIds` + `generateTopLevelClassLikeDeclaration`). Note that the opt-in
 * `@ExperimentalTopLevelDeclarationsGenerationApi` (KT-66735) breaks incremental compilation, so
 * top-level emission must justify that cost.
 *
 * The compiler passes the [FirSession] in through the registrar's `+::FirStubDeclarationGenerator`.
 */
internal class FirStubDeclarationGenerator(
  session: FirSession,
) : FirDeclarationGenerationExtension(session)
