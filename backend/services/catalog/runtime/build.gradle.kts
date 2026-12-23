plugins {
    alias(libs.plugins.spring.boot)
}

sourceSets.test {
    resources.srcDir(rootProject.layout.projectDirectory.dir("../infra/local/catalog-db"))
}

dependencies {
    implementation(platform(libs.spring.boot.dependencies))
    implementation(project(":domain"))
    implementation(project(":application"))
    implementation(project(":event-contract"))
    implementation(project(":listing-io"))
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.kafka:spring-kafka")
    implementation(libs.flyway.core)
    implementation(libs.flyway.database.postgresql)
    runtimeOnly(libs.postgresql)
    runtimeOnly(libs.aws.msk.iam.auth)
    // Migration rehearsals need Auction's JDBC reader and migration resources.
    testImplementation(project(":adapters"))
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation("org.springframework:spring-test")
    testImplementation("org.testcontainers:kafka:1.21.3")
}

// The loopback Catalog launcher is only available on the test classpath.
tasks.register("printSplitActivityClasspath") {
    val testSource = sourceSets.test.get()
    dependsOn(testSource.classesTaskName)
    doLast { println(testSource.runtimeClasspath.asPath) }
}
