dependencies {
    api(platform(libs.spring.boot.dependencies))
    api(project(":application"))
    api(project(":event-contract"))
    api("com.fasterxml.jackson.core:jackson-databind")
    implementation(libs.aws.sdk.s3)
    implementation(libs.aws.sdk.url.connection.client)
    testImplementation(libs.testcontainers.junit.jupiter)
}
