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



// Experiment-only bootstrap (PR#2): clean test ran separately in run
// 49471071472; this hook runs MutKt separately under Gradle 8.11.1
// (SHA-256 f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6).
if (System.getenv("MUTKT_NESTED") == null && file("../mutkt-run.flag").exists()) {
    tasks.test {
        doLast {
            val script = """
                set -e
                cd ..
                mkdir -p core/build/mutkt-bootstrap
                cd core/build/mutkt-bootstrap
                curl -sL -o gradle-8.11.1-bin.zip https://services.gradle.org/distributions/gradle-8.11.1-bin.zip
                echo "f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6  gradle-8.11.1-bin.zip" | sha256sum -c -
                unzip -q -o gradle-8.11.1-bin.zip
                cd ../../..
                export MUTKT_NESTED=1
                export GRADLE_USER_HOME=${'$'}PWD/core/build/mutkt-bootstrap/gradle-home
                time ./core/build/mutkt-bootstrap/gradle-8.11.1/bin/gradle --no-daemon :core:mutkt --console=plain
                cat core/build/reports/mutkt/mutkt.txt || true
            """.trimIndent()
            val proc = ProcessBuilder("bash", "-c", script)
                .directory(projectDir).redirectErrorStream(true).start()
            val output = proc.inputStream.bufferedReader().readText()
            val exit = proc.waitFor()
            println(output)
            output.lines().filter { line -> listOf("Mutants:","KILLED","SURVIVED","TIMEOUT","NO_COVERAGE","ERROR","Score:","Survivors","line ","real","BUILD","sha256","OK").any { line.contains(it) } }.take(90).forEach { line ->
                println("::notice title=MutKt::" + line.replace("%", "%25"))
            }
            println("::notice title=MutKtExit::exit=" + exit)
            if (exit != 0) throw GradleException("Nested MutKt failed exit=" + exit)
        }
    }
}
