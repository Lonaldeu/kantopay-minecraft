plugins {
    java
    id("com.gradleup.shadow") version "9.0.0"
}

repositories {
    mavenCentral()
    maven("https://hub.spigotmc.org/nexus/content/repositories/snapshots/")
    maven("https://oss.sonatype.org/content/repositories/snapshots/")
    maven("https://repo.extendedclip.com/content/repositories/placeholderapi/")
}

dependencies {
    // The plugin itself. Shaded in, so the server sees one jar.
    implementation(project(":common"))
    // Spigot API (NOT Paper) so the jar loads on Spigot/Paper 1.8 -> latest.
    // Newer APIs (model data, profiles, hex) are called defensively / version-guarded.
    compileOnly("org.spigotmc:spigot-api:1.20.6-R0.1-SNAPSHOT")
    compileOnly("com.google.code.gson:gson:2.10.1")
    compileOnly("me.clip:placeholderapi:2.11.6")
    // XSeries (shaded) - cross-version material resolution incl. the 1.13 flattening, so
    // PLAYER_HEAD / stained-glass-panes etc. resolve correctly on 1.8-1.12.
    implementation("com.github.cryptomorin:XSeries:14.1.0")
}

// Same default as :common. Only :common validates the value; a bad -Pvariant fails there.
val variant = (findProperty("variant") as String?) ?: "KantoPay"

java {
    toolchain { languageVersion.set(JavaLanguageVersion.of(25)) }
    // Java 8 bytecode so the jar loads on 1.8-era servers (Java 8), the same way
    // Tebex/CraftingStore do (build on a modern JDK, emit Java 8 classes).
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(8)
}

tasks.processResources {
    val pluginName = variant   // task-local: see the configuration-cache note in :common
    // Declared input: src/main/resources is byte-identical between variants, so without
    // this processResources stays up-to-date and the second jar ships the first jar's
    // plugin.yml (wrong plugin name).
    inputs.property("pluginName", pluginName)
    filteringCharset = "UTF-8"
    filesMatching("plugin.yml") {
        filter { line -> if (line.startsWith("name:")) "name: $pluginName" else line }
    }
}

// Don't produce the thin jar at all - it lacks common and XSeries and would be useless.
tasks.jar {
    enabled = false
}

tasks.shadowJar {
    archiveClassifier.set("")
    archiveFileName.set("$variant.jar")
    // Zero NMS/CraftBukkit refs: tell Paper 1.20.5+ to skip PluginRemapper entirely.
    manifest {
        attributes("paperweight-mappings-namespace" to "mojang")
    }
    // Strip unused shaded XSeries classes (profiles, NoteBlockMusic, XWorldBorder, etc.)
    // while keeping :common intact so reflection and public API types are never pruned.
    minimize {
        exclude(project(":common"))
    }
    // Relocate XSeries so it can't clash with another plugin's shaded copy.
    relocate("com.cryptomorin.xseries", "dev.lonaldeo.kantopay.libs.xseries")
}

tasks.build {
    dependsOn(tasks.shadowJar)
}
