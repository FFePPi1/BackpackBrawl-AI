plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "ru.backpackbrawl.ai"
    compileSdk = 35
    defaultConfig {
        applicationId = "ru.backpackbrawl.ai"
        minSdk = 26
        targetSdk = 35
        val buildNumber = providers.gradleProperty("BUILD_NUMBER").orElse("1").get().toInt()
        versionCode = buildNumber
        versionName = "0.1.$buildNumber"
    }
    buildTypes { release { isMinifyEnabled = false } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies { testImplementation("junit:junit:4.13.2") }
