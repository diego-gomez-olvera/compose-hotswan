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
plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.shadow)
  alias(libs.plugins.nexus.plugin)
  application
}

group = project.property("GROUP") as String
version = project.property("VERSION_NAME") as String

application {
  mainClass.set("com.skydoves.compose.hotswan.cli.MainKt")
  applicationName = "hotswan"
}

dependencies {
  implementation(project(":protocol"))
  implementation(libs.kotlinx.serialization.json)

  testImplementation("junit:junit:4.13.2")
}

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
  compilerOptions {
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
  }
}

// The agent skills have one source, the Claude Code plugin in `agent-skills/`; `hotswan agent init` writes the
// copies this puts in the jar.
tasks.named<ProcessResources>("processResources") {
  val skills = rootProject.file("agent-skills/skills")
  from(skills) { into("hotswan-cli/skills") }
  doFirst {
    for (name in listOf("hotswan", "hotswan-setup")) {
      check(File(skills, "$name/SKILL.md").isFile) { "agent-skills/skills/$name/SKILL.md is missing; `hotswan agent init` ships it." }
    }
  }
}

val shadowJar = tasks.named<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>("shadowJar") {
  archiveBaseName.set("hotswan-cli")
  archiveClassifier.set("all")
  mergeServiceFiles()
  duplicatesStrategy = DuplicatesStrategy.EXCLUDE
  manifest { attributes["Implementation-Version"] = project.version.toString() }
  // The jar redistributes ASM (BSD), the Kotlin stdlib and kotlinx.serialization, whose licences must travel
  // with it. `:plugin:verifyThirdPartyNotices` checks this classpath against the file as well.
  into("META-INF") {
    from(rootProject.file("LICENSE"))
    from(rootProject.file("NOTICE"))
    from(rootProject.file("THIRD-PARTY-NOTICES.txt"))
  }
  if (rootProject.findProject(":plugin") != null) dependsOn(":plugin:verifyThirdPartyNotices")
}

// Installs the locally built jar exactly the way a user's `install.sh` run does, so a local install
// exercises the shipped launcher instead of a dev-only shortcut.
tasks.register<Exec>("installCli") {
  group = "distribution"
  description = "Builds the CLI jar and installs it with cli/install.sh (into ~/.hotswan unless HOTSWAN_HOME is set)."
  dependsOn(shadowJar)
  val jar = shadowJar.flatMap { it.archiveFile }
  val script = layout.projectDirectory.file("install.sh")
  inputs.file(jar)
  inputs.file(script)
  doFirst {
    commandLine("sh", script.asFile.absolutePath, "--jar", jar.get().asFile.absolutePath)
  }
}
