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

/**
 * Reads the Compose semantics tree for [HotSwanV2Server]'s `0x17` semantics dump and performs its
 * `0x19` input actions: what is on screen and how to act on it (labels, test tags, screen bounds,
 * invokable actions). Backs the IDE's `/api/semantics` endpoint for agent-driving tools.
 *
 * Reflection only: this module has no `android.*` compile references, so like
 * [RecomposerInvalidator] every Android and Compose type is reached by name. That lets the reader
 * live in the core, where the server can call it directly.
 *
 * Threading: every entry point touches the view hierarchy and the Compose `SemanticsOwner`, which
 * are main-thread-confined, so callers must hop to the main thread first (the server does, through
 * its [MainThreadExecutor]).
 *
 * Nothing here throws. Every failure becomes a well-formed reply with a named `reason`, so a caller
 * never gets an empty result without an explanation.
 *
 * The JSON has the same shape as the iOS runtime's (`IosAgentDrivingHandler.buildSemanticsJson`):
 * the `Messages.SemanticsTreeData` fields plus `available` / `reason`, so the IDE handles either
 * platform's payload the same way.
 */
public object ComposeSemanticsReader {

  private const val ANDROID_COMPOSE_VIEW: String = "androidx.compose.ui.platform.AndroidComposeView"
  private const val ACTIVITY_THREAD: String = "android.app.ActivityThread"
  private const val MAX_TEXT: Int = 240
  private const val MAX_NODES: Int = 5000

  /**
   * Refusal for a runtime without an Android view hierarchy (a desktop JVM). Desktop Compose reaches
   * its `SemanticsOwner` through `ComposeScene`, which is not wired here, so this refuses by name
   * instead of returning an empty tree that would read as a blank screen.
   */
  internal const val NO_ANDROID_HOST_REASON: String =
    "the semantics dump is implemented for Android hosts only today — this process has no Android " +
      "view hierarchy (Compose Desktop reaches its SemanticsOwner through ComposeScene instead)"

  /** No Activity is resident: the process is backgrounded, or the app has not drawn anything yet. */
  internal const val NO_ACTIVITY_REASON: String =
    "no resident Activity — is the app in the foreground?"

  /** Activities exist but none hosts Compose content (a pure-View screen, or a not-yet-attached one). */
  internal const val NO_COMPOSE_VIEW_REASON: String =
    "no AndroidComposeView on screen — the foreground Activity is not hosting Compose content"

  // Cached reflection handles. These classes are never redefined by the interpreter, so a resolved
  // Method stays valid; each is re-resolved if a different implementation class shows up
  // (`declaringClass.isInstance` guard).
  @Volatile private var semanticsOwnerGetter: Method? = null

  @Volatile private var rootNodeGetter: Method? = null

  @Volatile private var nodeIdGetter: Method? = null

  @Volatile private var nodeConfigGetter: Method? = null

  @Volatile private var nodeChildrenGetter: Method? = null

  @Volatile private var nodeBoundsGetter: Method? = null

  @Volatile private var keyNameGetter: Method? = null

  @Volatile private var rectLeft: Method? = null

  @Volatile private var rectTop: Method? = null

  @Volatile private var rectRight: Method? = null

  @Volatile private var rectBottom: Method? = null

  @Volatile private var actionGetter: Method? = null

  // ── 0x17: the semantics dump ─────────────────────────────────────────────────────────────────

  /**
   * Walks every on-screen `AndroidComposeView`'s merged semantics tree into the `0x18` payload: a
   * flat node list joined by `parentId`, with bounds in screen pixels (usable directly for an adb tap).
   *
   * Every degradation (no host, no Activity, no Compose view, a throwing walk) returns the
   * `available:false` form with a `reason`. `available:true` with an empty `nodes` array means Compose
   * is on screen and published nothing.
   *
   * Must be called on the main thread.
   */
  public fun collectTreeJson(classLoader: ClassLoader): String {
    val activities = try {
      currentActivities(classLoader)
    } catch (e: Throwable) {
      return unavailableTreeJson("could not enumerate Activities: ${describe(e)}")
    }
    if (activities == null) return unavailableTreeJson(NO_ANDROID_HOST_REASON)
    if (activities.isEmpty()) return unavailableTreeJson(NO_ACTIVITY_REASON)

    val nodes = ArrayList<SemanticsNode>()
    var sawComposeView = false
    try {
      for (activity in activities) {
        if (nodes.size >= MAX_NODES) break
        val decor = decorViewOf(activity) ?: continue
        val composeViews = ArrayList<Any>()
        findComposeViews(decor, composeViews)
        for (composeView in composeViews) {
          if (nodes.size >= MAX_NODES) break
          sawComposeView = true
          val owner = resolveSemanticsOwner(composeView) ?: continue
          val root = resolveRootNode(owner) ?: continue
          // `boundsInRoot` is relative to this AndroidComposeView's content; adding the view's
          // on-screen location converts to screen pixels, which is what an adb tap needs.
          walkNode(root, -1, locationOnScreen(composeView), nodes)
        }
      }
    } catch (e: Throwable) {
      return unavailableTreeJson("the semantics walk failed: ${describe(e)}")
    }
    if (!sawComposeView) return unavailableTreeJson(NO_COMPOSE_VIEW_REASON)
    return buildTreeJson(nodes, reason = null)
  }

