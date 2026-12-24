plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.turmaps.navigator"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.turmaps.navigator"
        minSdk = 23
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**", "org.osmdroid.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    implementation(libs.osmdroid.android)
    testImplementation(libs.junit)
    // Реальная реализация XmlPullParser для unit-тестов (android.jar — заглушки).
    testImplementation(libs.kxml2)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}
