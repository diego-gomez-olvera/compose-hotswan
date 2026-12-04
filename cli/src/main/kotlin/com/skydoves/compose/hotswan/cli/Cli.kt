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

import com.skydoves.compose.hotswan.protocol.Version
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.PrintStream

internal class Cli(private val stdout: PrintStream, private val stderr: PrintStream, private val cwd: File) {

  fun run(argv: List<String>): Int {
    // Read before parsing, so even a malformed command line answers in the format the caller asked for.
    val wantsJson = "--json" in argv
    val args = try {
      Args.parse(argv)
    } catch (e: UsageException) {
      val out = Out.create(wantsJson, "--no-color" in argv, false, false, stdout, stderr)
      return fail(out, ExitCode.USAGE, e.message.orEmpty(), "Run `hotswan help`.", argv.firstOrNull { !it.startsWith("-") } ?: "hotswan")
    }
    val out = Out.create(args, stdout, stderr)
    val command = args.positional(0)
    if (command == null && args.has("version")) return VersionCommand(Session(out, args, cwd)).run()
    if (command == null || command == "help") return help(out, args.positional(1))
    if (args.has("help")) return help(out, command)
    val sub = Args.parse(argv.toMutableList().also { it.remove(command) })
    val session = Session(out, sub, cwd)
    return try {
      when (command) {
        "reload", "r" -> ReloadCommand(session).run()
        "ui" -> UiCommand(session).run()
        "screenshot", "shot" -> ScreenshotCommand(session).run()
        "logs", "log" -> LogsCommand(session).run()
        "doctor" -> DoctorCommand(session).run()
        "devices" -> DevicesCommand(session).run()
        "status" -> StatusCommand(session).run()
        "run", "launch" -> RunCommand(session).run()
        "report" -> ReportCommand(session).run()
        "agent" -> AgentCommand(session).run()
        "setup" -> SetupCommand(session).run()
        "journey" -> JourneyCommand(session).run()
        "watch" -> WatchCommand(session, stdout, stderr).run()
        "mcp" -> {
          sub.requireKnown("mcp", setOf("target"))
          val common = buildList {
            listOf("project", "device", "app").forEach { k ->
              sub.value(k)?.let {
                add("--$k")
                add(it)
              }
            }
          }
          McpCommand(cwd, stdout, common, target = sub.value("target")).run()
        }
        "version" -> VersionCommand(session).run()
        else -> throw UsageException("unknown command '$command'. Run `hotswan help`.")
      }
    } catch (e: UsageException) {
      fail(out, ExitCode.USAGE, e.message.orEmpty(), "Run `hotswan help $command`.", command)
    } catch (e: CliFailure) {
      fail(out, e.code, e.message.orEmpty(), e.remedy, command, e.json)
    } catch (e: InterruptedException) {
      // Keep the flag: a caller running this in-process (an MCP tool call being cancelled) must see it.
      Thread.currentThread().interrupt()
      fail(out, ExitCode.FAILED, "interrupted", null, command)
    } catch (e: java.io.IOException) {
      fail(out, ExitCode.NOT_READY, "I/O error: ${e.message}", "Check disk space and that the project directory is writable.", command)
    } catch (e: Throwable) {
      // An unexpected exception is a CLI bug: say so, and keep the trace where `--verbose` shows it.
      if (out.verbose) e.printStackTrace(stderr)
      fail(
        out,
        ExitCode.FAILED,
        "internal error: ${e.javaClass.simpleName}: ${e.message}",
        "This is a bug in the HotSwan CLI; rerun with --verbose and report it at ${ReportWriter.ISSUES_URL.removeSuffix("/new")}.",
        command,
      )
    }
  }

  private fun fail(out: Out, code: Int, message: String, remedy: String?, command: String, details: JsonObject? = null): Int {
    if (out.json) {
      out.emit(command, false, code) {
        put("message", message)
        remedy?.let { put("remedy", it) }
        details?.forEach { (k, v) -> put(k, v) }
      }
    } else {
      out.error("${out.failMark} $message")
      remedy?.let { stderr.println("  → $it") }
    }
    return code
  }

  private fun help(out: Out, command: String?): Int {
    val text = COMMAND_HELP[command] ?: USAGE
    if (out.json) out.emit("help", true, ExitCode.OK) { put("usage", text) } else stdout.println(text)
    return ExitCode.OK
  }