  // ── 0x19: invoke one semantics action ────────────────────────────────────────────────────────

  /**
   * Invokes [action] (`click` / `longClick` / `scroll` / `scrollToIndex` / `setText`) on the node with
   * [nodeId] and returns the `0x1A` payload (`{"success":…,"errorMessage":…}`).
   *
   * A `false` always comes with a message saying why: node gone, action absent, missing argument, or
   * a throwing action lambda. Must be called on the main thread.
   */
  public fun performActionJson(
    classLoader: ClassLoader,
    nodeId: Int,
    action: String,
    args: Map<String, String>,
  ): String {
    val activities = try {
      currentActivities(classLoader)
    } catch (e: Throwable) {
      return actionJson(false, "could not enumerate Activities: ${describe(e)}")
    }
    if (activities == null) return actionJson(false, NO_ANDROID_HOST_REASON)
    if (activities.isEmpty()) return actionJson(false, NO_ACTIVITY_REASON)
    return try {
      val node = findNodeById(activities, nodeId)
        ?: return actionJson(
          false,
          "node $nodeId is not on screen — pull a fresh semantics tree (ids change when the UI recomposes)",
        )
      val config = readConfig(node)
      val ok = when (action) {
        "click" -> invokeFunction0(config, "OnClick")
        "longClick" -> invokeFunction0(config, "OnLongClick")
        "scroll" -> invokeFunction2(
          config,
          "ScrollBy",
          args["dx"]?.toFloatOrNull() ?: 0f,
          args["dy"]?.toFloatOrNull() ?: 0f,
        )
        "scrollToIndex" -> {
          val index = args["index"]?.toIntOrNull()
            ?: return actionJson(false, "scrollToIndex requires an integer 'index' argument")
          invokeFunction1(config, "ScrollToIndex", index)
        }
        "setText" -> {
          val annotated = buildAnnotatedString(args["text"] ?: "")
            ?: return actionJson(false, "could not build an AnnotatedString for SetText on this Compose version")
          invokeFunction1(config, "SetText", annotated)
        }
        else -> return actionJson(
          false,
          "unknown action '$action' — expected click, longClick, scroll, scrollToIndex or setText",
        )
      }
      actionJson(
        ok,
        if (ok) {
          null
        } else {
          "node $nodeId publishes no '$action' semantics action (check the node's `actions` list)"
        },
      )
    } catch (e: Throwable) {
      actionJson(false, "the semantics action threw: ${describe(e)}")
    }
  }

  // ── Wire shapes ──────────────────────────────────────────────────────────────────────────────

  /** One collected node: the `Messages.SemanticsTreeNode` fields, kept local so the core needs no
   *  serialization dependency (the payload is built by hand). */
  internal data class SemanticsNode(
    val id: Int,
    val parentId: Int,
    val text: String,
    val contentDescription: String,
    val testTag: String,
    val role: String,
    val bounds: List<Int>,
    val actions: List<String>,
  )

  /** The `available:false` + [reason] form of the `0x18` payload. Pure. */
  public fun unavailableTreeJson(reason: String): String = buildTreeJson(null, reason)

