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
package com.skydoves.compose.hotswan.testbench.parity

import java.io.File

/**
 * `ParityMatrixMain <reportsRoot> <outputFile>`: merges `<reportsRoot>/<leg>/parity-leg.tsv` for each leg (desktop from
 * `ParityLegTest`, android pulled from the device, ios copied from the `hotswan-ios` build). A missing leg is a column
 * of dashes; a report naming a shape outside the corpus is an error.
 */
public object ParityMatrixMain {

  /** The leg columns, in the order the table prints them. */
  public val LEGS: List<String> = listOf("desktop", "android", "ios")

  /** What each leg runs, rendered into the artifact; owned here because the TSV is shared across two builds. */
  public val DISCLOSURE: Map<String, String> = linkedMapOf(
    DesktopLeg.LEG to DesktopLeg.INSTALL_PATH,
    "android" to
      "the SAME in-process fast path, on ART: the corpus is compiled and dexed on the host (`AndroidFixtureBaker`) " +
      "and installed through SIBLING `InMemoryDexClassLoader`s into a headless composition in an " +
      "instrumentation process. NO `ClassTable`, no socket, no server, and no JNI agent " +
      "(`libhotswan_interp` is off unless `-Dhotswan.native=…`). The product-phase numbers it grades " +
      "against are measured on the HOST at bake time and baked into `meta.properties`.",
    "ios" to
      "the op-stream interpreter in a headless `macosArm64Test`: a hand-written stream installed through " +
      "`HotSwanBlocks.install` under the base composable's funKey, into a real Compose composition with " +
      "the same tree-dump oracle. No simulator is booted. It DOES run BOTH of the runtime's own " +
      "`RememberFactoryReinit` arms (inside `installOrReject`) — the stream diff, which is silent on a " +
      "first install because its predecessor is compiled machine code, and the declared-constant slot " +
      "check, which needs no predecessor and is what carries `remember-body` here; a green cell for that " +
      "shape therefore carries its BOUND in the Detail section rather than standing alone. It does NOT " +
      "run the producer/host " +
      "phase that decides whether a stream is sent at all — so a shape the real host would refuse is " +
      "reported `refused`, proved in-harness by comparing the base and edited streams structurally " +
      "rather than asserted.",
  )

  @JvmStatic
  public fun main(args: Array<String>) {
    require(args.size >= 2) { "usage: ParityMatrixMain <reportsRoot> <outputFile>" }
    val root = File(args[0])
    val out = File(args[1])
    val matrix = build(root)
    out.parentFile?.mkdirs()
    out.writeText(matrix.renderMarkdown())
    println("[parity] ${matrix.shapes.size} shapes x ${matrix.legs.size} legs -> ${out.absolutePath}")
    for ((leg, o) in matrix.wrongCells()) println("[parity] WRONG  $leg/${o.shapeId}")
    for (shape in matrix.divergences()) println("[parity] differ $shape")
  }

  /** Read every leg report under [root], validate it against the corpus, and build the matrix. */
  public fun build(root: File, legs: List<String> = LEGS): ParityMatrix {
    val reports = legs.map { leg ->
      val file = File(File(root, leg), LegReport.FILE_NAME)
      if (!file.isFile) {
        LegReport(leg, emptyList())
      } else {
        val report = LegReport.parse(file.readText())
        require(report.leg == leg) {
          "the report in ${file.absolutePath} says it is the `${report.leg}` leg, not `$leg` — one of " +
            "the two is misfiled, and merging them would attribute a leg's verdicts to another leg"
        }
        val unknown = report.outcomes.map { it.shapeId }.filterNot { it in ShapeCorpus.IDS }
        require(unknown.isEmpty()) {
          "the `$leg` leg reported on shapes the corpus does not contain: $unknown. The legs are running " +
            "different corpora, so the table would be comparing different questions."
        }
        report
      }
    }
    return ParityMatrix(ShapeCorpus.IDS, reports).also { it.disclosure = DISCLOSURE }
  }
}
