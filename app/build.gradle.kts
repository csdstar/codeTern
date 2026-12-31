plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}
// Keep local, migration and disposable device-test installs separate from a public release.
// The namespace stays stable for Room schemas, class names and older drafts.
val oldPreviewId = providers.gradleProperty("previewApplicationId").orNull
val appVariant = providers.gradleProperty("appVariant").orNull ?: when (oldPreviewId) {
    null -> "public"
    "dev.remotegpt.preview" -> "legacy"
    else -> error("Choose -PappVariant=local or -PappVariant=qa instead of a custom previewApplicationId")
}
require(oldPreviewId == null || appVariant == "legacy" && oldPreviewId == "dev.remotegpt.preview") {
    "Do not mix previewApplicationId with another appVariant"
}
val installId = when (appVariant) {
    "public" -> "dev.codetern.app"
    "local" -> "dev.codetern.local"
    "legacy" -> "dev.remotegpt.preview"
    "qa" -> "dev.codetern.qa"
    else -> error("Unknown appVariant. Choose public, local, legacy or qa.")
}

android {
    namespace = "dev.remotegpt.app"
    compileSdk = 36
    defaultConfig {
        applicationId = installId
        resValue("string", "app_name", "CodeTern")
        minSdk = 29
        targetSdk = 36
        versionCode = 67
        versionName = "0.3.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        testProguardFiles("proguard-test-rules.pro")
    }
    testBuildType = providers.gradleProperty("testBuildType").orElse("debug").get()
    if (testBuildType == "release") {
        sourceSets["androidTest"].java.setSrcDirs(listOf("src/releaseTest/java"))
    }
    sourceSets["androidTest"].assets.srcDir("schemas")
    sourceSets["main"].assets.srcDir(rootProject.file("licenses"))
    bundle { language { enableSplit = false } }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    signingConfigs {
        create("release") {
            val path = if (appVariant == "public") System.getenv("RELEASE_KEYSTORE") else null
            if (path != null) {
                storeFile = file(path)
                storePassword = System.getenv("RELEASE_STORE_PASSWORD")
                keyAlias = System.getenv("RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (providers.gradleProperty("testBuildType").orNull == "release") {
                proguardFile("proguard-release-tested.pro")
            }
            // Private builds use release optimizations and omit the exported design gallery.
            // Signing with a development certificate is opt-in and never a public fallback.
            if (appVariant != "public") signingConfig = signingConfigs.getByName("debug")
            else if (System.getenv("RELEASE_KEYSTORE") != null) signingConfig = signingConfigs.getByName("release")
        }
    }
    packaging { resources.excludes += setOf("META-INF/DEPENDENCIES", "META-INF/INDEX.LIST", "META-INF/versions/9/OSGI-INF/MANIFEST.MF") }
}
// Instrumentation can clear the target app data. Require the isolated QA identity for it.
tasks.configureEach {
    if (appVariant != "qa" && (name.startsWith("connected") || name.startsWith("install")) && name.endsWith("AndroidTest")) {
        doFirst { error("Device tests require the disposable -PappVariant=qa application ID") }
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
ksp { arg("room.schemaLocation", "$projectDir/schemas") }
dependencies {
    implementation(project(":codex-client"))
    implementation(project(":terminal"))
    val composeBom = platform(libs.compose.bom)
    implementation(composeBom)
    androidTestImplementation(composeBom)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.appcompat)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.markdown.renderer.m3)
    implementation(libs.jlatexmath.android)
    implementation(libs.coil.compose)
    implementation(libs.haze)
    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}