  companion object {
    val USAGE: String = """
      |hotswan ${Version.LIBRARY_VERSION}: hot reload Compose apps from the terminal, no IDE needed.
      |
      |Usage: hotswan <command> [options]
      |
      |Loop
      |  run                  build, install and launch the app, then wait until it can be reloaded
      |  reload [files…]      push your edits into the running app and verify the screen
      |                       (--restart: rebuild, relaunch and walk back when it cannot reload live)
      |  watch                reload on every save
      |  screenshot           save a screenshot and print its path
      |
      |Screen
      |  ui tree              the screen as text (what an agent reads)
      |  ui tap <selector>    tap by text, tag=…, desc=…, #id or @x,y   (also long-tap)
      |  ui type [field] <t>  type into a text field
      |  ui scroll [--up]     scroll the main list;  ui scroll-to <selector> scrolls until visible
      |  ui wait <selector>   wait until something appears (--gone: disappears)
      |  ui back | ui press <key>
      |  journey save <name>  keep the path to this screen (every ui action is recorded); journey run <name>
      |
      |Diagnose
      |  doctor               check everything a reload needs, with fixes
      |  status               device, app and the last reload
      |  logs [--crash]       the app's HotSwan and warning log lines
      |  report [run]        the last failure as an issue-ready Markdown file (--open files it)
      |  devices              connected devices, simulators and desktop apps
      |
      |Setup
      |  setup                apply the HotSwan Gradle plugin to this project (shows the edits; --apply makes them)
      |  agent init           teach your coding agent HotSwan (Claude Code skills; --agents-md; --mcp)
      |  mcp                  an MCP server on stdio for AI tools, no IDE needed
      |  version
      |
      |Options for every command: --json (one JSON object on stdout) · --device <serial> · --project <dir>
      |                           --verbose · --quiet · --no-color
      |Where they apply: --app <applicationId> (the Android app) · --target android|desktop|ios
      |                  --refresh (re-read the Gradle build after changing build logic)
      |
      |Exit codes: 0 ok · 1 failed · 2 usage · 3 not ready · 4 restart required · 5 not on screen
      |            6 not found (a selector, a journey or its next step, nothing moved, a wait timed out)
      |Run `hotswan help <command>` for details.
    """.trimMargin()

    private val COMMAND_HELP: Map<String, String> = mapOf(
      "reload" to """
        |hotswan reload [files…] [options]
        |
        |Pushes your edits into the running app, then checks the screen: a before/after screenshot diff
        |and the text that changed. Without files it reloads every file changed since the last reload.
        |
        |  --module <path>     reload this module even if nothing changed in it
        |  --variant <name>    pick a build variant (remembered per module)
        |  --no-verify         skip the screenshot check (fastest)
        |  --max-width <px>    width of after.png (default 720; 0 = device size); compare.png panels are half of it
        |  --restart           if the change needs a restart (or crashed the app, touched resources, or changed code
        |                      HotSwan does not hot reload, such as a generic function), rebuild,
        |                      relaunch, walk the recorded path back, and compare with the screen before once
        |                      it is back on it (`restart.returned` / `restart.compared` in --json)
        |  --report            write report.md even when the reload succeeds
        |  --refresh           re-read the Gradle build first (after changing build logic)
        |  --app <id>          the Android app, when the one in front is not this project's
        |  --target ios --udid <UDID> [--bundle-id <id>]    reload the iOS simulator app
        |  --target desktop    reload the running desktop app
        |  --ios-entry <path>  the module that hosts the iOS app, when several declare an entry
        |
        |Android edits go through the app module's reload task, which carries every module's changes.
        |Requires the HotSwan Gradle plugin 2.3.0 or newer.
        |
        |Writes .hotswan/runs/<id>/: gradle.log, receipt.json, logcat.txt, compare.png, zoom.png,
        |after.png, result.json, and report.md when it fails.
      """.trimMargin(),
      "ui" to """
        |hotswan ui <tree|find|tap|long-tap|type|scroll|scroll-to|wait|back|press> …
        |
        |Selectors: plain text matches visible text, then content description, then test tag (exact first,
        |then ignoring case, then contains). Pin a field with text=…, desc=…, tag=…, or a node with #id.
        |A tap on a label goes to the nearest clickable ancestor. @x,y taps a point.
        |
        |  ui tree [--all]                    outline of the screen (--json for nodes with bounds)
        |  ui find <selector>
        |  ui tap <selector> [--index n]      also: long-tap
        |  ui type [<field>] <text>
        |  ui scroll [<container>] [--up|--down|--left|--right] [--distance px]
        |  ui scroll-to <selector> [--up]     or: ui scroll-to [<list>] --index n
        |  ui wait <selector> [--gone] [--timeout 10s]
        |  ui back | ui press <back|home|enter|tab|menu|recents|KEYCODE_…>
        |
        |Add --shot to tap, long-tap, type, scroll, scroll-to or press to save a screenshot once it settles.
      """.trimMargin(),
      "watch" to """
        |hotswan watch [--no-verify] [--restart] [--debounce 300ms]
        |
        |Reloads on every save until Ctrl-C, with the same verdict as `hotswan reload`. With --json, one
        |reload document per line.
      """.trimMargin(),
      "journey" to """
        |hotswan journey <save|run|show|list|clear> [name] [--timeout 10s]
        |
        |Every successful `hotswan ui` action is recorded per app session (by stable selectors, never node
        |ids). `journey save <name>` keeps the path to the current screen; `journey run <name>` walks it
        |again, waiting for each step's node. `hotswan run --journey <name>` launches onto that screen.
      """.trimMargin(),
      "mcp" to """
        |hotswan mcp [--project <dir>] [--device <serial>] [--app <id>]
        |
        |A Model Context Protocol server on stdio (JSON-RPC, one message per line). Tools: reload, run,
        |screenshot, ui tree/tap/type/scroll/scroll-to/wait/press, journey, logs, status, doctor. Reload and
        |screenshot answers include the images. Register it with `hotswan agent init --mcp`, or
        |`claude mcp add hotswan-cli -- hotswan mcp` (the name `hotswan` is the IDE plugin's server).
      """.trimMargin(),
      "run" to """
        |hotswan run [--module :app] [--variant debug] [--no-build] [--journey <name>]
        |
        |Builds and installs the app module (installDebug), launches it, and waits until its HotSwan server
        |answers. Use it first, and whenever a reload says RESTART_REQUIRED.
      """.trimMargin(),
      "screenshot" to """
        |hotswan screenshot [-o file.png] [--max-width 720 | --full] [--target ios --udid <UDID>]
        |
        |Saves the current screen (default .hotswan/shots/) and prints the path.
      """.trimMargin(),
      "logs" to """
        |hotswan logs [--since 5m] [--lines 400] [--all] [--crash] [--follow]
        |
        |The app's HotSwan lines and warnings/errors (--all: everything from the app's process).
      """.trimMargin(),
      "report" to """
        |hotswan report [run] [--open | --url | --path]
        |
        |Prints the report.md of the last failed reload or build (or of run <n>). --open opens a prefilled
        |GitHub issue.
        |Paths in the report are rewritten to <project> and ~.
      """.trimMargin(),
      "agent" to """
        |hotswan agent init [--agents-md] [--mcp] [--no-skill]  |  hotswan agent print
        |
        |Writes the Claude Code skills .claude/skills/hotswan-setup/SKILL.md (applies HotSwan to the project) and
        |.claude/skills/hotswan/SKILL.md (the edit, reload, verify loop); with --agents-md, both in a section of
        |AGENTS.md; with --mcp, a "hotswan-cli" entry in .mcp.json that starts `hotswan mcp` (other entries are kept).
      """.trimMargin(),
      "doctor" to "hotswan doctor\n\nChecks Java, the project, adb, the device and its screen, the HotSwan plugin, the running app and versions.",
      "setup" to """
        |hotswan setup [--apply] [options]
        |
        |Applies the HotSwan Gradle plugin to this project. Without --apply it prints the edits and changes nothing.
        |It adds the plugin to the version catalog (or by id and version without one), registers it in the root
        |build script, applies it in the app module, adds mavenCentral() to pluginManagement when missing, and adds
        |the settings plugin when Gradle isolated projects is on. --apply then reads the Gradle build again and puts
        |every file back if Gradle does not apply the plugin.
        |
        |  --apply                   make the edits
        |  --module <path>[,<path>]  the modules to apply it to (default: the Android application module)
        |  --plugin-version <v>      the plugin version (default: this CLI's version)
        |
        |It refuses, with the manual step, a Kotlin below 2.3.20, a module without the Compose compiler plugin or
        |without a plugins { } block, a HotSwan older than 2.3.0 already in the build, and a build with several
        |app modules and no --module. A version the build already pins wins over --plugin-version.
      """.trimMargin(),
      "status" to "hotswan status\n\nThe device, the running app and the last reload.",
      "devices" to "hotswan devices\n\nAndroid devices, booted iOS simulators and a running desktop app.",
    )
  }
}
