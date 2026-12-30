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
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

android {
    namespace = "org.avmedia.gshockapi.api"
    compileSdk = 37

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
        targetSdk = 37
        abortOnError = false
    }
    testOptions {
        targetSdk = 37
        unitTests.all {
            // A hang fails the build instead of holding it: the whole unit test task gets 20 minutes.
            it.timeout.set(Duration.ofMinutes(20))
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    testImplementation(libs.junit)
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
