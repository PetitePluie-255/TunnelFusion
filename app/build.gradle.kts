import com.android.build.api.variant.FilterConfiguration.FilterType

plugins {
    id("com.android.application") version "9.4.1"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.0"
}

val goTargetAbis = mapOf(
    "android/arm64" to "arm64-v8a",
    "android/arm" to "armeabi-v7a",
    "android/amd64" to "x86_64",
    "android/386" to "x86",
)
val packagedAbis = providers.gradleProperty("tunnelTargets").get().split(",").map(String::trim).flatMap { target ->
    if (target == "android") goTargetAbis.values.toList()
    else listOf(requireNotNull(goTargetAbis[target]) { "Unsupported Android Go target: $target" })
}.distinct()

android {
    namespace = "dev.tunnelfusion.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.tunnelfusion.app"
        minSdk = 24
        targetSdk = 37
        versionCode = 3
        versionName = "0.3.0"
    }

    splits {
        abi {
            isEnable = true
            reset()
            include(*packagedAbis.toTypedArray())
            isUniversalApk = true
        }
    }

    packaging {
        jniLibs {
            excludes += (goTargetAbis.values - packagedAbis.toSet()).map { "lib/$it/**" }
        }
    }

    val releaseStoreFile = providers.gradleProperty("RELEASE_STORE_FILE")
        .orElse(providers.environmentVariable("RELEASE_STORE_FILE"))
        .orNull

    signingConfigs {
        if (!releaseStoreFile.isNullOrBlank()) {
            create("release") {
                storeFile = if (releaseStoreFile.startsWith("~/")) {
                    File(System.getProperty("user.home"), releaseStoreFile.removePrefix("~/"))
                } else {
                    rootProject.file(releaseStoreFile)
                }
                storePassword = providers.gradleProperty("RELEASE_STORE_PASSWORD")
                    .orElse(providers.environmentVariable("RELEASE_STORE_PASSWORD"))
                    .orNull
                keyAlias = providers.gradleProperty("RELEASE_KEY_ALIAS")
                    .orElse(providers.environmentVariable("RELEASE_KEY_ALIAS"))
                    .orNull
                keyPassword = providers.gradleProperty("RELEASE_KEY_PASSWORD")
                    .orElse(providers.environmentVariable("RELEASE_KEY_PASSWORD"))
                    .orNull
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    buildFeatures { compose = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

androidComponents.onVariants { variant ->
    for (output in variant.outputs) {
        val abi = output.filters.singleOrNull { it.filterType == FilterType.ABI }?.identifier
        if (variant.buildType == "release") {
            output.enabled.set(abi != null)
            if (abi != null) output.outputFileName.set("TunnelFusion-$abi.apk")
        } else {
            output.enabled.set(abi == null)
            if (abi == null) output.outputFileName.set("app-debug.apk")
        }
    }
}

dependencies {
    implementation(project(":android"))
    // Newer Compose artifacts require compileSdk 37.1.
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
}
