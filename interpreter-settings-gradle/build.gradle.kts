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
  `java-gradle-plugin`
  alias(libs.plugins.nexus.plugin)
}

group = project.property("GROUP") as String
version = project.property("VERSION_NAME") as String

// Only the Gradle API: this plugin goes on the settings classpath, which cannot see the AGP and KGP classes the
// compiler plugin is built against. It applies that plugin by id instead (see HotSwanSettingsPlugin).
dependencies {
  testImplementation("junit:junit:4.13.2")
}

gradlePlugin {
  plugins {
    create("hotSwanSettings") {
      id = "com.github.skydoves.compose.hotswan.settings"
      displayName = "Compose HotSwan Settings Plugin"
      description = "Applies Compose HotSwan to every Compose library module, including under isolated projects"
      implementationClass = "com.skydoves.compose.hotswan.settings.HotSwanSettingsPlugin"
    }
  }
}

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
  jvmToolchain(17)
}

// Read back by `HotSwanSettingsPlugin.VERSION` for the remedy its error message hands out.
tasks.jar {
  manifest { attributes("Implementation-Version" to project.version) }
}

// The table `ComposeLibraryShapes` and the compiler plugin's own hand-off are both tested against.
tasks.named<Test>("test") {
  val table = rootProject.layout.projectDirectory.file("testdata/compose-library-shapes.txt")
  inputs.file(table).withPropertyName("composeLibraryShapes").withPathSensitivity(PathSensitivity.RELATIVE)
}
