import org.gradle.process.ExecOperations
import javax.inject.Inject

plugins {
    id("com.android.library") version "9.4.1"
}

android {
    namespace = "dev.tunnelfusion"
    compileSdk = 37
    ndkVersion = "29.0.14206865"

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

abstract class BindCore : DefaultTask() {
    @get:Inject
    abstract val operations: ExecOperations

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Internal
    abstract val coreDirectory: DirectoryProperty

    @get:Internal
    abstract val sdkDirectory: DirectoryProperty

    @get:Internal
    abstract val ndkDirectory: DirectoryProperty

    @get:Input
    abstract val goVersion: Property<String>

    @get:Input
    abstract val ndkVersion: Property<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val script: RegularFileProperty

    @get:Input
    abstract val targets: Property<String>

    @get:OutputDirectory
    abstract val jni: DirectoryProperty

    @get:OutputFile
    abstract val classes: RegularFileProperty

    @TaskAction
    fun bind() {
        operations.exec {
            workingDir(coreDirectory.get().asFile)
            commandLine(
                "bash", script.get().asFile, jni.get().asFile.parentFile,
                sdkDirectory.get().asFile, ndkDirectory.get().asFile, targets.get(),
            )
        }
    }
}

val core = rootProject.layout.projectDirectory.dir("core")
val bindCore = tasks.register<BindCore>("bindCore") {
    sources.from(core.asFileTree.matching {
        include("**/*.go", "go.mod", "go.sum")
        exclude("**/*_test.go")
    })
    coreDirectory.set(core)
    sdkDirectory.set(androidComponents.sdkComponents.sdkDirectory)
    ndkDirectory.set(androidComponents.sdkComponents.ndkDirectory)
    ndkVersion.set(android.ndkVersion)
    goVersion.set(providers.exec { commandLine("go", "env", "GOVERSION") }.standardOutput.asText.map(String::trim))
    script.set(rootProject.layout.projectDirectory.file("scripts/bind-android.sh"))
    targets.set(providers.gradleProperty("tunnelTargets").map { value ->
        value.split(",").joinToString(",") { it.trim() }
    })
    jni.set(layout.buildDirectory.dir("go/jni"))
    classes.set(layout.buildDirectory.file("go/classes.jar"))
}

androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(bindCore, BindCore::jni)
}

dependencies {
    implementation(files(bindCore.flatMap { it.classes }))
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
}
