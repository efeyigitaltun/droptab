import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)

    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val releaseSigningInputs = mapOf(
    "storeFile" to (providers.gradleProperty("DROPTAB_RELEASE_STORE_FILE").orNull
        ?: providers.environmentVariable("DROPTAB_RELEASE_STORE_FILE").orNull),
    "storePassword" to (providers.gradleProperty("DROPTAB_RELEASE_STORE_PASSWORD").orNull
        ?: providers.environmentVariable("DROPTAB_RELEASE_STORE_PASSWORD").orNull),
    "keyAlias" to (providers.gradleProperty("DROPTAB_RELEASE_KEY_ALIAS").orNull
        ?: providers.environmentVariable("DROPTAB_RELEASE_KEY_ALIAS").orNull),
    "keyPassword" to (providers.gradleProperty("DROPTAB_RELEASE_KEY_PASSWORD").orNull
        ?: providers.environmentVariable("DROPTAB_RELEASE_KEY_PASSWORD").orNull),
)
val hasReleaseSigning = releaseSigningInputs.values.all { it != null }
val hasPartialReleaseSigning = releaseSigningInputs.values.any { it != null }
require(!hasPartialReleaseSigning || hasReleaseSigning) {
    "Set all DROPTAB_RELEASE_STORE_FILE, DROPTAB_RELEASE_STORE_PASSWORD, " +
        "DROPTAB_RELEASE_KEY_ALIAS, and DROPTAB_RELEASE_KEY_PASSWORD values to sign release bundles."
}
if (!hasReleaseSigning) {
    logger.warn("Release bundle is unsigned. Configure DROPTAB_RELEASE_* signing inputs for Play upload.")
}

android {
    namespace = "com.droptab.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.droptab.app"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseSigningInputs.getValue("storeFile")!!)
                storePassword = releaseSigningInputs.getValue("storePassword")
                keyAlias = releaseSigningInputs.getValue("keyAlias")
                keyPassword = releaseSigningInputs.getValue("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            isDebuggable = true
        }
        release {
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/INDEX.LIST",
                "META-INF/io.netty.versions.properties",
                "META-INF/DEPENDENCIES",
                "META-INF/DEPENDENCIES.txt",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
            )
        }
    }

    testOptions {
        unitTests.all {
            it.useJUnitPlatform()
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
        implementation(libs.androidx.fragment.ktx)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.websockets)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)

    implementation(libs.androidx.datastore.preferences)
    implementation(libs.zxing.core)
        implementation(libs.play.billing.ktx)

    testImplementation(libs.junit4)
    testImplementation(libs.junit.jupiter.api)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.websockets)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testRuntimeOnly(libs.junit.vintage.engine)
    testRuntimeOnly(libs.junit.platform.launcher)
}