  /**
   * The `0x18` payload. `null` [nodes] means no tree (`available:false` with [reason]); an empty list
   * is a real, empty dump (`available:true`). Same shape as the iOS runtime's. Pure.
   */
  internal fun buildTreeJson(nodes: List<SemanticsNode>?, reason: String?): String = buildString {
    val list = nodes ?: emptyList()
    append("{\"nodeCount\":").append(list.size)
    append(",\"nodes\":[")
    list.forEachIndexed { i, n ->
      if (i > 0) append(',')
      append("{\"id\":").append(n.id)
      append(",\"parentId\":").append(n.parentId)
      append(",\"text\":").append(jsonString(n.text))
      append(",\"contentDescription\":").append(jsonString(n.contentDescription))
      append(",\"testTag\":").append(jsonString(n.testTag))
      append(",\"role\":").append(jsonString(n.role))
      append(",\"bounds\":[").append(n.bounds.joinToString(",")).append(']')
      append(",\"actions\":[")
      n.actions.forEachIndexed { j, a ->
        if (j > 0) append(',')
        append(jsonString(a))
      }
      append("]}")
    }
    append(']')
    append(",\"timestamp\":").append(System.currentTimeMillis())
    append(",\"available\":").append(nodes != null)
    if (nodes == null) append(",\"reason\":").append(jsonString(reason ?: "unavailable"))
    append('}')
  }

  /** The `0x1A` payload. `errorMessage` is omitted on success, as on iOS. Pure. */
  public fun actionJson(success: Boolean, errorMessage: String?): String = buildString {
    append("{\"success\":").append(success)
    if (errorMessage != null) append(",\"errorMessage\":").append(jsonString(errorMessage))
    append('}')
  }

  /** `SimpleName: message`: enough for a caller to act on, without a stack trace on the wire. */
  private fun describe(t: Throwable): String {
    val name = t.javaClass.simpleName.ifEmpty { t.javaClass.name }
    val msg = t.message
    return if (msg.isNullOrBlank()) name else "$name: $msg"
  }

  internal fun jsonString(s: String): String = buildString(s.length + 2) {
    append('"')
    for (ch in s) {
      when {
        ch == '"' -> append("\\\"")
        ch == '\\' -> append("\\\\")
        ch == '\n' -> append("\\n")
        ch == '\r' -> append("\\r")
        ch == '\t' -> append("\\t")
        ch.code < 0x20 -> append(String.format("\\u%04x", ch.code))
        else -> append(ch)
      }
    }
    append('"')
  }

  // ── Android host reflection (no `android.*` compile references) ──────────────────────────────

  /**
   * Every non-finishing resident Activity, or `null` when the process has no `ActivityThread` at all
   * (a desktop JVM, which is a different answer from an empty list on Android).
   */
  private fun currentActivities(classLoader: ClassLoader): List<Any>? {
    val activityThread = try {
      Class.forName(ACTIVITY_THREAD, false, classLoader)
    } catch (_: Throwable) {
      return null
    }
    val current = activityThread.getMethod("currentActivityThread").invoke(null) ?: return emptyList()
    val activities = activityThread.getDeclaredField("mActivities")
      .apply { isAccessible = true }
      .get(current) ?: return emptyList()
    val records = activities.javaClass.getMethod("values").invoke(activities) as? Collection<*>
      ?: return emptyList()
    val result = ArrayList<Any>(records.size)
    for (record in records) {
      record ?: continue
      try {
        val activity = record.javaClass.getDeclaredField("activity")
          .apply { isAccessible = true }
          .get(record) ?: continue
        val finishing = activity.javaClass.getMethod("isFinishing").invoke(activity) as? Boolean ?: false
        if (!finishing) result.add(activity)
      } catch (_: Throwable) {
      }
    }
    return result
  }

  /** `activity.getWindow().getDecorView()`, or null when the window is not attached yet. */
  private fun decorViewOf(activity: Any): Any? = try {
    val window = activity.javaClass.getMethod("getWindow").invoke(activity)
    window?.let { it.javaClass.getMethod("getDecorView").invoke(it) }
  } catch (_: Throwable) {
    null
  }

  /**
   * Collects every `AndroidComposeView` under [view], depth first. A view that answers
   * `getChildCount()` is treated as a container, which avoids naming `android.view.ViewGroup` and is
   * just as precise.
   */
  private fun findComposeViews(view: Any, out: MutableList<Any>) {
    if (view.javaClass.name == ANDROID_COMPOSE_VIEW) {
      out.add(view)
      // An AndroidComposeView's children are Compose-internal, never another composition root.
      return
    }
    val count = try {
      view.javaClass.getMethod("getChildCount").invoke(view) as? Int ?: return
    } catch (_: Throwable) {
      return // a leaf View: `getChildCount` is declared on ViewGroup only
    }
    val getChildAt = try {
      view.javaClass.getMethod("getChildAt", Int::class.javaPrimitiveType)
    } catch (_: Throwable) {
      return
    }
    for (i in 0 until count) {
      val child = try { getChildAt.invoke(view, i) } catch (_: Throwable) { null } ?: continue
      findComposeViews(child, out)
    }
  }

