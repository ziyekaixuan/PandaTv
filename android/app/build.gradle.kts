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
val androidVersion = versionConfig["android"] as Map<*, *>

val syncMobileWeb = tasks.register<Exec>("syncMobileWeb") {
    workingDir(rootProject.projectDir.parentFile)
    commandLine("node", "scripts/mobile-bundle.mjs", "sync", "android")
}
tasks.named("preBuild") { dependsOn(syncMobileWeb) }

abstract class CopyTvBoxRuntime : DefaultTask() {
    @get:Inject abstract val fileSystemOperations: FileSystemOperations
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val sources: ConfigurableFileCollection
    @get:Internal abstract val sourceRoot: DirectoryProperty
    @get:Input abstract val patterns: ListProperty<String>
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction fun copy() {
        fileSystemOperations.sync {
            from(sourceRoot) { include(patterns.get()) }
            into(outputDirectory)
        }
    }
}

val tvBoxRuntime = tasks.register<CopyTvBoxRuntime>("copyTvBoxRuntime") {
    val runtimeRoot = rootProject.file("../tv/app/src/main/java")
    val runtimeFiles = (JsonSlurper().parse(rootProject.file("tvbox-runtime-sources.json")) as List<*>).map { it as String }
    sourceRoot.set(runtimeRoot)
    patterns.set(runtimeFiles)
    sources.from(fileTree(runtimeRoot) { include(runtimeFiles) })
    outputDirectory.set(layout.buildDirectory.dir("generated/tvbox-runtime"))
}

val tvCertificates = tasks.register<CopyTvBoxRuntime>("copyTvCertificates") {
    val assets = rootProject.file("../tv/app/src/main/assets")
    sourceRoot.set(assets)
    sources.from(assets.resolve("cacerts.pem"))
    patterns.set(listOf("cacerts.pem"))
    outputDirectory.set(layout.buildDirectory.dir("generated/tv-certificates"))
}

androidComponents.onVariants { variant ->
    variant.sources.java?.addGeneratedSourceDirectory(tvBoxRuntime, CopyTvBoxRuntime::outputDirectory)
    variant.sources.kotlin?.addGeneratedSourceDirectory(tvBoxRuntime, CopyTvBoxRuntime::outputDirectory)
    variant.sources.assets?.addGeneratedSourceDirectory(tvCertificates, CopyTvBoxRuntime::outputDirectory)
}

android {
    namespace = "app.panda.mobile"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "io.github.ziyekaixuan.pandatv"
        minSdk = 24
        targetSdk = 34
        versionCode = (androidVersion["versionCode"] as Number).toInt()
        versionName = androidVersion["version"] as String
    }

    androidResources {
        localeFilters += listOf("zh", "zh-rCN")
        // Runtime dependency licenses include generated folders named _scope_package.
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~"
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
        disable.add("SetJavaScriptEnabled")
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
        )
    }
}

dependencies {
    implementation("androidx.core:core:1.13.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jsoup:jsoup:1.18.3")
    implementation("org.slf4j:slf4j-api:1.7.36")
    implementation("org.brotli:dec:0.1.2")
    testImplementation("junit:junit:4.13.2")
}
