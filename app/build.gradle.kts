import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Locale

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.kspPlugin)
}

// Short commit id, shown in the app so that builds can be told apart.
val gitHash: String = providers.exec {
    commandLine("git", "rev-parse", "--short=7", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText.map { it.trim() }.getOrElse("").ifEmpty { "dev" }

// The part that repackages apps to run without root embeds LSPatch (GPL-3.0). It is built only
// with -Pnonroot, so a normal build carries none of it.
val nonRoot = providers.gradleProperty("nonroot").isPresent

android {
    if (nonRoot) {
        sourceSets["main"].java.srcDir("src/nonroot/java")
        sourceSets["main"].assets.srcDir("src/nonroot/assets")
    }
    // Tells the framework which library has a native_init. Kept out of src/main/resources, where
    // YukiHook allows only the files it generates itself.
    sourceSets["main"].resources.srcDir("src/xposednative")
    namespace = "app.flexdroid"
    //noinspection GradleDependency
    compileSdk = 37

    defaultConfig {
        applicationId = "app.flexdroid"
        minSdk = 28
        //noinspection OldTargetApi
        targetSdk = 34
        versionCode = 82
        versionName = "0.52.1 ($gitHash)"
        // libflexnative.so: forces the return value of functions of an app's native libraries.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }

    externalNativeBuild {
        cmake { path = file("src/main/cpp/CMakeLists.txt") }
    }

    packaging {
        resources {
            excludes += "META-INF/*.kotlin_module"
            excludes += "META-INF/AL2.0"
            excludes += "META-INF/LGPL2.1"
            excludes += "META-INF/LICENSE*"
            excludes += "META-INF/NOTICE*"
        }
    }

    // A fixed test key kept in the repository, so that every build can be installed
    // over the previous one. It is the usual Android debug key, not a secret.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs["debug"]
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }
}

androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            output.outputFileName.set(output.versionName.map { "FlexDroid-$it-${variant.name}.apk" })
        }

        // YukiHookAPI's KSP generates META-INF/xposed/*, so the java resource
        // merge task must run after it or the entrypoint is missing.
        val cap = variant.name.replaceFirstChar { c ->
            if (c.isLowerCase()) c.titlecase(Locale.getDefault()) else c.toString()
        }
        val kspTask = "ksp${cap}Kotlin"
        tasks.matching { it.name == "merge${cap}JavaResource" }.configureEach {
            dependsOn(kspTask)
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // LSPatch's patcher (GPL-3.0), fetched by the build into app/libs; see .github/workflows/build.yml.
    if (nonRoot) implementation(fileTree("libs") { include("*.jar") })
    compileOnly(libs.libxposed.api)
    implementation(platform(libs.yukihook.bom))
    implementation(libs.yukihook.core)
    implementation(libs.yukihook.runtime.libxposed)
    implementation(libs.yukihook.extension.kavaref)
    implementation(libs.kavaref.core)
    implementation(libs.kavaref.extension)
    ksp(libs.yukihook.compiler)

    implementation(libs.dexlib2)
    implementation(libs.beanshell)

    implementation(libs.androidx.activity)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.recyclerview)
    implementation(libs.material)
    implementation("com.github.QWEA0:liquidglass:v2.0.11")
}
