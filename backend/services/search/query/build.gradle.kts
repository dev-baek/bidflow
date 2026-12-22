dependencies {
    api(platform(libs.spring.boot.dependencies))
    api("com.fasterxml.jackson.core:jackson-databind")
    implementation("org.springframework:spring-web")
    implementation(libs.aws.sdk.url.connection.client)
    implementation(libs.aws.sdk.http.auth.aws)
    implementation(libs.aws.sdk.auth)
}
