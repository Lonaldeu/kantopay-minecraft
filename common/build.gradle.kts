plugins {
    java
}

repositories {
    mavenCentral()
}

// Resolve MiniPlaceholders/Adventure (Java 21) separately from the Java 8 compileOnly classpath.
// Compiled against MiniPlaceholders 3.x (2.x is source-incompatible).
val modernApi: Configuration = configurations.create("modernApi") {
    isCanBeResolved = true
    isCanBeConsumed = false
    attributes {
        attribute(org.gradle.api.attributes.java.TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 21)
    }
}

dependencies {
    // Both platforms provide Gson at runtime; never shaded.
    compileOnly("com.google.code.gson:gson:2.10.1")
    // YamlConfig (Velocity + mod loaders). Bukkit has its own YAML and only borrows
    // YamlConfig.describe, against the server's copy; the modules that need it shade and
    // relocate it.
    compileOnly("org.yaml:snakeyaml:2.2")
    // MiniPlaceholders (optional at runtime). See modernApi above for why it is not compileOnly.
    modernApi("io.github.miniplaceholders:miniplaceholders-api:3.0.0")
    // Adventure is not exposed transitively by miniplaceholders-api, and the server
    // provides it at runtime, so name the pieces we compile against explicitly.
    modernApi("net.kyori:adventure-api:4.17.0")
    modernApi("net.kyori:adventure-text-minimessage:4.17.0")
    modernApi("net.kyori:adventure-text-serializer-legacy:4.17.0")
}

// Rewrite API_BASE_URL into build/variant-src so src/ stays untouched.
val variants = mapOf("KantoPay" to "https://kantopay.com")
val variant = (findProperty("variant") as String?) ?: "KantoPay"
val apiBaseUrl = variants[variant]
    ?: error("Unknown -Pvariant=$variant - pick one of: ${variants.keys.joinToString()}")
val variantSrcDir = layout.buildDirectory.dir("variant-src/$variant").get().asFile

// Mirror src/main/java with API_BASE_URL rewritten (Sync removes stale files).
val generateVariantSource = tasks.register<Sync>("generateVariantSource") {
    description = "Copies src/main/java with API_BASE_URL rewritten for the '$variant' variant."
    val url = apiBaseUrl
    val outDir = variantSrcDir
    inputs.property("apiBaseUrl", url)
    from("src/main/java")
    into(outDir)
    // Explicit UTF-8 so filtering preserves section signs (§) on Windows.
    filteringCharset = "UTF-8"
    filter { line ->
        if (line.contains("String API_BASE_URL ="))
            """    private static final String API_BASE_URL = "$url";"""
        else line
    }
    doLast {
        val f = File(outDir, "dev/lonaldeo/kantopay/KantoPayApi.java")
        check(f.readText(Charsets.UTF_8).contains("""API_BASE_URL = "$url";""")) {
            "Variant rewrite missed API_BASE_URL in ${f.name}."
        }
    }
}

sourceSets.named("main") {
    java.setSrcDirs(listOf(variantSrcDir))
}

java {
    // The BUILD needs JDK 25+ (Minecraft 26.4+, which the mod modules compile against, is
    // Java 25 bytecode), even though THIS module's output is Java 8 so the Spigot jar loads
    // on 1.8-era servers. JDK 25 still emits Java 8 class files (with a deprecation warning).
    toolchain { languageVersion.set(JavaLanguageVersion.of(25)) }
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
    dependsOn(generateVariantSource)
}

// The modern-JVM jars are compile-time only; they never enter any shaded jar.
tasks.compileJava {
    classpath += modernApi
}

/*
 * Unit tests (./gradlew :common:test -Ploader=none) for the pure functions: RichText and the
 * GG-wave matcher. The test source set compiles against main's OUTPUT, which is the compiled
 * build/variant-src tree, so the tests see exactly what ships. Everything below is
 * test-scoped: the platform modules consume this module's runtime variant (main classes
 * only), so neither JUnit nor the test copy of Gson can reach a shaded jar.
 */
dependencies {
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    // Gradle 9 no longer supplies the launcher itself.
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // Main compiles against Gson as compileOnly (the server provides it), which the test
    // classpath does not inherit; Celebrations references it, so the JVM may need it to load.
    testImplementation("com.google.code.gson:gson:2.10.1")
    // Likewise SnakeYAML, for YamlConfig's error wording.
    testImplementation("org.yaml:snakeyaml:2.2")
}

tasks.test {
    useJUnitPlatform()
}
