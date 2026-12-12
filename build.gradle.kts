import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinJvm
import com.vanniktech.maven.publish.SourcesJar
import io.gitlab.arturbosch.detekt.Detekt
import kotlinx.kover.gradle.plugin.dsl.CoverageUnit
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.dokka)
    alias(libs.plugins.kover)
    alias(libs.plugins.binary.compatibility.validator)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.detekt)
    alias(libs.plugins.maven.publish)
}

// ---------------------------------------------------------------------------
// Compilation — Java 11 bytecode, built on the JDK 21 toolchain
// ---------------------------------------------------------------------------

kotlin {
    // Every public declaration must be explicitly `public` and fully typed.
    explicitApi()

    jvmToolchain(21)

    // Pins the Kotlin language and API version instead of letting them follow the compiler. A
    // library compiled for Kotlin X can be used from Kotlin X-1 onward, so this sets consumers'
    // minimum Kotlin version (currently 2.2), and a compiler upgrade alone no longer raises it.
    // 2.3 is the lowest version the current compiler accepts without a deprecation warning,
    // which allWarningsAsErrors would turn into a failure. When a compiler upgrade deprecates
    // it, raise it then, as a deliberate change for consumers.
    coreLibrariesVersion = "2.3.0"

    compilerOptions {
        jvmTarget = JvmTarget.JVM_11
        // Compile against the Java 11 API, not just to Java 11 bytecode: without this
        // a newer JDK's methods would link fine here and fail on a consumer's Java 11.
        freeCompilerArgs.add("-Xjdk-release=11")
        languageVersion = KotlinVersion.KOTLIN_2_3
        apiVersion = KotlinVersion.KOTLIN_2_3
        allWarningsAsErrors = true
    }
}

// The Java tasks must agree with Kotlin's jvmTarget, or the Kotlin plugin rejects the
// mismatch — even in a repository with no Java sources.
java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 11
}

tasks.jar {
    manifest {
        attributes("Automatic-Module-Name" to "io.github.silicontaiga.percentage")
    }
}

// Apache-2.0 section 4(a) asks that a copy of the license travel with the Work, not
// just a pointer to it, so every published jar — main, sources and javadoc — carries
// one at META-INF/LICENSE. It is also what a consumer shading this library reads to
// assemble their own attribution bundle.
tasks.withType<org.gradle.jvm.tasks.Jar>().configureEach {
    metaInf {
        from(rootProject.file("LICENSE"))
    }
}

// ---------------------------------------------------------------------------
// Dependencies — the library has no third-party runtime dependencies, by design
// ---------------------------------------------------------------------------

dependencies {
    testImplementation(libs.kotest.runner.junit5)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotest.property)
}

// ---------------------------------------------------------------------------
// Testing — Kotest on the JUnit Platform
// ---------------------------------------------------------------------------

testing {
    suites {
        // The API's negative space — spellings that must not compile — proven by running a
        // real kotlinc over snippets. It is a separate suite because kctfork needs a Java 17+
        // runtime, and because what it proves is a property of the compiler and the API
        // signatures, not of the JVM it runs on: running it once, on the toolchain JDK, is
        // enough. Its bytecode still targets 11, like everything else here.
        register<JvmTestSuite>("compilationTest") {
            dependencies {
                implementation(project())
                implementation(libs.kotest.runner.junit5)
                implementation(libs.kotest.assertions.core)
                implementation(libs.kotlin.compile.testing)
                implementation(libs.kotlin.compiler.embeddable)
            }
        }
    }
}

// Gradle picks dependency variants by the JVM a classpath will run on, and assumes that is
// the bytecode target (11). kctfork is published for Java 17+ runtimes only, so it would not
// resolve. The compilation tests always run on the toolchain JDK, so their classpaths say
// exactly that. Only variant selection changes; the bytecode target stays 11.
listOf("compilationTestCompileClasspath", "compilationTestRuntimeClasspath").forEach { name ->
    configurations.named(name) {
        attributes.attributeProvider(
            TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE,
            java.toolchain.languageVersion.map { it.asInt() },
        )
    }
}

