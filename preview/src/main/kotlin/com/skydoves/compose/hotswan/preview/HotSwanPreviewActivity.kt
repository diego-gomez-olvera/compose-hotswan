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
package com.skydoves.compose.hotswan.preview

import android.os.Bundle
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity

/**
 * Renders a single @Preview composable in isolation. Launched by the HotSwan IDE plugin via:
 *   adb shell am start -n <package>/com.skydoves.compose.hotswan.preview.HotSwanPreviewActivity
 *     --es composable "com.example.app.MyScreenPreview"
 *
 * The composable function is found via reflection and invoked inside setContent {}. The Activity runs in
 * the app's own process, so DI (Hilt, Koin), network, database and other dependencies are available.
 */
public class HotSwanPreviewActivity : ComponentActivity() {

  @Volatile private var errorMessage: String? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    // Show an error screen instead of killing the process when a preview crashes.
    val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
      val root = generateSequence(throwable) { it.cause }.last()
      System.err.println("[HotSwanPreview] Crashed: ${root.message}")
      try {
        val errorIntent = android.content.Intent(this, HotSwanPreviewActivity::class.java)
        errorIntent.putExtra("error", "Preview crashed:\n\n${root.javaClass.simpleName}: ${root.message}")
        errorIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
        startActivity(errorIntent)
        Thread.setDefaultUncaughtExceptionHandler(defaultHandler)
        android.os.Process.killProcess(android.os.Process.myPid())
      } catch (_: Exception) {
        defaultHandler?.uncaughtException(thread, throwable)
      }
    }

    val errorFromCrash = intent?.getStringExtra("error")
    if (errorFromCrash != null) {
      showError(errorFromCrash)
      return
    }

    val composableFqName = intent?.getStringExtra("composable")
    if (composableFqName.isNullOrEmpty()) {
      showError("No composable specified")
      return
    }

    try {
      // Top-level functions compile to `<File>Kt.<method>`, e.g. "com.example.app.ScreenKt.MyScreenPreview".
      val lastDot = composableFqName.lastIndexOf('.')
      if (lastDot < 0) {
        showError("Invalid composable name: $composableFqName")
        return
      }
      val className = composableFqName.substring(0, lastDot)
      val methodName = composableFqName.substring(lastDot + 1)

      val clazz = Class.forName(className)

      // Find the composable method (the Compose compiler adds `$composer`/`$changed`). Exact name first, then
      // `$default`, then a prefix match sorted by length and name, so `FooPreview` never resolves to
      // `FooPreviewDark` and the fallback (for mangled names) is deterministic.
      val declared = clazz.declaredMethods
      val method = declared.firstOrNull { it.name == methodName }
        ?: declared.firstOrNull { it.name == "$methodName\$default" }
        ?: declared.filter { it.name.startsWith(methodName) }
          .sortedWith(compareBy({ it.name.length }, { it.name }))
          .firstOrNull()

      if (method == null) {
        showError("Method '$methodName' not found in '$className'")
        return
      }

      val composeViewClass = Class.forName("androidx.compose.ui.platform.ComposeView")
      val composeView = composeViewClass.getConstructor(android.content.Context::class.java).newInstance(this)

      // ComposeView.setContent takes a @Composable () -> Unit; the preview is invoked reflectively inside it.
      val setContentMethod = composeViewClass.methods.firstOrNull { it.name == "setContent" }
      if (setContentMethod != null) {
        method.isAccessible = true

        // Pre-flight: a dry run with a null Composer surfaces a missing class before Compose opens any groups.
        try {
          Class.forName(method.declaringClass.name, true, clazz.classLoader)
          method.invoke(null, *Array(method.parameterTypes.size) { null })
        } catch (e: java.lang.reflect.InvocationTargetException) {
          val cause = e.cause
          if (cause is NoClassDefFoundError || cause is ClassNotFoundException) {
            showError("Missing dependency for Preview:\n\n${cause.message}\n\nMake sure all Preview dependencies are included in the debug build.")
            return
          }
          // Any other failure (typically an NPE from the null Composer) means class loading succeeded.
        } catch (e: NoClassDefFoundError) {
          showError("Missing class: ${e.message}")
          return
        } catch (_: Exception) {
          // Expected: the null Composer causes an NPE, which means class loading succeeded.
        }

        val composableLambda = createComposableLambda(method, clazz)
        setContentMethod.invoke(composeView, composableLambda)
        setContentView(composeView as android.view.View)

        println("[HotSwanPreview] Rendering: $composableFqName")
      } else {
        showError("ComposeView.setContent not found")
      }
    } catch (e: Exception) {
      showError("Failed to render: ${e.message}\n${e.stackTraceToString().take(500)}")
    }
  }

  /**
   * Create a @Composable lambda that invokes the preview method.
   * Uses the Compose runtime's internal ComposableLambdaImpl or Function2 interface.
   */
  private fun createComposableLambda(method: java.lang.reflect.Method, ownerClass: Class<*>): Any {
    val previewParamValues = resolvePreviewParameters(method)

    // The compiled form of `@Composable () -> Unit` is `Function2<Composer, Int, Unit>`.
    return java.lang.reflect.Proxy.newProxyInstance(
      ownerClass.classLoader,
      arrayOf(Class.forName("kotlin.jvm.functions.Function2")),
    ) { _, proxyMethod, args ->
      if (proxyMethod.name == "invoke" && args != null && args.size >= 2) {
        val composer = args[0] // Composer
        val changed = args[1] as? Int ?: 0 // $changed flag

        try {
          val paramTypes = method.parameterTypes
          val userParamCount = previewParamValues.size
          // Compiled signature: [userParams...] Composer Int [Int (default mask)]
          val callArgs = arrayOfNulls<Any>(paramTypes.size)
          for (i in 0 until userParamCount) {
            callArgs[i] = previewParamValues[i]
          }
          if (paramTypes.size >= userParamCount + 2) {
            callArgs[userParamCount] = composer
            callArgs[userParamCount + 1] = changed
          }
          for (i in (userParamCount + 2) until paramTypes.size) {
            callArgs[i] = 0
          }
          method.invoke(null, *callArgs)
        } catch (e: Throwable) {
          val cause = if (e is java.lang.reflect.InvocationTargetException) e.cause ?: e else e
          System.err.println("[HotSwanPreview] Composable failed: ${cause.javaClass.simpleName}: ${cause.message}")
          // A missing class usually means a preview dependency is not in the debug APK; show the error screen.
          val rootCause = generateSequence(cause) { it.cause }.last()
          if (rootCause is ClassNotFoundException || rootCause is NoClassDefFoundError) {
            val missingClass = rootCause.message
              ?.substringAfterLast("/")
              ?.substringAfterLast(".")
              ?.replace(";", "")
              ?: "unknown"
            errorMessage = "Missing class: $missingClass\n\n" +
              "This @Preview function uses a class that is not included in the debug APK. " +
              "Make sure the dependency is added as 'debugImplementation' (not 'testImplementation')."
            // Not rethrown: Compose renders nothing and the error screen flow picks up errorMessage.
          } else {
            errorMessage = "${cause.javaClass.simpleName}: ${cause.message}"
            throw RuntimeException(cause)
          }
        }
      }
      Unit
    }
  }

  /**
   * Resolve @PreviewParameter annotations on the method.
   * For each @PreviewParameter, instantiate the provider and take the first value.
   */
  private fun resolvePreviewParameters(method: java.lang.reflect.Method): List<Any?> {
    val annotations = method.parameterAnnotations
    val result = mutableListOf<Any?>()
    for (paramAnnotations in annotations) {
      val previewParam = paramAnnotations.firstOrNull {
        it.annotationClass.qualifiedName == "androidx.compose.ui.tooling.preview.PreviewParameter" ||
          it.javaClass.name == "androidx.compose.ui.tooling.preview.PreviewParameter"
      }
      if (previewParam != null) {
        try {
          val providerMethod = previewParam.javaClass.getMethod("provider")

          @Suppress("UNCHECKED_CAST")
          val providerClass = providerMethod.invoke(previewParam) as Class<*>
          val provider = providerClass.getDeclaredConstructor().newInstance()
          // PreviewParameterProvider has a `values: Sequence<T>` property
          val valuesMethod = providerClass.methods.firstOrNull { it.name == "getValues" }
          if (valuesMethod != null) {
            val sequence = valuesMethod.invoke(provider) // Sequence<T>
            val iteratorMethod = sequence.javaClass.methods.firstOrNull { it.name == "iterator" }
            if (iteratorMethod != null) {
              val iterator = iteratorMethod.invoke(sequence) as Iterator<*>
              if (iterator.hasNext()) {
                result.add(iterator.next())
                continue
              }
            }
          }
          result.add(null)
        } catch (e: Exception) {
          System.err.println("[HotSwanPreview] Failed to resolve @PreviewParameter: ${e.message}")
          result.add(null)
        }
      } else {
        // Not a @PreviewParameter, stop (remaining params are Composer/changed/default)
        break
      }
    }
    return result
  }

  private fun showError(message: String) {
    System.err.println("[HotSwanPreview] Error: $message")
    val frame = FrameLayout(this)
    val text = TextView(this).apply {
      text = "HotSwan Preview Error:\n\n$message"
      textSize = 14f
      setPadding(32, 64, 32, 32)
    }
    frame.addView(text, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    setContentView(frame)
  }
}
