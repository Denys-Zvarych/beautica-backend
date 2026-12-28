import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification

// Build-classpath only (never shipped): the Boot 3.5.16 Gradle plugin brings jackson 2.21.4,
// commons-compress 1.27.1, httpclient5 5.5.2 and httpcore5 5.3.6. Each constraint raises one of them;
// drop it once the plugin brings a version at least this new.
buildscript {
    dependencies {
        constraints {
            classpath("com.fasterxml.jackson.core:jackson-core:2.21.10")
            classpath("com.fasterxml.jackson.core:jackson-databind:2.21.10")
            classpath("org.apache.commons:commons-compress:1.28.0")
            classpath("org.apache.httpcomponents.client5:httpclient5:5.6.5")
            classpath("org.apache.httpcomponents.core5:httpcore5:5.4.4")
            classpath("org.apache.httpcomponents.core5:httpcore5-h2:5.4.4")
        }
    }
}

plugins {
    java
    id("org.springframework.boot") version "3.5.16"
    id("io.spring.dependency-management") version "1.1.7"
    jacoco
}

group = "com.beautica"
version = "0.0.1-SNAPSHOT"

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

configurations {
    compileOnly {
        extendsFrom(configurations.annotationProcessor.get())
    }
}

repositories {
    mavenCentral()
}

// Override Boot 3.5.16's managed Flyway 11.7.2 with 11.20.3, the newest 11.x on Maven Central. The override
// began because Boot's earlier Flyway 10.x did not support PostgreSQL 18, which we pin everywhere; we do not
// step back from the newer release. Boot dependency management is kept.
extra["flyway.version"] = "11.20.3"

// CVE patch overrides on the Boot 3.5.16 line. Delete each one once the Boot BOM manages a version at least
// this new.
// Tomcat (managed 10.1.55).
extra["tomcat.version"] = "10.1.62"
// Jackson (managed 2.21.4): 2.21.10 covers the newest alerts.
extra["jackson-bom.version"] = "2.21.10"
// pgjdbc (managed 42.7.11).
extra["postgresql.version"] = "42.7.15"

// Runtime patch overrides for the open Dependabot alerts of these libraries (phase 701, alert numbers in
// docs/backend-phases/dependabot-roadmap.md). DependencyCveRegressionTest pins Netty, Thymeleaf (core and spring6),
// Logback, Log4j API and commons-lang3.
// Netty (from the AWS SDK and Firebase; managed 4.1.135). Stays on 4.1, Boot 4 brings 4.2.
extra["netty.version"] = "4.1.142.Final"
// Thymeleaf email and web templates (managed 3.1.5).
extra["thymeleaf.version"] = "3.1.8.RELEASE"
// Logback (managed 1.5.34).
extra["logback.version"] = "1.5.38"
// Log4j API, only used through log4j-to-slf4j (managed 2.24.3).
extra["log4j2.version"] = "2.25.6"
// commons-lang3 (managed 3.17.0).
extra["commons-lang3.version"] = "3.18.0"
// HttpClient 5 and HttpCore 5 (managed 5.5.2 and 5.3.6): in the bootJar as firebase-admin's FCM transport,
// and used by the tests' TestRestTemplate. The AWS SDK's apache-client stays on HttpClient 4.5.14.
extra["httpclient5.version"] = "5.6.5"
extra["httpcore5.version"] = "5.4.4"
// OpenTelemetry (managed 1.49.0): firebase-admin asks for 1.62.0 and Boot lowers it to a version with
// GHSA-ccrj-gw8r-854m and GHSA-rcgg-9c38-7xpx (phase 706).
extra["opentelemetry.version"] = "1.68.0"

