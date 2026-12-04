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

/**
 * Bridge from the interpreter into host ART: the only path by which interpreted code reaches
 * ART-resident code (Compose runtime, kotlin-stdlib, Material 3, anything in the DEX).
 * [ReflectionArtBridge] is the default implementation.
 *
 * Callers box primitives at the boundary: the interpreter pops typed values from its `Frame` and
 * passes them as boxed `Any`.
 *
 * For INVOKESPECIAL `<init>` callers must pass `receiver = null`. The interpreter pushes an
 * [UninitializedToken] on NEW and, once the bridge returns the constructed instance, rebinds every
 * token reference with [Frame.replaceAllRefs].
 */
@InternalHotSwanApi
public interface ArtBridge {

  /**
   * Invokes an ART-resident method.
   *
   * @param opcode JVMS invoke opcode (INVOKEVIRTUAL, INVOKESTATIC, INVOKESPECIAL or INVOKEINTERFACE).
   * @param ownerInternalName JVM internal name of the declaring class (for example `java/lang/String`).
   * @param name method name.
   * @param descriptor JVM method descriptor (for example `(Ljava/lang/String;)V`).
   * @param receiver `null` for a static method, otherwise `this`.
   * @param args boxed arguments in declaration order.
   * @return the boxed return value, or `null` for void.
   */
  public fun invoke(
    opcode: Int,
    ownerInternalName: String,
    name: String,
    descriptor: String,
    receiver: Any?,
    args: Array<Any?>,
  ): Any?

  /** Reads a static field. */
  public fun getStaticField(ownerInternalName: String, name: String, descriptor: String): Any?

  /** Writes a static field. */
  public fun putStaticField(ownerInternalName: String, name: String, descriptor: String, value: Any?)

  /**
   * Reads an instance field. Resolve against [ownerInternalName], the class named in the bytecode
   * (JVMS 4.10.1.9), not `receiver.javaClass`, so a shadowed field resolves to the one the verifier
   * saw.
   */
  public fun getInstanceField(ownerInternalName: String, receiver: Any, name: String, descriptor: String): Any?

  /** Writes an instance field; see [getInstanceField] for the [ownerInternalName] contract. */
  public fun putInstanceField(ownerInternalName: String, receiver: Any, name: String, descriptor: String, value: Any?)

  /**
   * Allocates an uninitialized instance of an ART class for the JVMS NEW opcode.
   *
   * Implementations must not call any constructor: NEW, DUP and INVOKESPECIAL `<init>` are separate
   * steps, and the INVOKESPECIAL handler runs the constructor, so constructing here would initialize
   * twice. Use `sun.misc.Unsafe.allocateInstance(class)` (available on ART via the `theUnsafe` field
   * on every supported API level), not `getDeclaredConstructor().newInstance()` or
   * `Class.newInstance()`.
   */
  public fun allocateInstance(ownerInternalName: String): Any

  /** Resolves an ART `Class<?>` for [internalName] (CHECKCAST / INSTANCEOF). */
  public fun loadArtClass(internalName: String): Class<*>

  /**
   * Runs the ART class's own `<clinit>` (JVMS 5.5 initialization) for [internalName], as a native
   * first active use would. Idempotent: an initialized (or erroneous) class is unaffected. Unlike
   * [loadArtClass], which resolves with `initialize = false` so a CHECKCAST or INSTANCEOF probe
   * cannot run a static initializer.
   *
   * An interpreted `<clinit>` runs under HotSwan's own [ClinitGuard], separate from ART's
   * initialization. Without this call, ART would initialize the class later, nested inside whichever
   * class the interpreted `<clinit>` touched first, inverting the initialization order of the
   * uninstrumented build; a static cycle would then read an unassigned static and cache `null`.
   * Calling this keeps both initializations at the same point.
   */
  public fun initializeArtClass(internalName: String)
}
