plugins {
    alias(libs.plugins.spring.boot)
}

dependencies {
    implementation(platform(libs.spring.boot.dependencies))
    implementation(project(":event-contract"))
    implementation(project(":search-query"))
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.kafka:spring-kafka")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:kafka:1.21.3")
    testImplementation(libs.testcontainers.junit.jupiter)
}

tasks.processTestResources {
    from(rootProject.projectDir.resolve("../infra/opensearch")) {
        include("products-v1.json", "products-aliases.json")
    }
}
