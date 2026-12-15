plugins {
    kotlin("jvm")
    id("io.github.rodrigotimoteo.mutkt") version "0.6.1"
}
kotlin { jvmToolchain(17) }
dependencies {
    testImplementation(kotlin("test-junit5"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.11.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.11.3")
}
tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = false
    }
}

// Experiment-only bootstrap: existing CI provides Gradle 8.10.2; run MutKt
// separately under Gradle 8.11.1 in a nested build. Guarded against recursion.
if (System.getenv("MUTKT_NESTED") == null && file("../mutkt-run.flag").exists()) {
    tasks.test {
        doLast {
            val work = layout.buildDirectory.dir("mutkt-bootstrap").get().asFile
            work.mkdirs()
            val zip = work.resolve("gradle-8.11.1-bin.zip")
            if (!zip.exists()) {
                java.net.URL("https://services.gradle.org/distributions/gradle-8.11.1-bin.zip")
                    .openStream().use { input -> zip.outputStream().use { input.copyTo(it) } }
            }
            if (!work.resolve("gradle-8.11.1/bin/gradle").exists()) {
                ant.invokeMethod("unzip", mapOf("src" to zip, "dest" to work))
            }
            val gradleBin = work.resolve("gradle-8.11.1/bin/gradle")
            gradleBin.setExecutable(true)
            val start = System.currentTimeMillis()
            val proc = ProcessBuilder(
                gradleBin.absolutePath, "--no-daemon", ":core:mutkt", "--console=plain"
            ).directory(rootDir).redirectErrorStream(true)
                .apply {
                    environment()["MUTKT_NESTED"] = "1"
                    environment()["GRADLE_USER_HOME"] = work.resolve("gradle-home").absolutePath
                }.start()
            val output = proc.inputStream.bufferedReader().readText()
            val exit = proc.waitFor()
            val elapsed = (System.currentTimeMillis() - start) / 1000
            println("=== MUTKT NESTED GRADLE 8.11.1 START ===")
            println(output)
            println("=== MUTKT NESTED EXIT=$exit ELAPSED_SEC=$elapsed ===")
            if (exit != 0) throw GradleException("Nested MutKt failed exit=$exit")
        }
    }
}