  /** `view.getLocationOnScreen(int[2])`: the offset that turns root-space bounds into screen pixels. */
  private fun locationOnScreen(view: Any): IntArray {
    val offset = IntArray(2)
    try {
      view.javaClass.getMethod("getLocationOnScreen", IntArray::class.java).invoke(view, offset)
    } catch (_: Throwable) {
    }
    return offset
  }

  // ── Compose semantics reflection ─────────────────────────────────────────────────────────────

  private fun walkNode(node: Any, parentId: Int, offset: IntArray, out: MutableList<SemanticsNode>) {
    if (out.size >= MAX_NODES) return
    val id = readNodeId(node) ?: return

    var text = ""
    var contentDescription = ""
    var testTag = ""
    var role = ""
    val actions = ArrayList<String>()

    try {
      val config = readConfig(node)
      if (config is Iterable<*>) {
        for (entry in config) {
          val e = entry as? Map.Entry<*, *> ?: continue
          val key = e.key ?: continue
          val name = readKeyName(key) ?: continue
          val value = e.value
          when (name) {
            "Text" -> if (text.isEmpty()) text = joinToText(value)
            "EditableText" -> if (text.isEmpty()) text = value?.toString()?.take(MAX_TEXT) ?: ""
            "ContentDescription" -> contentDescription = joinToText(value)
            "TestTag" -> testTag = (value as? String) ?: ""
            "Role" -> role = value?.toString() ?: ""
            else -> {
              // Any property whose value is an AccessibilityAction is invokable (OnClick,
              // OnLongClick, ScrollBy, ScrollToIndex, SetText, ...). Record its name.
              if ((value?.javaClass?.name ?: "").endsWith("AccessibilityAction")) actions.add(name)
            }
          }
        }
      }
    } catch (_: Throwable) {
    }

    out.add(
      SemanticsNode(
        id = id,
        parentId = parentId,
        text = text,
        contentDescription = contentDescription,
        testTag = testTag,
        role = role,
        bounds = readScreenBounds(node, offset),
        actions = actions,
      ),
    )

    try {
      val children = readChildren(node)
      if (children is List<*>) {
        for (child in children) {
          child ?: continue
          walkNode(child, id, offset, out)
        }
      }
    } catch (_: Throwable) {
    }
  }

  private fun findNodeById(activities: List<Any>, nodeId: Int): Any? {
    for (activity in activities) {
      val decor = decorViewOf(activity) ?: continue
      val composeViews = ArrayList<Any>()
      findComposeViews(decor, composeViews)
      for (composeView in composeViews) {
        val owner = resolveSemanticsOwner(composeView) ?: continue
        val root = resolveRootNode(owner) ?: continue
        findNodeRecursive(root, nodeId)?.let { return it }
      }
    }
    return null
  }

  private fun findNodeRecursive(node: Any, targetId: Int): Any? {
    if (readNodeId(node) == targetId) return node
    val children = try { readChildren(node) } catch (_: Throwable) { return null }
    if (children is List<*>) {
      for (child in children) {
        child ?: continue
        findNodeRecursive(child, targetId)?.let { return it }
      }
    }
    return null
  }

  private fun joinToText(value: Any?): String = when (value) {
    null -> ""
    is List<*> -> value.joinToString(" ") { it?.toString() ?: "" }.trim().take(MAX_TEXT)
    else -> value.toString().take(MAX_TEXT)
  }

  private fun resolveSemanticsOwner(composeView: Any): Any? = try {
    var m = semanticsOwnerGetter
    if (m == null || !m.declaringClass.isInstance(composeView)) {
      m = composeView.javaClass.getMethod("getSemanticsOwner")
      semanticsOwnerGetter = m
    }
    m.invoke(composeView)
  } catch (_: Throwable) {
    null
  }

  private fun resolveRootNode(owner: Any): Any? = try {
    var m = rootNodeGetter
    if (m == null || !m.declaringClass.isInstance(owner)) {
      m = owner.javaClass.getMethod("getRootSemanticsNode")
      rootNodeGetter = m
    }
    m.invoke(owner)
  } catch (_: Throwable) {
    null
  }

  private fun readNodeId(node: Any): Int? = try {
    var m = nodeIdGetter
    if (m == null || !m.declaringClass.isInstance(node)) {
      m = node.javaClass.getMethod("getId")
      nodeIdGetter = m
    }
    m.invoke(node) as? Int
  } catch (_: Throwable) {
    null
  }

