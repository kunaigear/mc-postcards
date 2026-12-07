plugins {
    id("net.fabricmc.fabric-loom") version "1.19.4"
}

val p = { key: String -> property(key).toString() }

version = "${p("mod_version")}+${p("minecraft_version")}"
group = p("maven_group")

base {
    archivesName = "postcards-fabric"
}

repositories {
    maven("https://api.modrinth.com/maven") {
        content { includeGroup("maven.modrinth") }
    }
    maven("https://maven.nucleoid.xyz/")
    mavenCentral()
}

dependencies {
    minecraft("com.mojang:minecraft:${p("minecraft_version")}")
    implementation("net.fabricmc:fabric-loader:${p("loader_version")}")
    implementation("net.fabricmc.fabric-api:fabric-api:${p("fabric_api_version")}")

    // The renderer reads game assets from Polymer's resource pack and draws Polymer's virtual entities.
    // Required at runtime, not bundled.
    for (module in listOf("polymer-resource-pack", "polymer-virtual-entity", "polymer-autohost")) {
        implementation("eu.pb4:$module:${p("polymer_version")}")
    }
    for (module in listOf("polymer-core", "polymer-resource-pack-extras")) {
        runtimeOnly("eu.pb4:$module:${p("polymer_version")}")
    }
}

// Code that only the Fabric mod uses. The shared code in src/main is also built into the Paper plugin (paper/).
sourceSets.main {
    java.srcDir("src/fabric/java")
    resources.srcDir("src/fabric/resources")
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(p("java_version").toInt())
    withSourcesJar()
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = p("java_version").toInt()
}

tasks.processResources {
    val props = mapOf(
        "version" to project.version,
        "minecraft_version" to p("minecraft_version"),
        "loader_version" to p("loader_version"),
    )
    inputs.properties(props)
    filesMatching("fabric.mod.json") { expand(props) }
}

tasks.jar {
    from("LICENSE")
}

// ---------------------------------------------------------------------------------------------
// Dev-only test mod: `./gradlew runDevtestServer`, then run `pctest` in the console. It drives the
// real commands as fake players with different permission levels. Never part of the release jar.
val devtest: SourceSet by sourceSets.creating {
    compileClasspath += sourceSets.main.get().compileClasspath + sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().runtimeClasspath + sourceSets.main.get().output
}

// ---------------------------------------------------------------------------------------------
// Optional client helper (its own jar): fills in the player's FOV and freecam view for /postcard set.
// It doesn't use any of the server mod's code.
val client: SourceSet by sourceSets.creating {
    compileClasspath += sourceSets.main.get().compileClasspath
    runtimeClasspath += sourceSets.main.get().runtimeClasspath
}

tasks.named<ProcessResources>("processClientResources") {
    val props = mapOf("version" to project.version, "minecraft_version" to p("minecraft_version"))
    inputs.properties(props)
    filesMatching("fabric.mod.json") { expand(props) }
}

val clientJar = tasks.register<Jar>("clientJar") {
    archiveBaseName = "postcards-fabric-client-helper"
    from(client.output)
    from("LICENSE")
}

tasks.assemble { dependsOn(clientJar) }

// -PbenchFreeze, or -PbenchFreeze=true, for the render benchmark.
val benchFreeze = (findProperty("benchFreeze")?.toString() ?: "false") != "false"

loom {
    mods {
        register("postcards") { sourceSet(sourceSets.main.get()) }
        register("postcards-devtest") { sourceSet(devtest) }
        register("postcards-client") { sourceSet(client) }
    }
    runs {
        register("devtestServer") {
            server()
            source(devtest)
            runDir("run")
            // Pass -PsmallServer to emulate a 2-core host with a 3 GB heap and log GC pauses.
            if (project.hasProperty("smallServer")) {
                vmArgs("-XX:ActiveProcessorCount=2", "-Xmx3G", "-Xlog:gc:file=gc.log:uptime,level,tags")
            }
        }
        // The render benchmark, see docs/development.md. Its own server folder and world, never `run/world`.
        register("benchmark") {
            server()
            source(devtest)
            runDir("run/benchmark")
            val bench = { key: String, default: String -> findProperty(key)?.toString() ?: default }
            vmArgs("-XX:ActiveProcessorCount=${bench("benchCores", "2")}", "-Xmx${bench("benchHeap", "3G")}",
                   "-Xlog:gc:file=gc.log:uptime,level,tags:filecount=0", "-XX:FlightRecorderOptions:stackdepth=512")
            property("postcards.benchmark", "true")
            property("postcards.benchmark.mobs", bench("benchMobs", "200"))
            property("postcards.benchmark.maxHitches", bench("benchMaxHitches", "-1"))
            property("postcards.benchmark.minTps", bench("benchMinTps", "-1"))
            property("postcards.benchmark.label", bench("benchLabel", ""))
            property("postcards.benchmark.rounds", bench("benchRounds", "1"))
            property("postcards.benchmark.freeze", benchFreeze.toString())
        }
    }
}

tasks.matching { it.name == "runBenchmark" }.configureEach {
    val dir = file("run/benchmark")
    val port = findProperty("benchPort")?.toString() ?: "25570"
    val cpuShare = findProperty("benchCpuShare")?.toString()
    val size = listOf("benchWidth" to "width", "benchHeight" to "height").mapNotNull { (property, key) ->
        findProperty(property)?.let { "\"$key\": ${it.toString().toIntOrNull() ?: throw GradleException("-P$property must be a whole number, not '$it'")}" }
    }
    doFirst {
        dir.resolve("config/postcards").mkdirs()
        dir.resolve("eula.txt").writeText("eula=true\n")
        val properties = dir.resolve("server.properties")
        if (!properties.exists()) {
            properties.writeText("level-seed=12345\nonline-mode=false\nserver-port=25570\npause-when-empty-seconds=-1\nmax-tick-time=-1\n")
        }
        properties.writeText(properties.readText().replace(Regex("(?m)^server-port=.*$"), "server-port=$port"))
        // The defaults of the build under test, without a daily schedule that could start renders of its own.
        // Nobody joins the benchmark server, so fullSpeedWhenEmpty would turn the throttle off.
        val config = mutableListOf("\"scheduleTimes\": []", "\"fullSpeedWhenEmpty\": false")
        cpuShare?.let {
            config += "\"renderCpuShare\": ${it.toDoubleOrNull() ?: throw GradleException("-PbenchCpuShare must be a number, not '$it'")}"
            config += "\"adaptiveCpuShare\": false"
        }
        config += size
        // Lossless pictures for comparing pixels, never falling back to JPEG for size.
        if (benchFreeze) config += listOf("\"imageFormat\": \"png\"", "\"maxUploadBytes\": 1000000000")
        dir.resolve("config/postcards/config.json").writeText(config.joinToString(", ", "{", "}\n"))
        dir.resolve("benchmark-result.txt").delete()
    }
    doLast {
        val result = dir.resolve("benchmark-result.txt")
        val text = if (result.exists()) result.readText().trim() else "no result; the server stopped early"
        if (text != "PASS") throw GradleException("Benchmark: $text")
    }
}

// The dev test mod as a standalone jar, for trying it on a production server next to other mods.
tasks.register<Jar>("devtestJar") {
    archiveBaseName = "postcards-devtest"
    from(devtest.output)
}
