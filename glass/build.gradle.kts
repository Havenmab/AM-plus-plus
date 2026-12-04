import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.amenhancer.glass"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig { minSdk = 26 }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { compilerOptions {
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    freeCompilerArgs.add("-Xlambdas=class")
} }

@CacheableTask
abstract class PackageGlasmioMaterialIcons : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val glasmioLibraries: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val extendedIcons: RegularFileProperty

    @get:OutputFile
    abstract val outputJar: RegularFileProperty

    @TaskAction
    fun packageIcons() {
        // JVM class references contain ASCII internal names, including references to static icon getters.
        val iconClassName = Regex("androidx/compose/material/icons/[A-Za-z0-9_/\$]+")
        val referencedClasses = mutableSetOf<String>()
        for (library in glasmioLibraries.files) {
            ZipFile(library).use { aar ->
                ZipInputStream(aar.getInputStream(aar.getEntry("classes.jar"))).use { classes ->
                    while (true) {
                        val entry = classes.nextEntry ?: break
                        if (entry.name.endsWith(".class")) {
                            val bytecode = classes.readBytes().toString(Charsets.ISO_8859_1)
                            iconClassName.findAll(bytecode).mapTo(referencedClasses) { "${it.value}.class" }
                        }
                    }
                }
            }
        }

        val iconJar = temporaryDir.resolve("classes.jar")
        ZipFile(extendedIcons.get().asFile).use { aar ->
            aar.getInputStream(aar.getEntry("classes.jar")).use { source ->
                iconJar.outputStream().use { source.copyTo(it) }
            }
        }
        val output = outputJar.get().asFile
        output.parentFile.mkdirs()
        ZipFile(iconJar).use { original ->
            val entries = original.entries().asSequence()
                .filter { !it.isDirectory && (it.name in referencedClasses || it.name.startsWith("META-INF/")) }
                .sortedBy { it.name }
            ZipOutputStream(output.outputStream().buffered()).use { subset ->
                for (entry in entries) {
                    subset.putNextEntry(ZipEntry(entry.name).apply { time = 0L })
                    original.getInputStream(entry).use { it.copyTo(subset) }
                    subset.closeEntry()
                }
            }
        }
    }
}

val glasmioVersion = "0.1.6"
// Match the Material icons version pinned by Glasmio's Compose BOM.
val materialIconsVersion = "1.7.8"
val glasmioIconConsumers by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
val glasmioIconCatalog by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
val packageGlasmioMaterialIcons by tasks.registering(PackageGlasmioMaterialIcons::class) {
    glasmioLibraries.from(glasmioIconConsumers)
    extendedIcons.set(layout.file(glasmioIconCatalog.elements.map { it.single().asFile }))
    outputJar.set(layout.buildDirectory.file("generated/glasmio/material-icons.jar"))
}

dependencies {
    implementation(project(":core"))
    val glasmioGroup = "io.github.neoruaa.glasmio"
    val materialGroup = "androidx.compose.material"
    for (library in listOf("glasmio-glass", "glasmio-ui")) {
        api("$glasmioGroup:$library:$glasmioVersion") {
            exclude(group = materialGroup, module = "material-icons-extended")
            exclude(group = materialGroup, module = "material-icons-extended-android")
        }
    }
    for (library in listOf("glasmio-core", "glasmio-glass", "glasmio-icons", "glasmio-ui")) {
        add(glasmioIconConsumers.name, "$glasmioGroup:$library:$glasmioVersion@aar")
    }
    add(glasmioIconCatalog.name, "$materialGroup:material-icons-extended-android:$materialIconsVersion@aar")
    runtimeOnly("$materialGroup:material-icons-core:$materialIconsVersion")
    runtimeOnly(files(packageGlasmioMaterialIcons))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.lifecycle:lifecycle-runtime:2.9.4")
    implementation("androidx.savedstate:savedstate:1.3.3")
    testImplementation("junit:junit:4.13.2")
}