val javaToolchains = extensions.getByType<JavaToolchainService>()

// CI passes -PtestJavaVersion=11|17|25 so the Java 11 bytecode floor is proven on every
// supported JVM rather than assumed; locally the toolchain JDK runs the tests. Only the
// `test` suite moves: the compilation tests always run on the toolchain JDK.
val testJavaVersion: Provider<String> = providers.gradleProperty("testJavaVersion")

tasks.test {
    if (testJavaVersion.isPresent) {
        javaLauncher =
            javaToolchains.launcherFor {
                languageVersion = JavaLanguageVersion.of(testJavaVersion.get())
            }
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("failed", "skipped")
        exceptionFormat = TestExceptionFormat.FULL
    }
}

// ---------------------------------------------------------------------------
// Coverage — 100% line and branch, build-breaking
// ---------------------------------------------------------------------------

kover {
    currentProject {
        // The compilation tests compile snippets but never execute library code, so they
        // contribute nothing to coverage; the `test` suite alone must reach 100%.
        instrumentation {
            disabledForTestTasks.add("compilationTest")
        }
        sources {
            excludedSourceSets.add("compilationTest")
        }
    }
    reports {
        total {
            xml { onCheck = true } // consumed by the Codecov upload in ci.yml
            html { onCheck = false }
        }
        verify {
            rule("Line coverage must be 100%") {
                bound {
                    minValue = 100
                    coverageUnits = CoverageUnit.LINE
                }
            }
            rule("Branch coverage must be 100%") {
                bound {
                    minValue = 100
                    coverageUnits = CoverageUnit.BRANCH
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Public ABI — the committed dump is the arbiter of SemVer MAJOR
// ---------------------------------------------------------------------------

apiValidation {
    // Nothing is excluded: everything public is intentional under explicit API mode.
}

// ---------------------------------------------------------------------------
// Code quality
// ---------------------------------------------------------------------------

ktlint {
    version = libs.versions.ktlint.asProvider()
    filter {
        exclude { it.file.path.contains("${File.separator}build${File.separator}") }
    }
}

detekt {
    buildUponDefaultConfig = true
    // detekt's default sources are only src/{main,test}/{java,kotlin}.
    source.from("src/compilationTest/kotlin")
    config.setFrom(files("$rootDir/detekt.yml"))
    // detekt-formatting is deliberately absent: ktlint owns formatting.
}

tasks.withType<Detekt>().configureEach {
    jvmTarget = JvmTarget.JVM_11.target
    reports {
        html.required = true
        xml.required = true
        sarif.required = false
        txt.required = false
        md.required = false
    }
}

// `./gradlew check` locally must equal CI: tests, compilation tests, coverage gate, ABI,
// ktlint, detekt. Gradle wires only the default `test` suite into `check` by itself.
tasks.check {
    dependsOn(tasks.koverVerify)
    dependsOn(testing.suites.named("compilationTest"))
}

// ---------------------------------------------------------------------------
// Documentation
// ---------------------------------------------------------------------------

dokka {
    moduleName = "kotlin-percentage"
    dokkaSourceSets.configureEach {
        jdkVersion = 11
        sourceLink {
            localDirectory = file("src/main/kotlin")
            remoteUrl("https://github.com/silicontaiga/kotlin-percentage/blob/main/src/main/kotlin")
            remoteLineSuffix = "#L"
        }
    }
}

// ---------------------------------------------------------------------------
// Publishing — Central Portal, released automatically after validation
// ---------------------------------------------------------------------------

mavenPublishing {
    publishToMavenCentral(automaticRelease = true)
    signAllPublications()
    configure(
        KotlinJvm(
            javadocJar = JavadocJar.Dokka("dokkaGeneratePublicationHtml"),
            sourcesJar = SourcesJar.Sources(),
        ),
    )
}