  private fun readConfig(node: Any): Any? {
    var m = nodeConfigGetter
    if (m == null || !m.declaringClass.isInstance(node)) {
      m = node.javaClass.getMethod("getConfig")
      nodeConfigGetter = m
    }
    return m.invoke(node)
  }

  private fun readChildren(node: Any): Any? {
    var m = nodeChildrenGetter
    if (m == null || !m.declaringClass.isInstance(node)) {
      m = node.javaClass.getMethod("getChildren")
      nodeChildrenGetter = m
    }
    return m.invoke(node)
  }

  private fun readKeyName(key: Any): String? = try {
    var m = keyNameGetter
    if (m == null || !m.declaringClass.isInstance(key)) {
      m = key.javaClass.getMethod("getName")
      keyNameGetter = m
    }
    m.invoke(key) as? String
  } catch (_: Throwable) {
    null
  }

  private fun readScreenBounds(node: Any, offset: IntArray): List<Int> = try {
    var bm = nodeBoundsGetter
    if (bm == null || !bm.declaringClass.isInstance(node)) {
      bm = node.javaClass.getMethod("getBoundsInRoot")
      nodeBoundsGetter = bm
    }
    val rect = bm.invoke(node)
    if (rect == null) {
      emptyList()
    } else {
      val left = rectLeft
      if (left == null || !left.declaringClass.isInstance(rect)) {
        val rc = rect.javaClass
        rectLeft = rc.getMethod("getLeft")
        rectTop = rc.getMethod("getTop")
        rectRight = rc.getMethod("getRight")
        rectBottom = rc.getMethod("getBottom")
      }
      listOf(
        (offset[0] + (rectLeft!!.invoke(rect) as Float)).toInt(),
        (offset[1] + (rectTop!!.invoke(rect) as Float)).toInt(),
        (offset[0] + (rectRight!!.invoke(rect) as Float)).toInt(),
        (offset[1] + (rectBottom!!.invoke(rect) as Float)).toInt(),
      )
    }
  } catch (_: Throwable) {
    emptyList()
  }

  /** The action lambda (`AccessibilityAction.action`) published under [keyName], or null. */
  private fun actionLambda(config: Any?, keyName: String): Any? {
    if (config !is Iterable<*>) return null
    for (entry in config) {
      val e = entry as? Map.Entry<*, *> ?: continue
      val key = e.key ?: continue
      if (readKeyName(key) != keyName) continue
      val accessibilityAction = e.value ?: return null
      return try {
        var m = actionGetter
        if (m == null || !m.declaringClass.isInstance(accessibilityAction)) {
          m = accessibilityAction.javaClass.getMethod("getAction")
          actionGetter = m
        }
        m.invoke(accessibilityAction)
      } catch (_: Throwable) {
        null
      }
    }
    return null
  }

  private fun invokeFunction0(config: Any?, keyName: String): Boolean {
    val fn = actionLambda(config, keyName) as? Function0<*> ?: return false
    return (fn.invoke() as? Boolean) ?: true
  }

  @Suppress("UNCHECKED_CAST")
  private fun invokeFunction1(config: Any?, keyName: String, arg: Any?): Boolean {
    val fn = actionLambda(config, keyName) as? Function1<Any?, *> ?: return false
    return (fn.invoke(arg) as? Boolean) ?: true
  }

  @Suppress("UNCHECKED_CAST")
  private fun invokeFunction2(config: Any?, keyName: String, a1: Any?, a2: Any?): Boolean {
    val fn = actionLambda(config, keyName) as? Function2<Any?, Any?, *> ?: return false
    return (fn.invoke(a1, a2) as? Boolean) ?: true
  }

  /**
   * Builds an `androidx.compose.ui.text.AnnotatedString` reflectively. Compose 1.7+ dropped the
   * one-argument `(String)` constructor for `(text, spanStyles, paragraphStyles)`; try that first,
   * then the older one.
   */
  private fun buildAnnotatedString(text: String): Any? {
    val cls = try {
      Class.forName("androidx.compose.ui.text.AnnotatedString")
    } catch (_: Throwable) {
      return null
    }
    try {
      return cls.getConstructor(String::class.java, List::class.java, List::class.java)
        .newInstance(text, emptyList<Any>(), emptyList<Any>())
    } catch (_: Throwable) {
    }
    return try {
      cls.getConstructor(String::class.java).newInstance(text)
    } catch (_: Throwable) {
      null
    }
  }
}
