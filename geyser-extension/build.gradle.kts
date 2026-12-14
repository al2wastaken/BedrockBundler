plugins {
    alias(libs.plugins.shadow)
}

dependencies {
    implementation(project(":common"))
    implementation(libs.gson)
    compileOnly(libs.geyser.api)
    testImplementation(libs.geyser.api)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.processResources {
    val props = mapOf("version" to project.version)
    inputs.properties(props)
    filesMatching("extension.yml") { expand(props) }
}

tasks.shadowJar {
    archiveBaseName.set("BedrockBundlerExtension")
    archiveClassifier.set("")
    relocate("com.google.gson", "dev.bedrockbundler.libs.gson")
}

tasks.build {
    dependsOn(tasks.shadowJar)
}
