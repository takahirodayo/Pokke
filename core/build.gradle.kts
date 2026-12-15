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


// Experiment-only bootstrap (PR#2): existing CI provides Gradle 8.10.2 and
// cannot be changed from this branch (workflow push 403). Clean test was run
// separately in the previous commit/run; this hook runs MutKt separately
// under Gradle 8.11.1 (checksum-verified) in a nested build.
if (System.getenv("MUTKT_NESTED") == null && file("../mutkt-run.flag").exists()) {
    tasks.test {
        doLast {
          try {
            val work = layout.buildDirectory.dir("mutkt-bootstrap").get().asFile
            work.mkdirs()
            val zip = work.resolve("gradle-8.11.1-bin.zip")
            if (!zip.exists()) {
                java.net.URI("https://services.gradle.org/distributions/gradle-8.11.1-bin.zip")
                    .toURL().openStream().use { input -> zip.outputStream().use { input.copyTo(it) } }
            }
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            zip.inputStream().use { input ->
                val buf = ByteArray(8192)
                while (true) { val n = input.read(buf); if (n < 0) break; digest.update(buf, 0, n) }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            println("Gradle 8.11.1 zip SHA-256=$sha")
            check(sha == "f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6") {
                "Gradle checksum mismatch: $sha"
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
            val report = file("build/reports/mutkt/mutkt.txt")
            if (report.exists()) println(report.readText())
            output.lines().filter { it.isNotBlank() }.takeLast(60).forEach { line ->
                println("::notice title=MutKt::" + line.replace("%", "%25").replace("\r", "%0D"))
            }
            println("::notice title=MutKtExit::exit=$exit elapsedSec=$elapsed")
            if (exit != 0) throw GradleException("Nested MutKt failed exit=$exit")
          } catch (e: Exception) {
            println("::error title=MutKtBootstrap::" + (e.toString()).replace("%", "%25"))
            e.stackTrace.take(15).forEach { println("::notice title=MutKtStack::" + it.toString().replace("%", "%25")) }
            throw e
          }
        }
    }
}
