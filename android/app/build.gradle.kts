import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// ---------------------------------------------------------------- Vulkan SDK (host)
// L'NDK non contiene header Vulkan né glslc: si usano quelli del Vulkan SDK installato sull'host.
fun findVulkanSdk(): File? {
    val env = System.getenv("VULKAN_SDK")
    if (!env.isNullOrBlank()) {
        val f = File(env)
        if (f.isDirectory) return f
    }
    val candidates = mutableListOf<File>()
    val localAppData = System.getenv("LOCALAPPDATA")
    if (!localAppData.isNullOrBlank()) {
        val d = File(localAppData, "VulkanSDK")
        if (d.isDirectory) d.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }?.forEach { candidates += it }
    }
    val winDefault = File("C:/VulkanSDK")
    if (winDefault.isDirectory) {
        winDefault.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }?.forEach { candidates += it }
    }
    val home = System.getProperty("user.home") ?: ""
    File(home, "VulkanSDK").takeIf { it.isDirectory }?.listFiles()?.forEach { candidates += it }
    return candidates.firstOrNull {
        File(it, "Include/vulkan/vulkan.h").isFile || File(it, "include/vulkan/vulkan.h").isFile
    }
}

val vulkanCmakeArgs = mutableListOf<String>()
val vulkanSdk = findVulkanSdk()
if (vulkanSdk != null) {
    val includeDir = listOf("Include", "include").map { File(vulkanSdk, it) }
        .firstOrNull { File(it, "vulkan/vulkan.h").isFile }
        ?: throw GradleException("Vulkan SDK in ${vulkanSdk.absolutePath} senza header vulkan/vulkan.h")
    val glslc = listOf("Bin/glslc.exe", "bin/glslc", "Bin/glslc").map { File(vulkanSdk, it) }
        .firstOrNull { it.isFile }
        ?: throw GradleException("glslc non trovato in ${vulkanSdk.absolutePath}: installare il Vulkan SDK completo")
    val spirvHeadersDir = listOf("Lib/cmake/SPIRV-Headers", "lib/cmake/SPIRV-Headers")
        .map { File(vulkanSdk, it) }.firstOrNull { it.isDirectory }
    vulkanCmakeArgs += listOf(
        "-DSD_VULKAN_INCLUDE_DIR=${includeDir.absolutePath.replace('\\', '/')}",
        "-DSD_VULKAN_GLSLC=${glslc.absolutePath.replace('\\', '/')}",
    )
    if (spirvHeadersDir != null) {
        vulkanCmakeArgs += "-DSD_SPIRV_HEADERS_DIR=${spirvHeadersDir.absolutePath.replace('\\', '/')}"
    }
} else if (System.getProperty("os.name").lowercase().contains("win")) {
    throw GradleException("Vulkan SDK non trovato: impostare la variabile d'ambiente VULKAN_SDK (serve per header Vulkan e glslc)")
} else {
    // Linux/macOS: glslc e header di sistema
    listOf("/usr/bin/glslc", "/usr/local/bin/glslc").firstOrNull { File(it).isFile }?.let {
        vulkanCmakeArgs += "-DSD_VULKAN_GLSLC=$it"
    }
}

// ---------------------------------------------------------------- Qualcomm Hexagon SDK (opzionale)
// Se HEXAGON_SDK_ROOT e' impostato e valido, abilita ggml-hexagon (HTP0 NPU).
val hexagonCmakeArgs = mutableListOf<String>()
val hexagonSdkRoot = System.getenv("HEXAGON_SDK_ROOT")?.takeIf { it.isNotBlank() && File(it).isDirectory }
if (hexagonSdkRoot != null) {
    hexagonCmakeArgs += "-DGGML_HEXAGON=ON"
    hexagonCmakeArgs += "-DHEXAGON_SDK_ROOT=${hexagonSdkRoot.replace('\\', '/')}"
    System.getenv("HEXAGON_TOOLS_ROOT")?.takeIf { it.isNotBlank() && File(it).isDirectory }?.let {
        hexagonCmakeArgs += "-DHEXAGON_TOOLS_ROOT=${it.replace('\\', '/')}"
    }
} else {
    hexagonCmakeArgs += "-DGGML_HEXAGON=OFF"
}

// ---------------------------------------------------------------- Asset lingue generato
// Scopre le lingue disponibili dalle cartelle res/values-<codice>/strings.xml e genera
// assets/languages.txt (righe "tag=Nome nativo") letto da LocaleHelper a runtime.
abstract class GenerateLanguagesAsset : DefaultTask() {
    @get:InputDirectory
    abstract val resDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val out = outputDir.get().asFile
        out.mkdirs()
        val regex = Regex("<string\\s+name=\"language_native_name\"\\s*>([^<]+)</string>")
        fun nativeName(xml: File): String? =
            if (xml.isFile) regex.find(xml.readText(Charsets.UTF_8))?.groupValues?.get(1)?.trim() else null

        val root = resDir.get().asFile
        val entries = linkedMapOf<String, String>()
        entries["en"] = nativeName(File(root, "values/strings.xml")) ?: "English"
        root.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("values-") }
            ?.sortedBy { it.name }
            ?.forEach { dir ->
                val tag = dir.name.removePrefix("values-")
                if (!Regex("^[a-z]{2}(-[A-Z]{2})?$").matches(tag)) return@forEach
                val name = nativeName(File(dir, "strings.xml")) ?: return@forEach
                entries.putIfAbsent(tag, name)
            }
        File(out, "languages.txt").writeText(entries.entries.joinToString("\n") { "${it.key}=${it.value}" } + "\n")
    }
}

android {
    namespace = "com.localimage.workbench"
    compileSdk = 36
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.localimage.workbench"
        minSdk = 30
        targetSdk = 36
        versionCode = 14
        versionName = "0.3.11"
        ndk { abiFilters += listOf("arm64-v8a") }
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++20", "-O2")
                arguments += listOf(
                    "-DSD_VULKAN=ON",
                    "-DSD_BUILD_SHARED_LIBS=ON",
                    "-DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384",
                    "-DCMAKE_MODULE_LINKER_FLAGS=-Wl,-z,max-page-size=16384",
                ) + vulkanCmakeArgs + hexagonCmakeArgs
            }
        }
    }

    buildFeatures { compose = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
            pickFirsts += listOf("lib/arm64-v8a/libc++_shared.so")
        }
    }

    val keystorePath = System.getenv("ANDROID_KEYSTORE_PATH")?.takeIf { it.isNotBlank() && File(it).isFile }
    if (keystorePath != null) {
        signingConfigs {
            create("release") {
                storeFile = File(keystorePath)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("ANDROID_KEY_ALIAS") ?: ""
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD") ?: ""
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
            externalNativeBuild {
                cmake {
                    cppFlags += "-O3"
                    arguments += "-DCMAKE_BUILD_TYPE=Release"
                }
            }
            if (keystorePath != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = false
    }
}

androidComponents {
    onVariants { variant ->
        val name = variant.name.replaceFirstChar { it.uppercase() }
        val task = tasks.register<GenerateLanguagesAsset>("generate${name}LanguagesAsset") {
            resDir.set(layout.projectDirectory.dir("src/main/res"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(task, GenerateLanguagesAsset::outputDir)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation(platform("androidx.compose:compose-bom:2025.02.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.fragment:fragment-ktx:1.8.5")

    testImplementation("junit:junit:4.13.2")
}
