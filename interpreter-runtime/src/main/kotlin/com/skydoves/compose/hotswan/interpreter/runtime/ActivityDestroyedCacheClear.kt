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

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.util.concurrent.ConcurrentHashMap

/**
 * Releases the interpreter's recorded `remember{}` values when an Activity is destroyed. Recorded values can
 * capture the Activity (through interpreted lambdas), and they are held by the process-lifetime dispatcher,
 * so without this a destroyed Activity would stay reachable until the recorder's LRU bound evicted it.
 * (`SoftReference`s would not help: LeakCanary still reports softly reachable Activities as retained.)
 *
 * Only `onActivityDestroyed` acts; clearing on stop or pause would drop state a backgrounded screen still
 * needs across reloads. The clear action is injected, so tests can drive every callback.
 */
internal class ClearRecordedCacheOnActivityDestroyed(
  private val clearRecordedCacheValues: () -> Unit,
) : Application.ActivityLifecycleCallbacks {

  /**
   * Clears every identity (recorded keys carry no Activity reference). Safe: a live screen re-records on its
   * next recomposition, and a missing entry only means a fresh recompute.
   */
  override fun onActivityDestroyed(activity: Activity) {
    clearRecordedCacheValues()
  }

  override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?): Unit = Unit

  override fun onActivityStarted(activity: Activity): Unit = Unit

  override fun onActivityResumed(activity: Activity): Unit = Unit

  override fun onActivityPaused(activity: Activity): Unit = Unit

  override fun onActivityStopped(activity: Activity): Unit = Unit

  override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle): Unit = Unit
}

/** Applications that already carry the hook (identity-based; adds no retention beyond the dispatcher map). */
private val activityDestroyedHookInstalledFor: MutableSet<Application> = ConcurrentHashMap.newKeySet()

/**
 * Registers [ClearRecordedCacheOnActivityDestroyed] once per Application and returns whether this call did.
 * The claim is released if [register] throws (a stubbed Application), so a later attempt can still succeed.
 * [register] is a seam for tests.
 */
internal fun installActivityDestroyedCacheClearOnce(
  application: Application,
  register: (Application.ActivityLifecycleCallbacks) -> Unit =
    application::registerActivityLifecycleCallbacks,
  clearRecordedCacheValues: () -> Unit,
): Boolean {
  if (!activityDestroyedHookInstalledFor.add(application)) return false
  try {
    register(ClearRecordedCacheOnActivityDestroyed(clearRecordedCacheValues))
  } catch (t: Throwable) {
    activityDestroyedHookInstalledFor.remove(application)
    throw t
  }
  return true
}
