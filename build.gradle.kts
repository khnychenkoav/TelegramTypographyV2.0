plugins {
    kotlin("jvm") version "2.0.0"
    kotlin("plugin.serialization") version "2.0.0"
    application
}

group = "com.azarin.typography"
version = providers.gradleProperty("releaseVersion").getOrElse("3.9.4")


dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime:1.22.0")
    implementation("ai.djl.huggingface:tokenizers:0.33.0")
    implementation("org.xerial:sqlite-jdbc:3.51.3.0")
    implementation("net.java.dev.jna:jna-platform:5.17.0")
    implementation("com.github.rholder:snowball-stemmer:1.3.0.581.1")
    implementation("com.formdev:flatlaf:3.6.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    implementation("io.github.kotlin-telegram-bot.kotlin-telegram-bot:telegram:6.3.0")
    implementation("com.squareup.retrofit2:retrofit:2.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.slf4j:slf4j-simple:2.0.13")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    implementation("io.github.jaredmdobson:concentus:1.0.2")
    implementation("com.github.librepdf:openpdf:2.0.3")
    testImplementation(platform("org.junit:junit-bom:5.10.3"))
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.processResources {
    val buildVersion = project.version.toString()
    inputs.property("buildVersion", buildVersion)
    filesMatching("build-info.properties") { expand("version" to buildVersion) }
}

tasks.test {
    useJUnitPlatform()
}

kotlin {
    jvmToolchain(21)
    compilerOptions { freeCompilerArgs.add("-Xjvm-default=all") }
}

application {
    mainClass.set("com.azarin.typography.MainKt")
    applicationDefaultJvmArgs = listOf("-Dfile.encoding=UTF-8")
}
