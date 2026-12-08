plugins {
    alias(libs.plugins.spring.boot)
}

tasks.register<JavaExec>("importSearchCandidate") {
    description = "Import a validated local snapshot into a new isolated OpenSearch candidate"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.bidflow.search.SearchCandidateImport")
    javaLauncher.set(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(21))
    })
    workingDir = rootProject.projectDir.parentFile
}

tasks.register<JavaExec>("replaySearchCandidate") {
    description = "Initialize or resume a local candidate up to the captured Kafka end offsets"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.bidflow.search.SearchCandidateReplay")
    javaLauncher.set(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(21))
    })
    workingDir = rootProject.projectDir.parentFile
}

dependencies {
    implementation(platform(libs.spring.boot.dependencies))
    implementation(project(":event-contract"))
    implementation(project(":search-query"))
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.kafka:spring-kafka")
    runtimeOnly(libs.aws.msk.iam.auth)
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:kafka:1.21.3")
    testImplementation(libs.testcontainers.junit.jupiter)
}

tasks.processTestResources {
    from(rootProject.projectDir.resolve("../infra/opensearch")) {
        include("products-v1.json", "products-aliases.json")
    }
}
