import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Single source of truth for the version; release.sh bumps it.
// Both live in version.properties so F-Droid can read them without running Gradle.
val versionProps = Properties().apply { rootProject.file("version.properties").inputStream().use { load(it) } }
val appVersion: String = versionProps.getProperty("VERSION_NAME")
val appVersionCode: Int = versionProps.getProperty("VERSION_CODE")?.toInt()
    ?: appVersion.split(".").map { it.toInt() }.let { (a, b, c) -> a * 10000 + b * 100 + c }

android {
    namespace = "dev.squall"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.unpiloted0852.squall"
        minSdk = 29
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersion
        buildConfigField("String", "UPDATE_REPO", "\"Unpiloted0852/Squall\"")
        buildConfigField("String", "DONATE_URL", "\"https://ko-fi.com/unpiloted0852\"")
    }

    // github: the free build on GitHub Releases, which updates itself from there.
    // fdroid: no self-updater and no install permission; F-Droid handles updates.
    // play: the paid Google Play build. Play handles updates, Android Auto trusts it without setup,
    // it links to no outside payment page, and its widget place search uses the phone's own geocoder
    // (Open-Meteo's free API is for non-commercial use only). Its own application ID lets it sit
    // beside the GitHub build on the same phone.
    flavorDimensions += "store"
    productFlavors {
        create("github") {
            dimension = "store"
            isDefault = true
            buildConfigField("boolean", "UPDATES_ENABLED", "true")
            buildConfigField("boolean", "PLAY", "false")
        }
        create("fdroid") {
            dimension = "store"
            buildConfigField("boolean", "UPDATES_ENABLED", "false")
            buildConfigField("boolean", "PLAY", "false")
        }
        create("play") {
            dimension = "store"
            applicationIdSuffix = ".play"
            buildConfigField("boolean", "UPDATES_ENABLED", "false")
            buildConfigField("boolean", "PLAY", "true")
            buildConfigField("String", "DONATE_URL", "\"\"")
        }
    }

    // The Open-Meteo widget place search is shared by the two free builds only.
    sourceSets {
        getByName("github").java.srcDir("src/openmeteo/java")
        getByName("fdroid").java.srcDir("src/openmeteo/java")
    }

    // Release key lives outside the repo (see ~/.gradle/gradle.properties). Every release must be
    // signed with the same key or Android refuses to install it as an update.
    signingConfigs {
        create("release") {
            val storeFilePath = providers.gradleProperty("SQUALL_STORE_FILE").orNull
            if (storeFilePath != null) {
                storeFile = file(storeFilePath)
                storePassword = providers.gradleProperty("SQUALL_STORE_PASSWORD").get()
                keyAlias = providers.gradleProperty("SQUALL_KEY_ALIAS").get()
                keyPassword = providers.gradleProperty("SQUALL_KEY_PASSWORD").get()
            }
        }
    }

    buildTypes {
        // Debug builds install beside the real app and never self-update.
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            buildConfigField("boolean", "UPDATES_ENABLED", "false")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (providers.gradleProperty("SQUALL_STORE_FILE").isPresent) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        noCompress += listOf("bin")
    }

    // BouncyCastle data files for post-quantum ciphers the adb client never uses, and Conscrypt for
    // x86 (emulators); phones are ARM.
    packaging {
        resources.excludes += listOf("org/bouncycastle/pqc/**", "org/bouncycastle/x509/**")
        jniLibs.excludes += listOf("lib/x86/libconscrypt_jni.so", "lib/x86_64/libconscrypt_jni.so")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation(platform("androidx.compose:compose-bom:2025.11.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.car.app:app:1.7.0")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.apache.commons:commons-compress:1.27.1")
    // GitHub build only: a built-in adb client (wireless debugging) so Squall can install its own
    // updates in a way Android Auto accepts on real cars. F-Droid builds don't include it.
    "githubImplementation"("com.github.MuntashirAkon:libadb-android:3.1.1")
    "githubImplementation"("org.conscrypt:conscrypt-android:2.5.3")
    "githubImplementation"("org.bouncycastle:bcpkix-jdk15to18:1.81")

    testImplementation("junit:junit:4.13.2")

    testImplementation("org.json:json:20240303")
}

tasks.withType<Test>().configureEach {
    System.getProperty("squall.live")?.let { systemProperty("squall.live", it) }
}
