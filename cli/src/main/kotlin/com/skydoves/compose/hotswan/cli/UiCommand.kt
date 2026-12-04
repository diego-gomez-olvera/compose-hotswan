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
package com.skydoves.compose.hotswan.cli

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

/**
 * `hotswan ui …`: read the screen as text and drive it. Everything goes through the app's own semantics
 * (`0x17` dump, `0x19` actions), so a tap names a node, not a coordinate that moves with the layout; adb
 * input is the fallback for nodes that publish no action.
 */
internal class UiCommand(private val s: Session) {
  private val out = s.out
  private val args = s.args

  fun run(): Int {
    val sub = args.positional(0) ?: "tree"
    val rest = args.positionals.drop(1)
    return when (sub) {
      "tree", "dump" -> tree()
      "find" -> find(rest)
      "tap", "click" -> tap(rest, long = false)
      "long-tap", "long-click", "longtap" -> tap(rest, long = true)
      "type" -> type(rest)
      "scroll" -> scroll(rest)
      "scroll-to" -> scrollTo(rest)
      "wait" -> waitFor(rest)
      "back" -> press(listOf("back"))
      "press", "key" -> press(rest)
      else -> throw UsageException("unknown `ui` command '$sub'; try tree, find, tap, long-tap, type, scroll, scroll-to, wait, back, press")
    }
  }

  /** [screen] is the window extent from the latest dump; it follows rotation and folding, so it is never cached. */
  private class Context(val adb: Adb, val serial: String, val app: AndroidApp) {
    var screen: Pair<Int, Int>? = null
  }

  private fun context(): Context {
    val adb = s.requireAdb()
    val device = s.device()
    val app = s.androidApp(device.serial)
    s.workspace?.let { ws ->
      runCatching {
        ws.setConfig("app", app.packageName)
        ws.setState(mapOf("device" to device.serial))
      }
    }
    return Context(adb, device.serial, app)
  }

  private fun dump(ctx: Context): UiTree {
    val shot = Capture.semantics(ctx.app.socket)
    val tree = shot.tree ?: throw CliFailure(ExitCode.FAILED, "Could not read the screen: ${shot.error}")
    if (!tree.available) {
      throw CliFailure(ExitCode.NOT_READY, "The app has no readable screen: ${tree.reason}", "Bring the app to the foreground and retry.")
    }
    ctx.screen = tree.extent()
    return tree
  }

  private fun visible(node: UiNode, screen: Pair<Int, Int>?): Boolean = screen == null || UiTree.onScreen(node, screen)

  // ── tree / find ────────────────────────────────────────────────────────────

  private fun tree(): Int {
    args.requireKnown("ui tree", setOf("all", "app"))
    val ctx = context()
    val tree = dump(ctx)
    if (out.json) {
      val nodes = tree.nodes.filter { args.has("all") || it.meaningful }
      out.emit("ui tree", true, ExitCode.OK) {
        put("app", ctx.app.packageName)
        ctx.screen?.let { put("screen", JsonArray(listOf(it.first, it.second).map { v -> kotlinx.serialization.json.JsonPrimitive(v) })) }
        put("nodeCount", tree.nodes.size)
        put("nodes", JsonArray(nodes.map { it.toJson() }))
      }
    } else {
      val outline = tree.outline(all = args.has("all"), screen = ctx.screen)
      out.line(outline.ifEmpty { "(the screen publishes no semantics)" })
    }
    return ExitCode.OK
  }

  private fun find(rest: List<String>): Int {
    args.requireKnown("ui find", setOf("app"))
    val selector = Selector.parse(rest.joinToString(" ").ifEmpty { throw UsageException("usage: hotswan ui find <selector>") })
    val ctx = context()
    val match = Matcher.find(dump(ctx), selector)
    if (out.json) {
      out.emit("ui find", match.nodes.isNotEmpty(), if (match.nodes.isNotEmpty()) ExitCode.OK else ExitCode.NOT_FOUND) {
        if (match.nodes.isEmpty()) {
          put("message", "Nothing on screen matches $selector.")
          put("remedy", "Run `hotswan ui tree` to see the screen.")
        }
        put("selector", selector.toString())
        put("tier", match.tier)
        put("nodes", JsonArray(match.nodes.map { it.toJson() }))
      }
    } else if (match.nodes.isEmpty()) {
      out.line("${out.failMark} nothing matches $selector")
    } else {
      match.nodes.forEach { out.line(UiTree.describe(it, ctx.screen)) }
    }
    return if (match.nodes.isEmpty()) ExitCode.NOT_FOUND else ExitCode.OK
  }