dependencies {
    // Web
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-validation")

    // Data
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    runtimeOnly("org.postgresql:postgresql")

    // Flyway
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")

    // Security
    implementation("org.springframework.boot:spring-boot-starter-security")

    // Rate limiting
    implementation("com.bucket4j:bucket4j-core:8.10.1")
    implementation("com.github.ben-manes.caffeine:caffeine")

    // JWT (JJWT 0.12)
    implementation("io.jsonwebtoken:jjwt-api:0.12.6")
    runtimeOnly("io.jsonwebtoken:jjwt-impl:0.12.6")
    runtimeOnly("io.jsonwebtoken:jjwt-jackson:0.12.6")

    // Email
    implementation("org.springframework.boot:spring-boot-starter-mail")
    implementation("org.springframework.boot:spring-boot-starter-thymeleaf")

    // Cloudflare R2 (S3-compatible).
    // BOM pinned to the latest stable GA on Maven Central as of the Phase 7.2 implementation
    // (2.44.4 — released May 2026). AWS SDK v2 follows semver within the 2.x line, so all
    // 2.x BOM versions are wire-compatible with the R2 S3-compatible API.
    implementation(platform("software.amazon.awssdk:bom:2.44.4"))
    implementation("software.amazon.awssdk:s3")
    // Explicit at compile-time so S3Config can configure Apache HttpClient 4.5 timeouts
    // (default httpClientBuilder leaves socketTimeout=0 / infinite — Phase 7.2 perf LOW).
    implementation("software.amazon.awssdk:apache-client")

    // Firebase Admin SDK (push notifications)
    implementation("com.google.firebase:firebase-admin:9.12.0") {
        // Both come with the unused Cloud Storage client. jackson-dataformat-xml makes Spring MVC accept and answer
        // XML on every endpoint; woodstox replaces the JDK's XML parser for the whole JVM, the AWS SDK's S3
        // parsing included (DependencyCveRegressionTest, phase 706).
        exclude(group = "com.fasterxml.jackson.dataformat", module = "jackson-dataformat-xml")
        exclude(group = "com.fasterxml.woodstox", module = "woodstox-core")
    }
    constraints {
        // firebase-admin brings Guava 33.6.0, which Dependabot alert 145 still covers (phase 706).
        implementation("com.google.guava:guava:33.8.0-jre")
    }

    // API docs
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:2.8.17")

    // Observability
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    // Phase 371: Sentry error reporting (EU region). No Sentry Gradle plugin: source-context upload would
    // need an auth token in Railway's build, and JVM stack traces are unobfuscated.
    implementation("io.sentry:sentry-spring-boot-starter-jakarta:8.60.0")
    implementation("io.sentry:sentry-logback:8.60.0")

    // Dev tooling — local-only automatic restart on recompile.
    // 'developmentOnly' is excluded from the repackaged bootJar by the Spring Boot
    // plugin, so DevTools never ships in the production artifact.
    developmentOnly("org.springframework.boot:spring-boot-devtools")

    // Lombok
    compileOnly("org.projectlombok:lombok")
    annotationProcessor("org.projectlombok:lombok")
    testCompileOnly("org.projectlombok:lombok")
    testAnnotationProcessor("org.projectlombok:lombok")

    // Testing
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation("org.testcontainers:postgresql")
    constraints {
        // Testcontainers brings commons-compress 1.24.0.
        testImplementation("org.apache.commons:commons-compress:1.28.0")
    }
    testImplementation("org.junit.platform:junit-platform-launcher")
    // Apache HttpClient 5 — required for TestRestTemplate to support PATCH
    // (JDK HttpURLConnection rejects PATCH; HttpComponentsClientHttpRequestFactory does not)
    testImplementation("org.apache.httpcomponents.client5:httpclient5")
    // WireMock — stubs the Turbosms HTTP endpoint in TurbosmsService tests (Phase 13.1).
    testImplementation("org.wiremock:wiremock-standalone:3.9.1")
    // ArchUnit (Phase 29.5) — test-only. The closure-reminder path's "never writes
    // bookings.status" guarantee is a transitive-call assertion, not expressible as a grep (a
    // grep-based substitute passes the moment the call moves one indirection away). See
    // ClosureReminderArchitectureTest.
    testImplementation("com.tngtech.archunit:archunit-junit5:1.3.0")
}

// Disable the plain (non-executable) jar task. The Spring Boot plugin otherwise
// produces two artifacts in build/libs/: the runnable bootJar
// (beautica-<version>.jar) and a non-runnable plain jar
// (beautica-<version>-plain.jar). The Dockerfile copies build/libs/*.jar, so a
// second jar makes that glob ambiguous. This is a single-module application with
// no consumer of the plain jar, so disabling it leaves bootJar as the sole
// artifact and keeps the Docker COPY deterministic.
tasks.named<Jar>("jar") {
    enabled = false
}

