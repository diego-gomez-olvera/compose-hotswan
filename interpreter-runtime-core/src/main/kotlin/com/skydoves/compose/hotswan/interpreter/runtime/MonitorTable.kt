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

import java.util.IdentityHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * Identity-keyed monitor map for the interpreter's MONITORENTER / MONITOREXIT, with Java
 * `synchronized` semantics:
 *  - one lock per object instance, regardless of `equals`, hence [IdentityHashMap];
 *  - re-entrant: [ReentrantLock] lets a thread acquire the same lock repeatedly, with a matching
 *    number of releases;
 *  - release on exception: the compiler emits a handler (`astore tmp; aload obj; monitorexit;
 *    aload tmp; athrow`) around the synchronized body, which [ExceptionTable] handles like any other
 *    handler, so no special unwind code is needed.
 *
 * The map is guarded by `synchronized(locks)` only for lookup; contention happens on the per-object
 * lock, so threads locking different objects never block each other.
 *
 * Locks are never removed: [IdentityHashMap] holds strong references, so every object ever locked
 * stays reachable from this table. A weak identity map would fix that.
 */
internal object MonitorTable {
  private val locks: IdentityHashMap<Any, ReentrantLock> = IdentityHashMap()

  /**
   * Acquires the monitor for [obj], blocking until the calling thread holds it. Re-entrant; call
   * [exit] the same number of times.
   */
  fun enter(obj: Any) {
    val lock = synchronized(locks) {
      locks.getOrPut(obj) { ReentrantLock() }
    }
    lock.lock()
  }

  /**
   * Releases the monitor for [obj]. Throws [IllegalMonitorStateException] if the calling thread does
   * not hold it (JVMS 6.5 monitorexit), and an error if [obj] was never entered (malformed bytecode
   * with an unpaired monitorexit).
   */
  fun exit(obj: Any) {
    val lock = synchronized(locks) {
      locks[obj]
    } ?: error("MONITOREXIT on ${obj.javaClass.name} without a paired MONITORENTER")
    // ReentrantLock.unlock() throws IllegalMonitorStateException when the calling thread does not
    // hold the lock, as JVMS requires.
    lock.unlock()
  }
}
