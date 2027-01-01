import org.gradle.api.attributes.java.TargetJvmEnvironment
import org.gradle.api.attributes.Usage
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements

plugins {
    kotlin("jvm") version "2.4.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
    application
}

kotlin { jvmToolchain(21) }
application { mainClass.set("coda.MainKt") }
sourceSets.main { java.srcDir("native/plugins/java") }

val windows by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    extendsFrom(configurations.implementation.get())
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
        attribute(org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.attribute, org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.jvm)
    }
}
configurations.implementation {
    // Each target supplies its own native Skiko runtime below.
    exclude(group = "org.jetbrains.skiko", module = "skiko-awt-runtime-all")
    // The metadata-only JetBrains wrappers now have the same filenames as
    // the AndroidX runtime JARs. Select the implementations directly.
    exclude(group = "org.jetbrains.compose.runtime", module = "runtime")
    exclude(group = "org.jetbrains.compose.runtime", module = "runtime-saveable")
}
dependencies {
    val compose = "1.13.0"
    implementation("androidx.compose.runtime:runtime:$compose")
    implementation("androidx.compose.runtime:runtime-saveable:$compose")
    implementation("org.jetbrains.compose.desktop:desktop-jvm:$compose")
    implementation("org.jetbrains.compose.material3:material3-desktop:$compose")
    implementation("org.jetbrains.compose.material:material-icons-extended-desktop:1.7.3")
    implementation("dev.chrisbanes.haze:haze:1.7.3")
    implementation("io.github.kyant0:backdrop-desktop:2.0.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.11.0")
    implementation("org.json:json:20261213")
    implementation("net.java.dev.jna:jna-platform:5.19.1")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("com.squareup.okio:okio:3.18.2")
    implementation("org.apache.httpcomponents.core5:httpcore5:5.5.1")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("com.google.zxing:core:3.6.0")
    val skiko = "0.156.1"
    runtimeOnly("org.jetbrains.skiko:skiko-awt-runtime-linux-x64:$skiko")
    windows("org.jetbrains.skiko:skiko-awt-runtime-windows-x64:$skiko")
    testImplementation(kotlin("test-junit"))
}
tasks.register<Sync>("stageWindows") {
    from(tasks.jar, windows)
    into(layout.buildDirectory.dir("stage/app"))
}
tasks.withType<JavaExec>().configureEach {
    systemProperty("java.library.path", file("build/host/bin"))
}
tasks.test {
    // These fake origins resolve to the local test servers via an injected DNS.
    // An inherited development proxy would send fixtures outside the test process.
    val exclusions = System.getenv("no_proxy") ?: System.getenv("NO_PROXY").orEmpty()
    environment("no_proxy", "$exclusions,media.example.org,media.invalid")
    systemProperty("coda.classpath", sourceSets.main.get().runtimeClasspath.asPath)
    systemProperty("java.library.path", file("build/host/bin"))
}

val nativeHost = tasks.register("nativeHost") {
    val output = layout.buildDirectory.dir("host/bin")
    onlyIf { System.getProperty("os.name").startsWith("Linux") }
    inputs.files(fileTree("native") { exclude("**/build/**", "icloud/**", "system/**") })
    outputs.dir(output)
    doLast {
        val target = output.get().asFile.apply { mkdirs() }
        fileTree("native") { include("*/host.sh") }.sorted().forEach { script ->
            providers.exec { commandLine("bash", script.absolutePath, target.absolutePath) }.result.get().assertNormalExitValue()
        }
    }
}
tasks.test { dependsOn(nativeHost) }
tasks.named("run") { dependsOn(nativeHost) }
tasks.jar {
    // Compress related classes together in the outer installer and ZIP.
    entryCompression = ZipEntryCompression.STORED
    manifest.attributes["Implementation-Version"] = project.version.toString()
}

tasks.register<JavaExec>("probeCatalog") {
    group = "verification"
    description = "Exercise local, unmodified plugin catalogs through QuickJS (--args='index.json ...')"
    dependsOn(nativeHost, tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("coda.plugins.CatalogProbe")
    systemProperty("coda.classpath", sourceSets.main.get().runtimeClasspath.asPath)
}

// Run each CLI in its own JVM. Neither tool belongs on the application classpath.
val ktlintCli by configurations.creating { isCanBeConsumed = false }
val detektCli by configurations.creating { isCanBeConsumed = false }
dependencies {
    ktlintCli("com.pinterest.ktlint:ktlint-cli:1.8.0:all@jar")
    detektCli("io.gitlab.arturbosch.detekt:detekt-cli:1.23.8:all@jar")
}

val kotlinSources = fileTree("src") { include("main/kotlin/**/*.kt", "test/kotlin/**/*.kt") }
val ktlint = tasks.register<JavaExec>("ktlint") {
    group = "verification"
    description = "Check Kotlin imports and whitespace without rewriting sources."
    classpath = ktlintCli
    mainClass.set("com.pinterest.ktlint.Main")
    inputs.files(kotlinSources, ".editorconfig").withPathSensitivity(PathSensitivity.RELATIVE)
    val report = "build/reports/lint/ktlint.xml"
    outputs.file(report)
    args("--relative", "--reporter=plain", "--reporter=checkstyle,output=$report",
        "src/main/kotlin/**/*.kt", "src/test/kotlin/**/*.kt")
}
val detekt = tasks.register<JavaExec>("detekt") {
    group = "verification"
    description = "Check Kotlin source and tests for potential bugs and unused code."
    classpath = detektCli
    mainClass.set("io.gitlab.arturbosch.detekt.cli.Main")
    inputs.files(kotlinSources, "gradle/detekt.yml").withPathSensitivity(PathSensitivity.RELATIVE)
    val report = "build/reports/lint/detekt.xml"
    outputs.file(report)
    args("--parallel", "--input", "src/main/kotlin,src/test/kotlin", "--base-path", ".",
        "--build-upon-default-config", "--config", "gradle/detekt.yml", "--report", "xml:$report")
}
val lint = tasks.register("lint") {
    group = "verification"
    description = "Run ktlint and detekt on all Kotlin sources. Reports are in build/reports/lint."
    dependsOn(ktlint, detekt)
}
tasks.check { dependsOn(lint) }
