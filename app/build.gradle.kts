plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "org.openlamp.local"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    buildFeatures {
        compose = true
    }

    defaultConfig {
        applicationId = "org.openlamp.local"
        minSdk = 26
        targetSdk = 36
        versionCode = 4
        versionName = "0.3.0"
    }

    signingConfigs {
        getByName("debug") {
            // Reuse the original app's key so updates preserve its controller ID.
            storeFile = rootProject.file(".keys/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("release") {
            // Local-use release: the existing key permits updating the installed app.
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}

kotlin {
    // Select the compiler JDK explicitly instead of inheriting Android Studio's JBR.
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

abstract class PrepareLicenseAssets : DefaultTask() {
    @get:InputFiles
    abstract val licenseFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun prepare() {
        val destination = outputDirectory.get().asFile
        destination.mkdirs()
        licenseFiles.files.forEach { it.copyTo(destination.resolve(it.name), overwrite = true) }
    }
}

val prepareLicenseAssets by tasks.registering(PrepareLicenseAssets::class) {
    licenseFiles.from(rootProject.file("LICENSE"), rootProject.file("NOTICE.md"), rootProject.file("UPSTREAM-LICENSE"), rootProject.file("LICENSE-APACHE-2.0"))
    outputDirectory.set(layout.buildDirectory.dir("license-assets"))
}

val createDebugKeystore by tasks.registering(Exec::class) {
    val keystore = rootProject.file(".keys/debug.keystore")
    onlyIf { !keystore.exists() }
    doFirst { keystore.parentFile.mkdirs() }
    commandLine(
        "${System.getProperty("java.home")}/bin/keytool", "-genkeypair",
        "-keystore", keystore.absolutePath, "-storepass", "android", "-keypass", "android",
        "-alias", "androiddebugkey", "-dname", "CN=OpenLamp Local Debug", "-keyalg", "RSA",
        "-keysize", "2048", "-validity", "3650",
    )
}

val requireReleaseKeystore by tasks.registering {
    doLast {
        val keystore = rootProject.file(".keys/debug.keystore")
        if (!keystore.isFile) {
            throw GradleException(
                "Release 签名密钥缺失：${keystore.absolutePath}。请从备份恢复已发布版本的密钥；" +
                    "Release 不会生成替代密钥，否则无法覆盖安装并保留灯具配对。",
            )
        }
    }
}

createDebugKeystore.configure {
    mustRunAfter(requireReleaseKeystore)
}

androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(prepareLicenseAssets, PrepareLicenseAssets::outputDirectory)
}

tasks.matching { it.name == "validateSigningDebug" }.configureEach {
    dependsOn(createDebugKeystore)
}

tasks.matching { it.name == "validateSigningRelease" }.configureEach {
    dependsOn(requireReleaseKeystore)
}

dependencies {
    implementation("com.google.android.material:material:1.13.0")
    // The compiler needs the runtime; release R8 removes unused Compose code.
    implementation("androidx.compose.runtime:runtime:1.9.5")
    debugImplementation("androidx.compose.ui:ui:1.9.5")
    debugImplementation("androidx.compose.foundation:foundation-layout:1.9.5")
    debugImplementation("androidx.compose.ui:ui-tooling-preview:1.9.5")
    debugImplementation("androidx.compose.ui:ui-tooling:1.9.5")
    testImplementation("junit:junit:4.13.2")
}
