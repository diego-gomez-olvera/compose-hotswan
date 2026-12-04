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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

/**
 * Plugin id the pre-compiler registers under. The Gradle plugin's
 * `KotlinCompilerPluginSupportPlugin.getCompilerPluginId()` returns this exact string, so kotlinc routes the
 * matching `-P plugin:<id>:...` options to [InterpreterPreCompilerCommandLineProcessor].
 *
 * Distinct from the main compiler plugin's id (`com.github.skydoves.compose.hotswan.compiler`) so both can be on
 * `kotlinCompilerPluginClasspath` without `META-INF/services` ambiguity.
 */
public const val INTERPRETER_PRE_COMPILER_PLUGIN_ID: String =
  "com.github.skydoves.compose.hotswan.compiler.pre"
