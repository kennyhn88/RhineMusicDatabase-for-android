import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

abstract class SyncRhineAssetsTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun sync() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        for (file in sourceFiles.files) {
            if (file.isFile) {
                file.copyTo(File(out, file.name), overwrite = true)
            }
        }
    }
}

val repoRoot = rootProject.projectDir.parentFile
val sharedResourcesDir = File(repoRoot, "output/android-resources")

val syncRhineAssets = tasks.register<SyncRhineAssetsTask>("syncRhineAssets") {
    sourceFiles.from(
        fileTree(sharedResourcesDir) {
            include(
                "archive-cassette.bin",
                "archive-cassette-indices.bin",
                "archive-cassette.json",
                "archive-baked-surface.bin",
                "archive-baked-light.bin",
                "archive-baked-normal.bin",
                "slots.json",
                "boot-lettering-art.json",
                "RhineMiSans-light.otf",
                "RhineMiSans-regular.otf",
                "RhineMiSans-demibold.otf",
                "RhineMiSans-bold.otf",
            )
        },
    )
    outputDir.set(layout.buildDirectory.dir("generated/rhineAssets"))
    doFirst {
        require(sharedResourcesDir.exists()) {
            "Missing shared resources at ${sharedResourcesDir.absolutePath}."
        }
    }
}

android {
    namespace = "rhine.music.database.kotlin"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.rmdkotlin.app"
        minSdk = 28
        targetSdk = 36
        versionCode = 114
        versionName = "V1.1.4"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    val ksFile = File(repoRoot, "RMDKOTLIN-release.key")
    val ksPassFile = File(repoRoot, "RMDKOTLIN-release.key.password.key")
    signingConfigs {
        if (ksFile.exists() && ksPassFile.exists()) {
            create("rmdKotlinRelease") {
                val pass = ksPassFile.readText(Charsets.UTF_8).trim()
                storeFile = ksFile
                storeType = "PKCS12"
                storePassword = pass
                keyAlias = "rmdkotlin-release"
                keyPassword = pass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfigs.findByName("rmdKotlinRelease")?.let {
                signingConfig = it
            }
        }
        debug {
            signingConfigs.findByName("rmdKotlinRelease")?.let {
                signingConfig = it
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        noCompress += listOf("bin", "otf", "wav")
    }
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(
            syncRhineAssets,
            SyncRhineAssetsTask::outputDir,
        )
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-compose:1.10.1")

    val composeBom = platform("androidx.compose:compose-bom:2025.02.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")

    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.5.1")
    implementation("androidx.media3:media3-session:1.5.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")
    implementation("com.google.zxing:core:3.5.3")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
