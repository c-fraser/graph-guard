/*
Copyright 2023 c-fraser

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    https://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
*/
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
  application
  alias(libs.plugins.jib)
  alias(libs.plugins.buildconfig)
  alias(libs.plugins.shadow)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.badass.runtime)
  alias(libs.plugins.sqldelight)
}

application { mainClass.set("io.github.cfraser.graphguard.app.Main") }

jib { from { image = "eclipse-temurin:21" } }

runtime {
  options.set(listOf("--strip-debug", "--compress", "2", "--no-header-files", "--no-man-pages"))
  additive.set(true)
  // used for bolt+s/neo4j+s connections
  modules.set(listOf("jdk.crypto.ec"))
  imageZip.set(layout.buildDirectory.file("distributions/${project.name}-linux-x64.zip"))
}

dependencies {
  implementation(project(":graph-guard"))
  implementation(project(":graph-guard-script"))
  implementation(project(":graph-guard-utils"))
  implementation(project(":graph-guard-verify"))
  implementation(libs.caffeine)
  implementation(libs.clikt)
  implementation(libs.jackson)
  implementation(libs.kotlinx.coroutines)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.ktor.server.netty)
  implementation(libs.ktor.server.core)
  implementation(libs.ktor.server.cors)
  implementation(libs.ktor.server.websockets)
  implementation(libs.logback.classic)
  implementation(libs.sqldelight.coroutines)
  implementation(libs.sqldelight.driver)
  runtimeOnly(libs.logback.encoder)

  testImplementation(libs.kotest.assertions)
  testImplementation(libs.kotest.runner)
  testImplementation(testFixtures(project(":graph-guard")))
  testImplementation(libs.neo4j.test.harness) { exclude(module = "neo4j-slf4j-provider") }
}

buildConfig {
  packageName(
    "${project.group}.${project.name}".reversed().replaceFirst("-", ".").reversed().replace("-", "")
  )
  buildConfigField(String::class.simpleName!!, "VERSION", "\"${project.version}\"")
}

sqldelight {
  databases {
    create("Database") {
      packageName.set("io.github.cfraser.graphguard.app.db")
      dialect(libs.sqldelight.dialect)
      module(libs.sqldelight.json)
    }
  }
}

tasks {
  withType<Test> {
    systemProperties = mapOf("graph-guard.e2e.test" to System.getProperty("graph-guard.e2e.test"))
    testLogging { showStandardStreams = true }
  }

  val shadowJar = named<ShadowJar>("shadowJar")
  distZip { mustRunAfter(shadowJar) }
  distTar { mustRunAfter(shadowJar) }
  startScripts { mustRunAfter(shadowJar, ":spotlessKotlin") }
  startShadowScripts { mustRunAfter(jar, ":spotlessKotlin") }

  val setupWeb =
    register<Copy>("setupWeb") {
      val buildWeb = project(":graph-guard-web").tasks.named("buildElm")
      dependsOn(buildWeb)
      from(buildWeb.map { it.outputs })
      into(layout.buildDirectory.dir("resources/main/static"))
    }

  processResources { dependsOn(setupWeb) }
}
