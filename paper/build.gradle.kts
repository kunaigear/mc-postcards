plugins {
    java
    id("io.papermc.paperweight.userdev") version "2.0.0-beta.24"
    id("xyz.jpenilla.run-paper") version "3.1.0"
}

val p = { key: String -> property(key).toString() }

version = "${p("mod_version")}+${p("minecraft_version")}"
group = p("maven_group")

base {
    archivesName = "postcards-paper"
}

repositories {
    mavenCentral()
}

// The renderer, cameras, commands and webhook are the Fabric mod's own code, built here against Paper's server.
sourceSets.main {
    java.srcDir(rootProject.file("src/main/java"))
    resources.srcDir(rootProject.file("src/main/resources"))
}

dependencies {
    paperweight.paperDevBundle(p("paper_version"))
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(p("java_version").toInt())
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = p("java_version").toInt()
}

tasks.processResources {
    val props = mapOf("version" to project.version, "minecraft_version" to p("minecraft_version"))
    inputs.properties(props)
    filesMatching("paper-plugin.yml") { expand(props) }
}

tasks.jar {
    from(rootProject.file("LICENSE"))
}

tasks.runServer {
    minecraftVersion(p("minecraft_version"))
    runDirectory = rootProject.file("run/paper")
}