  // ── tap / long-tap ─────────────────────────────────────────────────────────

  private fun tap(rest: List<String>, long: Boolean): Int {
    args.requireKnown(if (long) "ui long-tap" else "ui tap", setOf("index", "app", "shot", "max-width", "no-record"))
    val raw = rest.joinToString(" ").ifEmpty { throw UsageException("usage: hotswan ui tap <text | tag=… | desc=… | #id | @x,y>") }
    val ctx = context()
    val verb = if (long) "long-tap" else "tap"
    parsePoint(raw)?.let { (x, y) ->
      val ok = if (long) ctx.adb.longPress(ctx.serial, x, y).ok else ctx.adb.tap(ctx.serial, x, y).ok
      return finishAction(ctx, ok, verb, "($x,$y)", method = "adb", node = null, message = if (ok) null else "adb input failed", step = Step.of(verb, positionals = listOf("@$x,$y")))
    }
    val tree = dump(ctx)
    val node = pick(tree, Selector.parse(raw), ctx.screen)
    val action = if (long) "OnLongClick" else "OnClick"
    val target = tree.actionTarget(node, action)
    if (target != null) {
      val reply = ctx.app.socket.action(target.id, if (long) "longClick" else "click")
      val (ok, error) = actionOutcome(reply)
      if (ok) return finishAction(ctx, true, verb, UiTree.describe(target), "semantics", target, null, step = Step.of(verb, positionals = listOf(Journeys.stableSelector(tree, target))))
      out.debug("in-app $verb failed ($error); falling back to an adb tap")
    }
    // No node on the path publishes the action (a raw pointerInput, for one): tap its centre instead.
    val ok = if (long) ctx.adb.longPress(ctx.serial, node.centerX, node.centerY).ok else ctx.adb.tap(ctx.serial, node.centerX, node.centerY).ok
    return finishAction(ctx, ok, verb, UiTree.describe(node), "adb", node, if (ok) null else "adb input failed", step = Step.of(verb, positionals = listOf(Journeys.stableSelector(tree, node))))
  }

  /** `@540,1200` as a raw point. The `@` is required: a label such as `1,000` is text, not a coordinate. */
  private fun parsePoint(raw: String): Pair<Int, Int>? {
    val m = Regex("^@\\s*(\\d+)\\s*,\\s*(\\d+)$").find(raw.trim()) ?: return null
    return m.groupValues[1].toInt() to m.groupValues[2].toInt()
  }

