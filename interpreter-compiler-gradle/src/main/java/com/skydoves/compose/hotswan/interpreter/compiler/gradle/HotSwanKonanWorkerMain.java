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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The Kotlin/Native compiler, kept warm for the reload delta.
 *
 * <p>A reload delta is one {@code konanc -p dynamic_cache -Xmake-per-file-cache} run over one generated file. Run
 * a second time in the same JVM, the same command line is much faster: the difference is JVM boot, class loading
 * of the large compiler jar, and a JIT that a spawned compiler throws away after every save.
 *
 * <p><b>Separate process, not the Gradle daemon:</b> the compiler runs with {@code -Xmx3G}; it re-points
 * {@code System.out}/{@code System.err} globally during a compile, which is unsafe where other tasks log
 * concurrently; and Kotlin/Native's LLVM bridge is a native library that can never be unloaded and cannot be loaded
 * twice for two distributions.
 *
 * <p><b>Loopback socket, not stdio:</b> {@code org.jetbrains.kotlin.konan.exec.Command.runProcess()}, which runs
 * the system linker (a {@code dynamic_cache} build always links), starts its child with
 * {@code redirectOutput(Redirect.INHERIT)} and {@code redirectInput(Redirect.INHERIT)}. On a stdio transport
 * {@code ld}, {@code clang} and {@code dsymutil} would write into the reply descriptor and read from the request
 * one, and {@code System.setOut} does not help (it re-points the Java stream, not fd 1). A desynchronised frame
 * would yield a plausible exit code and every later delta would read the previous reply. With a socket the parent
 * points the children's stdout at {@code DISCARD} and stdin at {@code /dev/null}.
 *
 * <p><b>Java, not Kotlin:</b> the classpath is exactly two entries, the HotSwan Gradle plugin jar (for this class)
 * and {@code kotlin-native-compiler-embeddable.jar}, which bundles its own Kotlin stdlib. A Kotlin worker would put a
 * second stdlib on that classpath and make which one wins depend on jar order. This class touches only
 * {@code java.*} and reflection.
 *
 * <h2>Contract</h2>
 * <ul>
 *   <li><b>{@code doMainNoExit}, never {@code main}.</b> Every CLI entry point in the Kotlin compiler ends in
 *       {@code exitProcess}, even on success, which would end the worker after one compile.
 *       {@code CLICompiler.Companion.doMainNoExit(K2Native(), args)} returns an {@code ExitCode} instead. What
 *       {@code doMain} does before that call (headless, colours, {@code setupIdeaStandaloneExecution}) is
 *       reproduced here so the frontend is configured like the spawned compiler's.</li>
 *   <li><b>A worker failure is never reported as a compiler failure.</b> {@link #STATUS_WORKER_BROKEN} is
 *       separate from the exit code because the two mean opposite things: a compiler that says "no" means the edit
 *       cannot be carried and the reload takes the full leg; a broken worker means nothing about the edit and the
 *       reload simply spawns {@code konanc}. The full leg is a warm restart, which latches
 *       {@code delta-superseded} for the rest of that app process's life.</li>
 *   <li><b>Socket EOF is the shutdown signal.</b> The connection drops when the Gradle daemon exits, however it
 *       exits, so this process does not outlive its owner.</li>
 * </ul>
 *
 * <p>Freshness: the compiler reads the klib from disk on every call, so a warm compiler does not serve a stale
 * klib copied over the same {@code -Xadd-cache} path.
 *
 * <p>The framing is implemented once, here, and used by both sides ({@code IosKonanWorkers} calls these methods).
 */
public final class HotSwanKonanWorkerMain {

  /** Second handshake line: the compiler resolved and this process is ready to compile. */
  public static final String READY = "HOTSWAN-KONANC-WORKER-1";

  /** Second handshake line prefix: the compiler could not be resolved, and why. */
  public static final String UNAVAILABLE = "HOTSWAN-KONANC-WORKER-UNAVAILABLE ";

  /** The reply carries a real compiler verdict; the exit code is the compiler's. */
  public static final int STATUS_COMPILER = 0;

  /**
   * The reply carries a worker failure; the exit code means nothing about the source.
   *
   * <p>The host must answer {@code null} for this and let the caller spawn {@code konanc}. These are failures that
   * reuse creates and a fresh process cannot have: an {@code OutOfMemoryError} in a JVM that has compiled all
   * session, accumulated compiler/IntelliJ-core static state, or a JDK skew between this process and the one the
   * caches were built by.
   */
  public static final int STATUS_WORKER_BROKEN = 1;

  /**
   * How long this process may sit idle before it exits.
   *
   * <p>A working compiler holds a lot of memory. The host notices a dead worker on its next call and starts a new
   * one, so the cost of exiting too early is one cold compile.
   *
   * <p>This is also the only bound on an orphan: a Gradle daemon that discards the plugin classloader without
   * exiting (as when the plugin jar is republished) loses its handle on this process while the socket stays open.
   */
  private static final long IDLE_TIMEOUT_MS = 10 * 60 * 1000L;

  /**
   * The first four bytes of every reply: a desync tripwire that turns any framing mistake into a clean refusal
   * rather than a plausible-looking exit code.
   */
  private static final int RESPONSE_MAGIC = 0x48535752; // "HSWR"

  /** When the last request arrived, on a monotonic clock. Written by the reader, read by the watchdog. */
  private static volatile long lastRequestAtNanos = System.nanoTime();

  private HotSwanKonanWorkerMain() {
  }

  // ── the wire ────────────────────────────────────────────────────────────────────────────────────

  /** One request: the compiler arguments, without the {@code konanc} program name. */
  public static void writeRequest(OutputStream out, List<String> arguments) throws IOException {
    DataOutputStream data = new DataOutputStream(out);
    data.writeInt(arguments.size());
    for (String argument : arguments) {
      byte[] bytes = argument.getBytes(StandardCharsets.UTF_8);
      // Length-prefixed bytes rather than `writeUTF`: a modified-UTF-8 string is capped at 64 KB, and a
      // Kotlin/Native command line of absolute paths can approach that on a deep directory tree.
      data.writeInt(bytes.length);
      data.write(bytes);
    }
    data.flush();
  }

  /** {@link #writeRequest}'s reader. Returns {@code null} at end of stream, the shutdown signal. */
  public static List<String> readRequest(InputStream in) throws IOException {
    DataInputStream data = new DataInputStream(in);
    int count;
    try {
      count = data.readInt();
    } catch (EOFException end) {
      return null;
    }
    if (count < 0 || count > 1_000_000) {
      throw new IOException("HotSwan konanc worker: implausible argument count " + count);
    }
    List<String> arguments = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      int length = data.readInt();
      if (length < 0 || length > 64 * 1024 * 1024) {
        throw new IOException("HotSwan konanc worker: implausible argument length " + length);
      }
      byte[] bytes = new byte[length];
      data.readFully(bytes);
      arguments.add(new String(bytes, StandardCharsets.UTF_8));
    }
    return arguments;
  }

  /** One reply: who is speaking, its exit code, and everything printed while producing it. */
  public static void writeResponse(OutputStream out, int status, int exitCode, String output)
      throws IOException {
    DataOutputStream data = new DataOutputStream(out);
    byte[] bytes = output.getBytes(StandardCharsets.UTF_8);
    data.writeInt(RESPONSE_MAGIC);
    data.writeInt(status);
    data.writeInt(exitCode);
    data.writeInt(bytes.length);
    data.write(bytes);
    data.flush();
  }

  /** {@link #writeResponse}'s reader: {@code [status, exitCode, output]}, or {@code null} at EOF. */
  public static Object[] readResponse(InputStream in) throws IOException {
    DataInputStream data = new DataInputStream(in);
    int magic;
    try {
      magic = data.readInt();
    } catch (EOFException end) {
      return null;
    }
    if (magic != RESPONSE_MAGIC) {
      throw new IOException("HotSwan konanc worker: the reply stream is not at a frame boundary. "
        + "Refusing to read it.");
    }
    int status = data.readInt();
    int exitCode = data.readInt();
    int length = data.readInt();
    if (length < 0 || length > 64 * 1024 * 1024) {
      throw new IOException("HotSwan konanc worker: implausible output length " + length);
    }
    byte[] bytes = new byte[length];
    data.readFully(bytes);
    return new Object[] { status, exitCode, new String(bytes, StandardCharsets.UTF_8) };
  }

  // ── the worker ──────────────────────────────────────────────────────────────────────────────────

  /** @param args {@code <port> <token>}: the host's loopback listener and its one-shot secret. */
  public static void main(String[] args) {
    // Everything the compiler prints goes to a buffer from here on. The process's own stdout is pointed at
    // DISCARD by the parent, so a toolchain child that inherits it writes into nothing.
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    PrintStream sink = new PrintStream(captured, true, StandardCharsets.UTF_8);
    System.setOut(sink);
    System.setErr(sink);

    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), Integer.parseInt(args[0]))) {
      socket.setTcpNoDelay(true);
      OutputStream out = socket.getOutputStream();
      InputStream in = socket.getInputStream();
      // The token proves to the host that the accepted peer is the process it launched, not something else that
      // connected to an ephemeral loopback port.
      line(out, args[1]);

      Object companion;
      Class<?> compilerClass;
      Object compiler;
      Method doMainNoExit;
      Method getCode;
      try {
        prepareCompilerEnvironment();
        compilerClass = Class.forName("org.jetbrains.kotlin.cli.common.CLICompiler");
        companion = compilerClass.getField("Companion").get(null);
        doMainNoExit = companion.getClass().getMethod("doMainNoExit", compilerClass, String[].class);
        compiler =
          Class.forName("org.jetbrains.kotlin.cli.bc.K2Native").getDeclaredConstructor().newInstance();
        getCode = Class.forName("org.jetbrains.kotlin.cli.common.ExitCode").getMethod("getCode");
      } catch (Throwable failure) {
        // No compiler on this classpath. Say why on the handshake line; the host logs it.
        line(out, UNAVAILABLE + failure);
        return;
      }
      line(out, READY);
      startIdleWatchdog();

      while (true) {
        List<String> arguments = readRequest(in);
        if (arguments == null) {
          return; // the socket closed: the Gradle daemon is gone.
        }
        lastRequestAtNanos = System.nanoTime();
        captured.reset();
        int status = STATUS_COMPILER;
        int exitCode;
        try {
          Object code = doMainNoExit.invoke(companion, compiler, (Object) arguments.toArray(new String[0]));
          exitCode = (Integer) getCode.invoke(code);
        } catch (Throwable failure) {
          // Not a compiler verdict (see STATUS_WORKER_BROKEN): the host spawns `konanc` for this reload rather than
          // conclude the edit cannot be carried.
          StringWriter trace = new StringWriter();
          failure.printStackTrace(new PrintWriter(trace));
          sink.print(trace);
          status = STATUS_WORKER_BROKEN;
          exitCode = -1;
        }
        sink.flush();
        writeResponse(out, status, exitCode, captured.toString(StandardCharsets.UTF_8));
      }
    } catch (Throwable unusable) {
      // Nothing can be reported through a socket that is gone. Exiting is the report: the host reads the dropped
      // connection as "no worker" and spawns.
      Runtime.getRuntime().halt(0);
    }
  }

  /**
   * Reproduces what {@code CLICompiler.Companion.doMain} does before {@code doMainNoExit}.
   *
   * <p>The spawned {@code konanc} enters at {@code doMain}, which sets {@code java.awt.headless}, sets the colour
   * property, and calls {@code CompatKt.setupIdeaStandaloneExecution()} (IntelliJ-platform properties the
   * frontend's PSI runs under) before {@code doMainNoExit}. Skipping them would compile the delta under a
   * differently configured frontend from the one the dependency caches were built by. Best-effort by reflection: a
   * distribution that has moved the function degrades to "no setup", never to "no warm compiler".
   */
  private static void prepareCompilerEnvironment() {
    if (System.getProperty("java.awt.headless") == null) {
      // A long-lived JVM that touches AWT on macOS can take a Dock icon and steal focus.
      System.setProperty("java.awt.headless", "true");
    }
    try {
      Class.forName("org.jetbrains.kotlin.cli.jvm.compiler.CompatKt")
        .getMethod("setupIdeaStandaloneExecution").invoke(null);
    } catch (Throwable noSetup) {
      // Best-effort: proceed without the IntelliJ-platform setup.
    }
  }

  /**
   * Exits once {@link #IDLE_TIMEOUT_MS} has passed with no request.
   *
   * <p>A daemon thread that only reads a volatile and sleeps: it cannot keep the process alive or interfere with a
   * compile in progress; at worst it exits between two saves, costing the next one a cold compiler.
   *
   * <p>{@code halt} rather than {@code exit}: the compiler leaves non-daemon threads behind.
   */
  private static void startIdleWatchdog() {
    Thread watchdog = new Thread(() -> {
      while (true) {
        try {
          Thread.sleep(60_000L);
        } catch (InterruptedException interrupted) {
          return;
        }
        if ((System.nanoTime() - lastRequestAtNanos) / 1_000_000L >= IDLE_TIMEOUT_MS) {
          Runtime.getRuntime().halt(0);
        }
      }
    }, "hotswan-konanc-idle");
    watchdog.setDaemon(true);
    watchdog.start();
  }

  /** One handshake line. */
  private static void line(OutputStream out, String text) throws IOException {
    out.write((text + "\n").getBytes(StandardCharsets.UTF_8));
    out.flush();
  }
}
