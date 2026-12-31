plugins {
    java
    id("com.gradleup.shadow") version "9.0.0"
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    // The plugin itself. Shaded in, so the proxy sees one jar.
    implementation(project(":common"))
    // Velocity 3.3 is the current API line; it requires Java 17 and bundles Gson,
    // Adventure (incl. MiniMessage) and SLF4J, so none of those are shaded.
    compileOnly("com.velocitypowered:velocity-api:3.3.0-SNAPSHOT")
    compileOnly("com.google.code.gson:gson:2.10.1")
    // config.yml / messages.yml are YAML on every platform so one file serves both.
    // Velocity does not bundle a YAML parser, so this one is shaded and relocated.
    implementation("org.yaml:snakeyaml:2.2")
}

val variant = (findProperty("variant") as String?) ?: "KantoPay"

java {
    toolchain { languageVersion.set(JavaLanguageVersion.of(25)) }
    // Velocity 3.x requires Java 17. The shaded :common classes are Java 8 and load fine.
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(17)
}

tasks.processResources {
    val pluginName = variant
    // A Velocity plugin id must be lowercase [a-z0-9-_]; the display name keeps the case.
    val pluginId = variant.lowercase()
    inputs.property("pluginName", pluginName)
    inputs.property("pluginId", pluginId)
    filteringCharset = "UTF-8"
    filesMatching("velocity-plugin.json") {
        filter { line ->
            line.replace("\"id\": \"kantopay\"", "\"id\": \"$pluginId\"")
                .replace("\"name\": \"KantoPay\"", "\"name\": \"$pluginName\"")
        }
    }
}

tasks.jar {
    enabled = false
}

tasks.shadowJar {
    archiveClassifier.set("")
    archiveFileName.set("$variant-Velocity.jar")
    exclude("META-INF/maven/**")
    relocate("org.yaml.snakeyaml", "dev.lonaldeo.kantopay.libs.yaml")
}

tasks.build {
    dependsOn(tasks.shadowJar)
}
