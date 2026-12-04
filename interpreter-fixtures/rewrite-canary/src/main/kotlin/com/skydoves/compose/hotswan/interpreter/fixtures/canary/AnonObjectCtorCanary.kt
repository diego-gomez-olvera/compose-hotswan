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
package com.skydoves.compose.hotswan.interpreter.fixtures.canary

/**
 * Regression fixture for `ClassSplitter.CtorHelperTransformer`: a constructor that initializes a property with
 * an anonymous object capturing `this`. When the constructor is copied into a `hotswanInit` helper, the nested
 * object's own `<init>` must keep its delegating `super()` call; otherwise the backend fails with "Expected
 * exactly one delegating constructor call but 0 encountered". The transformer therefore only rewrites the
 * user class's own constructor (`nestedClassDepth`).
 */
interface ManagerCallback {
  fun show()
  fun dismiss(event: Int)
}

class AnonObjectCtorCanary private constructor(
  private val tag: String,
  private val flag: Boolean,
) {
  private var counter = 0

  // An anonymous object capturing `this`, deep-copied into `AnonObjectCtorCanary_INTERP.hotswanInit`.
  private val cb: ManagerCallback = object : ManagerCallback {
    override fun show() {
      counter = if (flag) 1 else 0
    }

    override fun dismiss(event: Int) {
      counter = event + tag.length
    }
  }

  init {
    counter = tag.length
  }

  fun trigger() {
    cb.show()
  }
}
