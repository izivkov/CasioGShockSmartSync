import org.jetbrains.dokka.gradle.DokkaExtension
import java.time.Duration

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.dokka") version "2.2.0"
    id("org.jlleitschuh.gradle.ktlint") version "12.1.2"
}

ktlint {
    android.set(true)
    ignoreFailures.set(true)
    enableExperimentalRules.set(true)
    disabledRules.set(
        setOf(
            "standard:discouraged-comment-location",
            "standard:no-consecutive-comments",
            "standard:max-line-length",
            "standard:filename",
        ),
    )
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

android {
    namespace = "org.avmedia.gshockapi.api"
    compileSdk = 36

    defaultConfig {
        minSdk = 23

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    lint {
        targetSdk = 36
    }
    testOptions {
        targetSdk = 36
        unitTests.all {
            // A failing test prints its assertion message in the CI log (the reports are not uploaded).
            it.testLogging {
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                events("failed")
            }
            // A hang fails fast instead of holding the build: each test has a limit (TestWatchdog names the test
            // and ends it), the whole task 20 minutes.
            it.useJUnitPlatform()
            it.systemProperty(
                "gshockapi.test.timeoutSeconds",
                providers.gradleProperty("gshockapi.test.timeoutSeconds").getOrElse("180"),
            )
            it.timeout.set(Duration.ofMinutes(20))
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    testImplementation(libs.junit)
    testImplementation(libs.junit.platform.launcher)
    testRuntimeOnly(libs.junit.vintage.engine)
    testImplementation(libs.kotlinx.coroutines.test)
    // The real org.json in host tests: the per-link alarms, reminders and outbound messages parse JSON.
    testImplementation("org.json:json:20231013")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)

    // Nordicsemi ble
    implementation(libs.client)
    implementation(libs.ble)

    implementation(libs.timber)
    implementation(libs.gson)
}

extensions.configure<DokkaExtension> {
    dokkaPublications.configureEach {
        outputDirectory.set(file("$rootDir/docs"))
    }

    dokkaSourceSets.configureEach {
        if (name != "release") {
            suppress.set(true)
        } else {
            includes.from("module.md")

            perPackageOption {
                matchingRegex.set(".*ble")
                suppress.set(true)
            }
            perPackageOption {
                matchingRegex.set(".*casio")
                suppress.set(true)
            }
            perPackageOption {
                matchingRegex.set(".*utils")
                suppress.set(true)
            }
        }
    }
}

tasks.withType<org.jetbrains.dokka.gradle.tasks.DokkaGenerateTask>().configureEach {
    val markdownDocs = fileTree(file("$rootDir/docs")) {
        include("*.md", "*.svg")
    }.files.map { it.name to it.readText() }

    doLast {
        markdownDocs.forEach { (name, content) ->
            file("$rootDir/docs/$name").writeText(content)
        }
        file("$rootDir/docs/.nojekyll").writeText("")
    }
}
