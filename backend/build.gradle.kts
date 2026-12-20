plugins {
    id("org.springframework.boot")
    id("io.spring.dependency-management")
    kotlin("jvm")
    kotlin("plugin.spring")
}

group = "bg.datecs.tms"
version = "0.1.0"

// Spring Boot 3.5 управлява по-стара версия на Kotlin; уеднаквяваме я с плъгина.
extra["kotlin.version"] = "2.2.21"

kotlin {
    jvmToolchain(21)
    compilerOptions { freeCompilerArgs.addAll("-Xjsr305=strict") }
}

springBoot {
    buildInfo()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-security")
    // Argon2id за паролите в Web (Argon2PasswordEncoder).
    implementation("org.bouncycastle:bcprov-jdk18on:1.79")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")

    // Профил local: вграден PostgreSQL при bootRun (не влиза в tms.jar).
    compileOnly("io.zonky.test:embedded-postgres:2.1.0")
    developmentOnly("io.zonky.test:embedded-postgres:2.1.0")
    developmentOnly(enforcedPlatform("io.zonky.test.postgres:embedded-postgres-binaries-bom:16.4.0"))

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.security:spring-security-test")
    // Истински PostgreSQL без Docker (бинарни файлове за Windows/Linux/macOS).
    testImplementation("io.zonky.test:embedded-postgres:2.1.0")
    testImplementation(enforcedPlatform("io.zonky.test.postgres:embedded-postgres-binaries-bom:16.4.0"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.jar { enabled = false }
tasks.bootJar { archiveFileName.set("tms.jar") }

tasks.test {
    useJUnitPlatform()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
