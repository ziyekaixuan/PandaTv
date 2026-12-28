import groovy.json.JsonSlurper
import java.util.Properties
import javax.inject.Inject

plugins {
    id("com.android.application")
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}
val versionConfig = JsonSlurper().parseText(rootProject.file("../versions.json").readText()) as Map<*, *>
val tvVersion = versionConfig["tv"] as Map<*, *>

abstract class CopyBundledAssets : DefaultTask() {
    @get:Inject
    abstract val fileSystemOperations: FileSystemOperations

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val documents: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceRules: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val drpyRules: RegularFileProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val scriptRuntime: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun copy() {
        fileSystemOperations.sync {
            from(documents) { into("legal") }
            from(sourceRules)
            from(drpyRules)
            from(scriptRuntime) { into("tvbox-js") }
            into(outputDirectory)
        }
    }
}

val bundledAssets = tasks.register<CopyBundledAssets>("copyBundledAssets") {
    sourceRules.set(rootProject.file("../resources/play-sources.json"))
    drpyRules.set(rootProject.file("../resources/drpy/official-routes.json"))
    scriptRuntime.set(rootProject.file("../dist-tvbox"))
    documents.from(rootProject.files(
        "../LICENSE",
        "../THIRD_PARTY_NOTICES.md",
        "../resources/third-party-sources.txt",
        "../resources/licenses/tv-native.txt",
        "../resources/licenses/Apache-2.0.txt",
        "../resources/licenses/MPL-2.0.txt",
        "../resources/licenses/OkHttp-Public-Suffix-NOTICE.txt",
        "../resources/licenses/jsoup-MIT.txt",
        "../resources/licenses/SLF4J-MIT.txt",
    ))
}

androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(bundledAssets, CopyBundledAssets::outputDirectory)
}

android {
    namespace = "app.panda.tv"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "app.panda.tv"
        minSdk = 21
        targetSdk = 34
        versionCode = (tvVersion["versionCode"] as Number).toInt()
        versionName = tvVersion["version"] as String
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    androidResources {
        localeFilters += listOf("zh", "zh-rCN")
        // Keep generated _scope_package dependency license folders in the APK.
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~"
        noCompress += "ttf"
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    signingConfigs {
        create("release") {
            val store = keystoreProps.getProperty("storeFile")
            if (!store.isNullOrBlank()) {
                storeFile = rootProject.file(store)
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
            enableV1Signing = true
            enableV2Signing = true
        }
    }

    buildTypes {
        if (providers.gradleProperty("pandaQa").isPresent) {
            getByName("debug") { applicationIdSuffix = ".qa" }
        }
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    lint {
        checkReleaseBuilds = true
        abortOnError = true
        error.add("NewApi")
        fatal.add("NewApi")
        disable.add("MissingTvBanner")
        disable.add("VectorRaster")
    }

    packaging {
        resources {
            excludes += setOf(
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
                "META-INF/*.version",
                "META-INF/androidx.*.version",
                "META-INF/kotlin-project-structure-metadata.json",
                "META-INF/com/android/build/gradle/**",
                "META-INF/version-control-info.textproto",
            )
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

configurations.all {
    resolutionStrategy {
        force(
            "androidx.core:core:1.13.1",
            "androidx.annotation:annotation:1.8.1",
            "androidx.collection:collection:1.4.2",
            "androidx.recyclerview:recyclerview:1.3.2",
        )
    }
}

dependencies {
    implementation("androidx.core:core:1.13.1")
    implementation("androidx.graphics:graphics-path:1.0.1")
    implementation("com.github.ctiao:dfm:0.9.25")
    implementation("androidx.media3:media3-exoplayer:1.8.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.8.1")
    implementation("androidx.leanback:leanback-grid:1.0.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("org.jsoup:jsoup:1.18.3")
    implementation("com.google.zxing:core:3.5.3")
    implementation("org.slf4j:slf4j-api:1.7.36")
    implementation("org.brotli:dec:0.1.2")
    testImplementation("junit:junit:4.13.2")
}
