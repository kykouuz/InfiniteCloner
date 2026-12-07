plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val generatedStubAssetsDir = layout.buildDirectory.dir("generated/stubAssets")

val copyStubTemplateApk by tasks.registering(Copy::class) {
    dependsOn(":stub-template:assembleRelease")
    from(project(":stub-template").layout.buildDirectory.file("outputs/apk/release/stub-template-release-unsigned.apk"))
    into(generatedStubAssetsDir)
    rename { "stub_template.apk" }
}

android {
    namespace = "com.infinitecloner.manager"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.infinitecloner.manager"
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    buildFeatures {
        aidl = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    sourceSets {
        getByName("main") {
            assets.srcDir(generatedStubAssetsDir)
        }
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/BCKEY.DSA",
                "META-INF/BCKEY.SF",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            )
        }
    }
}

tasks.named("preBuild") {
    dependsOn(copyStubTemplateApk)
}

dependencies {
    implementation(project(":core-clone"))
    implementation(project(":core-runtime"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.1.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    testImplementation("junit:junit:4.13.2")
}