tasks.withType<Test> {
    // Phase 366: DbBackupRoundTripIT builds the ops/db-backup image and pulls three more, so it is tagged
    // `db-backup-image`, kept out of every default/sharded run, and run alone by its own CI job with
    // `-PdbBackupIt`. The selector drops the same tag from its lists (SelectorRules.SEPARATE_JOB_TAGS).
    useJUnitPlatform {
        if (project.hasProperty("dbBackupIt")) includeTags("db-backup-image") else excludeTags("db-backup-image")
    }
    // Docker Engine 25+ requires minimum API version 1.40.
    // The flag was added for Testcontainers 1.20.x (kept with 1.21.4, not re-tested without it):
    // its shaded docker-java hardcodes VERSION_1_32 in
    // DockerClientProviderStrategy.getDockerClient() unless "api.version" is set in the
    // JVM system properties. That shaded docker-java does NOT read DOCKER_API_VERSION as
    // an environment variable — it only reads it as a JVM system property keyed "api.version".
    // -Dapi.version=1.41 causes createDefaultConfigBuilder() to return a non-UNKNOWN version,
    // which makes DockerClientProviderStrategy skip the unconditional VERSION_1_32 override.
    //
    // -XX:+EnableDynamicAgentLoading  : JVM-supported opt-in for Mockito/Byte Buddy's inline
    //                                   mock maker. Without it, each test run emits a
    //                                   "A Java agent has been loaded dynamically" warning to
    //                                   stderr which is unformatted and pollutes the test log.
    // -Xshare:off                     : disables CDS (class-data sharing). The JDK default
    //                                   archive is built with the boot classpath only, so when
    //                                   test agents alter the classpath the JVM prints
    //                                   "Sharing is only supported for boot loader classes"
    //                                   to stderr. Turning CDS off is cheaper than whitelisting
    //                                   every attached agent and removes the warning entirely.
    jvmArgs(
        "-Dapi.version=1.41",
        "-XX:+EnableDynamicAgentLoading",
        "-Xshare:off"
    )

    // Repo files read by source-guard tests (RailwayConfigTest, GracefulShutdownConfigTest, ci/*,
    // PostgresImagePinConsistencyTest) are not on the test classpath, so without these inputs a change
    // to only one of them leaves `test` UP-TO-DATE / FROM-CACHE and replays a stale green.
    inputs.files("Dockerfile", "gradle/wrapper/gradle-wrapper.properties")
        .withPropertyName("deployConfigFiles")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(
        ".github/workflows", ".github/CODEOWNERS", ".gitattributes",
        "docker/local/docker-compose.yml", "scripts/ci", "scripts/forbid_th_utext_in_email.sh"
    )
        .withPropertyName("repoGuardFiles")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    // PR #105 (2026-08-08): `./gradlew test` was killed mid-run by
    // TestSuiteExecutionException ("Could not complete execution for Gradle Test
    // Executor 1") — a forked test-JVM death, not an assertion failure. No
    // OutOfMemoryError was logged because the OS SIGKILLed the process before the
    // JVM could report one. Cause: with no maxHeapSize and the Gradle default
    // forkEvery = 0, the entire suite (397 test classes / ~949 test methods,
    // dozens of them @SpringBootTest + Testcontainers ITs booting 7+ Postgres
    // containers) ran in a single never-restarted worker JVM, so Spring's
    // ContextCache and Testcontainers state accumulated for the whole run. This
    // was the branch's first-ever full-suite CI run (24 commits, never CI'd), so
    // the suite had simply outgrown an untuned default.
    //
    // maxHeapSize: gives the worker JVM an explicit ceiling so a future overrun
    // produces a real OutOfMemoryError with a stack trace instead of a silent OS
    // SIGKILL. 3g is sized against the ubuntu-latest runner's ~7 GB: the Gradle
    // daemon already claims -Xmx2g (org.gradle.jvmargs in gradle.properties),
    // maxParallelForks is left at its default of 1 (so only one worker JVM is
    // ever alive at a time), and 3g + 2g leaves ~2 GB of headroom for the OS,
    // Docker Engine, and the Testcontainers Postgres containers.
    //
    // forkEvery: restarts the worker JVM periodically to release accumulated
    // ContextCache / Testcontainers state before it can reach the memory
    // pressure that killed PR #105. Gradle counts forkEvery in test CLASSES, not
    // test methods — with 397 test classes on this branch, forkEvery = 100 yields
    // 4 forks (3 restarts) spread across the run. Each restart re-boots whatever
    // Spring contexts the next chunk needs, which is real wall-clock cost, so
    // this intentionally stays well short of restarting every class: 3 restarts
    // buys several chances to release memory across the suite without paying for
    // a cold Spring context boot on every single test class.
    maxHeapSize = "3g"
    // -PtestForkEvery=N overrides for tuning; default unchanged. A CI shard holds ~220 classes (a third
    // of the suite), so 100 gives 3 JVMs per shard: the same restart density (one per ~100 classes)
    // the 397-class sizing above was chosen for. Shards are weight-balanced, so the class COUNT per
    // shard varies, but the heavy classes that actually pressure memory are spread evenly across them.
    forkEvery = (project.findProperty("testForkEvery") as String?)?.toLong() ?: 100

    // Phase 359/360 selective + sharded CI: `-PtestSelection=<file>` restricts the run to the test
    // classes (one FQN per line) the affected-test selector emitted (scripts/ci/select-tests.sh).
    // Each FQN also matches its JUnit @Nested classes (`Outer$Inner`), which Gradle reports as
    // separate classes. Nested classes declared in an abstract base are reported under the BASE
    // (`TEST-Base$Inner.xml`; the concrete subclass gets a 0-test stub): the selector lists those
    // subclass -> base pairs in report-aliases.txt and keeps such a family on one shard so report
    // file names never collide across shards. failOnNoMatchingTests only fires when NOTHING
    // matches, so CI additionally runs scripts/ci/verify-selected-ran.sh. Without the property behaviour is unchanged.
    (project.findProperty("testSelection") as String?)?.let { selectionFile ->
        val selected = file(selectionFile).readLines().map { it.trim() }.filter { it.isNotEmpty() }
        require(selected.isNotEmpty()) { "-PtestSelection=$selectionFile lists no test classes" }
        filter {
            selected.forEach { fqn ->
                includeTestsMatching(fqn)
                includeTestsMatching("$fqn\$*")
            }
            isFailOnNoMatchingTests = true
        }
    }

    val testLogLevel = (project.findProperty("testLogLevel") as String?) ?: "TRACE"
    val testRootLogLevel = (project.findProperty("testRootLogLevel") as String?) ?: "INFO"
    systemProperty("test.log.level", testLogLevel)
    systemProperty("test.root.log.level", testRootLogLevel)
    // Phone-first hardening B17: `./gradlew test --tests '*IdentityErrorCodeContractTest' -Dcontract.update=true`
    // rewrites src/test/resources/contract/identity-error-codes.json from the code table (forwarded to the test JVM).
    System.getProperty("contract.update")?.let { systemProperty("contract.update", it) }

    testLogging {
        // Lifecycle logs come from the SLF4J TestSuiteLoggerListener / TestIntentLoggerExtension,
        // which write through Logback's ConsoleAppender (System.out). We must forward the
        // forked test JVM's standard streams so those SLF4J banners reach the Gradle console —
        // otherwise every test run appears silent. Raw framework noise (Spring Boot banner,
        // Hibernate SQL, HikariCP startup, etc.) is kept quiet via logback-test.xml, not by
        // suppressing stdout here. backend-verify.sh parses PASSED/FAILED/SKIPPED lines to count results.
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
        showExceptions = true
        showCauses = true
        showStackTraces = true
    }
    finalizedBy(tasks.jacocoTestReport)
}

