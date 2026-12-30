plugins {
    id("java-library")
}

dependencies {
    api("org.springframework.boot:spring-boot-starter-opentelemetry")
    api(libs.otel.logback.appender)
}

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    enabled = false
}

tasks.named<Jar>("jar") {
    enabled = true
}