  /**
   * One node for [selector]. Several matches are only resolved when they are the same target (a label
   * inside its button); otherwise the caller must disambiguate with `--index`, never a silent guess.
   */
  private fun pick(tree: UiTree, selector: Selector, screen: Pair<Int, Int>?): UiNode {
    val match = Matcher.find(tree, selector)
    if (match.nodes.isEmpty()) {
      val near = tree.nodes.filter { it.label.isNotEmpty() }.map { it.label }.distinct()
        .sortedBy { Args.editDistance(it.lowercase(), selector.value.lowercase()) }.take(5)
      throw CliFailure(
        ExitCode.NOT_FOUND,
        "Nothing on screen matches $selector.",
        if (near.isEmpty()) "Run `hotswan ui tree` to see the screen." else "On screen: ${near.joinToString { "\"$it\"" }}. Run `hotswan ui tree` for all.",
      )
    }
    val visible = screen?.let { sc -> match.nodes.filter { UiTree.onScreen(it, sc) } }?.ifEmpty { null } ?: match.nodes
    args.int("index")?.let { i ->
      return visible.getOrNull(i - 1) ?: throw CliFailure(ExitCode.NOT_FOUND, "--index $i is out of range: $selector matches ${visible.size}.")
    }
    val targets = visible.groupBy { tree.actionTarget(it, "OnClick")?.id ?: it.id }
    if (targets.size == 1) return visible.first()
    throw CliFailure(
      ExitCode.NOT_FOUND,
      "$selector matches ${visible.size} nodes:\n" + visible.take(8).mapIndexed { i, n -> "  ${i + 1}. ${UiTree.describe(n, screen)}" }.joinToString("\n"),
      "Pick one with --index <n>, or use a more specific selector (text=…, tag=…, #id).",
    )
  }

  private fun actionOutcome(reply: FrameReply): Pair<Boolean, String?> = when (reply) {
    is FrameReply.Data -> {
      val o = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(reply.text) as JsonObject }.getOrNull()
      val ok = o?.get("success")?.jsonPrimitive?.booleanOrNull == true
      ok to (o?.get("errorMessage")?.jsonPrimitive?.contentOrNull ?: if (o == null) "unreadable reply" else null)
    }
    is FrameReply.Unsupported -> false to "the app's runtime predates input actions"
    is FrameReply.Unavailable -> false to reply.reason
  }

  /**
   * Reports one action. A successful one is also appended to the app session's trail as [step], unless it is
   * a replay (`--no-record`), so `hotswan journey save` can turn the path to this screen into a journey.
   */
  private fun finishAction(
    ctx: Context,
    ok: Boolean,
    verb: String,
    what: String,
    method: String,
    node: UiNode?,
    message: String?,
    step: Step? = null,
  ): Int {
    if (ok && step != null && !args.has("no-record")) {
      s.workspace?.let { ws -> runCatching { Journeys(ws).record(ctx.app.heartbeat.sessionId, ctx.app.packageName, step) } }
    }
    var shot: File? = null
    if (ok && args.has("shot")) {
      Thread.sleep(SETTLE_MS)
      shot = saveShot(ctx)
    }
    if (out.json) {
      out.emit("ui $verb", ok, if (ok) ExitCode.OK else ExitCode.FAILED) {
        put("method", method)
        node?.let { put("node", it.toJson()) }
        message?.let { put("message", it) }
        shot?.let { put("screenshot", it.absolutePath) }
      }
    } else {
      out.line(if (ok) "${out.okMark} $verb $what ${out.dim("($method)")}" else "${out.failMark} $verb $what failed: $message")
      shot?.let { out.line(out.cyan("→ ${it.path}")) }
    }
    return if (ok) ExitCode.OK else ExitCode.FAILED
  }

  private fun saveShot(ctx: Context): File? {
    val shot = Capture.android(ctx.adb, ctx.serial)
    val image = shot.image ?: return null
    val file = ScreenshotCommand.defaultFile(s)
    ImageDiff.writePng(ImageDiff.scaled(image.toBufferedImage(), args.int("max-width") ?: 720), file)
    return file
  }

  // ── type ───────────────────────────────────────────────────────────────────

  private fun type(rest: List<String>): Int {
    args.requireKnown("ui type", setOf("index", "app", "shot", "max-width", "no-record"))
    if (rest.isEmpty()) throw UsageException("usage: hotswan ui type [<field selector>] <text>")
    val ctx = context()
    val tree = dump(ctx)
    val (field, text) = if (rest.size >= 2) {
      pick(tree, Selector.parse(rest.dropLast(1).joinToString(" ")), ctx.screen) to rest.last()
    } else {
      val fields = tree.nodes.filter { "SetText" in it.actions && visible(it, ctx.screen) }
      val only = fields.singleOrNull() ?: throw CliFailure(
        ExitCode.NOT_FOUND,
        if (fields.isEmpty()) "No text field on screen." else "${fields.size} text fields on screen; name one: `hotswan ui type <field> <text>`.",
        fields.take(5).joinToString("; ") { UiTree.describe(it) }.ifEmpty { null },
      )
      only to rest.single()
    }
    val target = tree.actionTarget(field, "SetText")
    if (target != null) {
      val (ok, error) = actionOutcome(ctx.app.socket.action(target.id, "setText", mapOf("text" to text)))
      if (ok) return finishAction(ctx, true, "type", "\"$text\" into ${UiTree.describe(target)}", "semantics", target, null, step = Step.of("type", positionals = listOf(Journeys.stableSelector(tree, target), text)))
      out.debug("in-app setText failed ($error); falling back to adb input")
    }
    // `adb shell input text` only types ASCII; anything else needs the in-app path that just failed.
    if (text.any { it.code !in 0x20..0x7E }) {
      throw CliFailure(
        ExitCode.FAILED,
        "The field does not accept typing through the app (${UiTree.describe(field)}), and adb input can only type ASCII.",
        "Type ASCII text, or tap the field and use the device keyboard.",
      )
    }
    ctx.adb.tap(ctx.serial, field.centerX, field.centerY)
    Thread.sleep(150)
    val ok = ctx.adb.inputText(ctx.serial, text).ok
    return finishAction(ctx, ok, "type", "\"$text\"", "adb", field, if (ok) null else "adb input text failed", step = Step.of("type", positionals = listOf(Journeys.stableSelector(tree, field), text)))
  }

  // ── scroll ─────────────────────────────────────────────────────────────────

  private fun scroll(rest: List<String>): Int {
    args.requireKnown("ui scroll", setOf("up", "down", "left", "right", "distance", "app", "shot", "index", "max-width", "no-record"))
    val ctx = context()
    val tree = dump(ctx)
    val direction = when {
      args.has("up") -> "up"
      args.has("left") -> "left"
      args.has("right") -> "right"
      else -> "down"
    }
    val vertical = direction == "up" || direction == "down"
    // A named container, or every scrollable on screen best first; the next one is tried when the first did
    // not move (a horizontal pager the size of the screen holding the vertical list, for one).
    val candidates = if (rest.isNotEmpty()) listOf(scrollContainer(tree, rest, ctx.screen)) else scrollCandidates(tree, ctx.screen, vertical)
    for (container in candidates) {
      val distance = args.int("distance") ?: (((if (vertical) container.height else container.width).takeIf { it > 0 } ?: 1600) * 6 / 10)
      val (dx, dy) = when (direction) {
        "up" -> 0 to -distance
        "left" -> -distance to 0
        "right" -> distance to 0
        else -> 0 to distance
      }
      val method = performScroll(ctx, container, dx, dy) ?: continue
      Thread.sleep(SETTLE_MS)
      val after = runCatching { dump(ctx) }.getOrNull() ?: continue
      if (motionSignature(after) != motionSignature(tree)) {
        return finishAction(ctx, true, "scroll $direction", "${distance}px in ${UiTree.describe(container)}", method, container, null, step = scrollStep(tree, container, rest, direction, distance))
      }
    }
    return finishAction(
      ctx,
      false,
      "scroll $direction",
      "",
      "semantics",
      null,
      "nothing moved: the list is already at its end, or nothing on screen scrolls $direction",
    )
  }

  /** Scrolls [container] in-app, falling back to an adb swipe; the method used, or `null` when neither worked. */
  private fun performScroll(ctx: Context, container: UiNode, dx: Int, dy: Int): String? {
    if ("ScrollBy" in container.actions) {
      val (ok, error) = actionOutcome(ctx.app.socket.action(container.id, "scroll", mapOf("dx" to "$dx.0", "dy" to "$dy.0")))
      if (ok) return "semantics"
      out.debug("in-app scroll failed ($error); falling back to an adb swipe")
    }
    val cx = container.centerX
    val cy = container.centerY
    return if (ctx.adb.swipe(ctx.serial, cx + dx / 2, cy + dy / 2, cx - dx / 2, cy - dy / 2).ok) "adb" else null
  }

  private fun motionSignature(tree: UiTree): List<String> = tree.motionSignature()

  /** The container a selector names: the node itself, or its nearest scrollable ancestor. */
  private fun scrollContainer(tree: UiTree, rest: List<String>, screen: Pair<Int, Int>?): UiNode {
    if (rest.isEmpty()) return scrollCandidates(tree, screen, vertical = true).first()
    val node = pick(tree, Selector.parse(rest.joinToString(" ")), screen)
    return tree.actionTarget(node, "ScrollBy") ?: node
  }

  /** Scrollable nodes on screen, the ones shaped like the direction first, larger before smaller. */
  private fun scrollCandidates(tree: UiTree, screen: Pair<Int, Int>?, vertical: Boolean): List<UiNode> {
    val scrollables = tree.nodes.filter { "ScrollBy" in it.actions && visible(it, screen) }
    if (scrollables.isEmpty()) {
      throw CliFailure(ExitCode.NOT_FOUND, "Nothing scrollable on screen.", "Name a container: `hotswan ui scroll <selector>`.")
    }
    return scrollables.sortedWith(
      compareByDescending<UiNode> { if (vertical) it.height >= it.width else it.width >= it.height }
        .thenByDescending { it.width.toLong() * it.height },
    )
  }

  private fun scrollStep(tree: UiTree, container: UiNode, rest: List<String>, direction: String, distance: Int): Step = Step.of(
    "scroll",
    options = listOf("--$direction", "--distance", "$distance"),
    positionals = if (rest.isNotEmpty()) listOf(Journeys.stableSelector(tree, container)) else emptyList(),
  )

  /**
   * `ui scroll-to <selector>`: scrolls the main list until the selector is on screen (or the list stops
   * moving); `--index N` instead asks the list itself to jump to item N.
   */
  private fun scrollTo(rest: List<String>): Int {
    args.requireKnown("ui scroll-to", setOf("index", "up", "app", "shot", "timeout", "max-width", "no-record"))
    val ctx = context()
    args.int("index")?.let { index ->
      val tree = dump(ctx)
      val container = scrollContainer(tree, rest, ctx.screen)
      val list = tree.actionTarget(container, "ScrollToIndex") ?: throw CliFailure(
        ExitCode.NOT_FOUND,
        "${UiTree.describe(container)} cannot scroll to an index (not a lazy list).",
      )
      val (ok, error) = actionOutcome(ctx.app.socket.action(list.id, "scrollToIndex", mapOf("index" to index.toString())))
      val step = Step.of("scroll-to", options = listOf("--index", "$index"), positionals = if (rest.isNotEmpty()) listOf(Journeys.stableSelector(tree, list)) else emptyList())
      return finishAction(ctx, ok, "scroll-to", "item $index of ${UiTree.describe(list)}", "semantics", list, error, step = step)
    }
    val raw = rest.joinToString(" ").ifEmpty { throw UsageException("usage: hotswan ui scroll-to <selector>  or  --index <n> [list]") }
    val selector = Selector.parse(raw)
    val deadline = System.currentTimeMillis() + (args.durationMs("timeout") ?: 20_000)
    var swipes = 0
    while (System.currentTimeMillis() < deadline) {
      val tree = dump(ctx)
      val hit = Matcher.find(tree, selector).nodes.firstOrNull { visible(it, ctx.screen) }
      if (hit != null) {
        val step = Step.of("scroll-to", options = if (args.has("up")) listOf("--up") else emptyList(), positionals = listOf(Journeys.stableSelector(tree, hit)))
        return finishAction(ctx, true, "scroll-to", "${UiTree.describe(hit)} after $swipes scroll(s)", "semantics", hit, null, step = step)
      }

      // The best-shaped scrollable that actually moves; a full-screen horizontal pager is skipped this way.
      var moved = false
      for (container in scrollCandidates(tree, ctx.screen, vertical = true)) {
        val step = (container.height * 6 / 10).coerceAtLeast(200) * if (args.has("up")) -1 else 1
        performScroll(ctx, container, 0, step) ?: continue
        swipes++
        Thread.sleep(SETTLE_MS)
        val after = runCatching { dump(ctx) }.getOrNull() ?: continue
        if (motionSignature(after) != motionSignature(tree)) {
          moved = true
          break
        }
      }
      if (!moved) {
        // At the bottom of a paged list the next page is still loading: give the screen a moment to change
        // (a spinner, then new items) before calling it the end.
        val baseline = motionSignature(tree)
        val waitUntil = minOf(deadline, System.currentTimeMillis() + PAGE_LOAD_WAIT_MS)
        var grew = false
        while (System.currentTimeMillis() < waitUntil) {
          Thread.sleep(POLL_MS)
          val now = runCatching { dump(ctx) }.getOrNull() ?: continue
          if (motionSignature(now) != baseline) {
            grew = true
            break
          }
        }
        if (!grew) {
          throw CliFailure(ExitCode.NOT_FOUND, "Scrolled to the end ($swipes scrolls) without finding $selector.", "Try --up, or check `hotswan ui tree`.")
        }
      }
    }
    throw CliFailure(ExitCode.NOT_FOUND, "Timed out scrolling for $selector.")
  }

  // ── wait / press ───────────────────────────────────────────────────────────

  private fun waitFor(rest: List<String>): Int {
    args.requireKnown("ui wait", setOf("timeout", "gone", "app"))
    val selector = Selector.parse(rest.joinToString(" ").ifEmpty { throw UsageException("usage: hotswan ui wait <selector> [--gone] [--timeout 10s]") })
    val gone = args.has("gone")
    val ctx = context()
    val started = System.currentTimeMillis()
    val deadline = started + (args.durationMs("timeout") ?: 10_000)
    while (true) {
      val tree = runCatching { dump(ctx) }.getOrNull()
      val present = tree != null && Matcher.find(tree, selector).nodes.any { visible(it, ctx.screen) }
      if (tree != null && present != gone) {
        val waited = System.currentTimeMillis() - started
        if (out.json) {
          out.emit("ui wait", true, ExitCode.OK) {
            put("waitedMs", waited)
          }
        } else {
          out.line("${out.okMark} $selector ${if (gone) "is gone" else "is on screen"} ${out.dim("(${formatMs(waited)})")}")
        }
        return ExitCode.OK
      }
      if (System.currentTimeMillis() > deadline) {
        throw CliFailure(ExitCode.NOT_FOUND, "Timed out after ${formatMs(System.currentTimeMillis() - started)} waiting for $selector${if (gone) " to disappear" else ""}.")
      }
      Thread.sleep(POLL_MS)
    }
  }

  private fun press(rest: List<String>): Int {
    args.requireKnown("ui press", setOf("app", "shot", "max-width", "no-record"))
    val key = rest.firstOrNull()?.lowercase() ?: throw UsageException("usage: hotswan ui press <back|home|enter|tab|menu|KEYCODE_…>")
    val code = when (key) {
      "back" -> "KEYCODE_BACK"
      "home" -> "KEYCODE_HOME"
      "enter" -> "KEYCODE_ENTER"
      "tab" -> "KEYCODE_TAB"
      "menu" -> "KEYCODE_MENU"
      "recents", "apps" -> "KEYCODE_APP_SWITCH"
      else -> if (key.startsWith("keycode_")) key.uppercase() else throw UsageException("unknown key '$key'")
    }
    val adb = s.requireAdb()
    val device = s.device()
    val ok = adb.keyEvent(device.serial, code).ok
    if (ok && !args.has("no-record")) {
      s.workspace?.let { ws ->
        runCatching { s.androidApp(device.serial) }.getOrNull()?.let { app ->
          runCatching { Journeys(ws).record(app.heartbeat.sessionId, app.packageName, Step.of("press", positionals = listOf(key))) }
        }
      }
    }
    var shot: File? = null
    if (ok && args.has("shot")) {
      Thread.sleep(SETTLE_MS)
      shot = Capture.android(adb, device.serial).image?.let { image ->
        ScreenshotCommand.defaultFile(s).also { ImageDiff.writePng(ImageDiff.scaled(image.toBufferedImage(), args.int("max-width") ?: 720), it) }
      }
    }
    out.emit("ui press", ok, if (ok) ExitCode.OK else ExitCode.FAILED) {
      put("key", code)
      shot?.let { put("screenshot", it.absolutePath) }
    }
    out.line(if (ok) "${out.okMark} pressed $key" else "${out.failMark} could not press $key")
    shot?.let { out.line(out.cyan("→ ${it.path}")) }
    return if (ok) ExitCode.OK else ExitCode.FAILED
  }

  companion object {
    const val SETTLE_MS: Long = 350
    const val POLL_MS: Long = 250

    /** How long the end of a list may take to show its next page before `scroll-to` calls it the end. */
    const val PAGE_LOAD_WAIT_MS: Long = 3_000
  }
}