jacoco {
    toolVersion = "0.8.12"
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
}

val coverageVerification = tasks.register<JacocoCoverageVerification>("jacocoCoverageVerification") {
    dependsOn(tasks.jacocoTestReport)
    violationRules {
        rule {
            limit {
                counter = "LINE"
                value   = "COVEREDRATIO"
                minimum = "0.80".toBigDecimal()   // 80% line coverage minimum
            }
        }
        rule {
            limit {
                counter = "BRANCH"
                value   = "COVEREDRATIO"
                minimum = "0.70".toBigDecimal()   // 70% branch coverage minimum
            }
        }
    }
    // Exclude generated code, config classes, and DTOs from coverage measurement.
    // These classes contain no business logic that can meaningfully fail.
    classDirectories.setFrom(
        files(classDirectories.files.map {
            fileTree(it) {
                exclude(
                    "**/config/**",
                    "**/dto/**",
                    "**/entity/**",
                    "**/enums/**",
                    "**/*Application*",
                    "**/BeauticaApplication*"
                )
            }
        })
    )
}

// Regression guard: spring-boot-devtools must stay developmentOnly and never ship
// in the production artifact. A plain JUnit test cannot enforce this — DevTools is
// always present on testRuntimeClasspath (developmentOnly extends runtimeClasspath,
// which tests inherit), so a classpath-presence assertion would be meaningless under
// test. The authoritative signal is the Spring Boot plugin's productionRuntimeClasspath
// configuration (exactly what gets packaged into the bootJar): DevTools MUST be absent
// there. Flipping the scope to implementation/runtimeOnly drops it onto that
// configuration and fails this task.
val verifyNoDevtoolsInProd = tasks.register("verifyNoDevtoolsInProd") {
    group = "verification"
    description = "Fails if spring-boot-devtools leaks onto the production runtime classpath."
    doLast {
        val leaked = configurations.getByName("productionRuntimeClasspath")
            .resolve()
            .filter { it.name.contains("spring-boot-devtools") }
        require(leaked.isEmpty()) {
            "spring-boot-devtools must be declared 'developmentOnly' — it leaked onto " +
                "productionRuntimeClasspath and would ship in the bootJar: " +
                leaked.map { it.name }
        }
    }
}

// Enforce coverage thresholds as part of the standard check lifecycle so CI fails
// automatically when coverage drops below the minimum without needing an explicit task flag.
tasks.check {
    dependsOn(coverageVerification)
    dependsOn(verifyNoDevtoolsInProd)
}
