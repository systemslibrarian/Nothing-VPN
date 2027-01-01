import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
}

val isReleaseOrBundleTask = gradle.startParameter.taskNames.any {
  it.contains("Release", ignoreCase = true) || it.contains("bundle", ignoreCase = true)
}

val versionNameOverride: String? = providers.gradleProperty("appVersionName").orNull?.takeIf { it.isNotBlank() }
val versionCodeOverride: Int? = providers.gradleProperty("appVersionCode").orNull?.toIntOrNull()

val isBundleTask = gradle.startParameter.taskNames.any { it.contains("bundle", ignoreCase = true) }

// Local release-build counter. The file is git-ignored so a release build never dirties the tree;
// CI passes -PappVersionCode/-PappVersionName instead and never touches it.
val buildNumberFile = rootProject.file("build_number.properties")
val currentBuildNumber = buildNumberFile.takeIf { it.isFile }
  ?.readText()
  ?.trim()
  ?.toIntOrNull()
  ?: 0
val buildNumber = currentBuildNumber + if (isReleaseOrBundleTask) 1 else 0
if (isReleaseOrBundleTask && versionCodeOverride == null) {
  buildNumberFile.writeText(buildNumber.toString())
}

val shippedAbis: List<String> = providers.gradleProperty("abiOnly").orNull
  ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
  ?: listOf("armeabi-v7a", "arm64-v8a")
val skippedAbis = listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64") - shippedAbis.toSet()

// Root mode runs a bundled Xray binary through `su`. It is compiled out of every build unless the
// build explicitly opts in with -ProotMode=true (and provides libxray.so, see jniLibs/arm64-v8a).
val rootModeEnabled: Boolean = providers.gradleProperty("rootMode").orNull.toBoolean()

android {
  namespace = "com.nothing.vpn"
  compileSdk { version = release(37) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.nothingvpn.app"
    minSdk = 24
    targetSdk = 36
    if (!isReleaseOrBundleTask) {
      ndk {
        abiFilters += listOf("arm64-v8a")
      }
    }
    versionCode = versionCodeOverride ?: buildNumber.coerceAtLeast(1)
    versionName = versionNameOverride ?: "1.0.$buildNumber"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

    buildConfigField("boolean", "ROOT_MODE", rootModeEnabled.toString())
    // The Xray core this build bundles, as pinned in gradle.properties.
    buildConfigField(
      "String",
      "LIBV2RAY_VERSION",
      "\"${providers.gradleProperty("libv2ray.version").get().trim()}\""
    )
  }

  splits {
    abi {
      isEnable = isReleaseOrBundleTask && !isBundleTask
      reset()
      include(*shippedAbis.toTypedArray())
      isUniversalApk = true
    }
  }

  signingConfigs {
    // CI writes a throw-away debug.keystore into the project root so every artifact of one run
    // shares a key. A fresh clone has no such file and keeps the Android Gradle Plugin's own
    // debug key, so `./gradlew assembleDebug` works without any setup.
    val projectDebugKeystore = rootProject.file("debug.keystore")
    if (projectDebugKeystore.isFile) {
      getByName("debug") {
        storeFile = projectDebugKeystore
        storePassword = "android"
        keyAlias = "androiddebugkey"
        keyPassword = "android"
      }
    }
    val keystorePath = System.getenv("KEYSTORE_PATH")
    val storePasswordValue = System.getenv("STORE_PASSWORD")
    val keyAliasValue = System.getenv("KEY_ALIAS") ?: "upload"
    val keyPasswordValue = System.getenv("KEY_PASSWORD")
    if (!keystorePath.isNullOrBlank() && !storePasswordValue.isNullOrBlank() && !keyPasswordValue.isNullOrBlank()) {
      create("release") {
        storeFile = file(keystorePath)
        storePassword = storePasswordValue
        keyAlias = keyAliasValue
        keyPassword = keyPasswordValue
      }
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Without release-key secrets this falls back to the debug key so the build still works for
      // testing. CI refuses to publish a release that was signed this way.
      signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  testOptions {
    unitTests {
      isIncludeAndroidResources = true
      all {
        it.maxParallelForks = 1
        it.systemProperty("java.awt.headless", "true")
      }
    }
  }
  packaging {
    jniLibs {
      if (isReleaseOrBundleTask) excludes += skippedAbis.map { "**/$it/**" }
      useLegacyPackaging = true
    }
    resources {
      excludes += listOf(
        "/META-INF/{AL2.0,LGPL2.1}",
        "/META-INF/*.version",
        "/META-INF/LICENSE*",
        "/META-INF/NOTICE*",
        "/META-INF/DEPENDENCIES",
        "/DebugProbesKt.bin",
        "/kotlin-tooling-metadata.json",
        "/kotlin/**",
        "**/*.kotlin_builtins",
        "**/*.kotlin_module"
      )
    }
  }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

// Room writes the database schema of every version to app/schemas. Those files are committed:
// they are what migrations are written and tested against.
ksp {
  arg("room.schemaLocation", "$projectDir/schemas")
}

// ---------------------------------------------------------------------------------------------
// Xray core (libv2ray.aar): pinned version, verified download.
// The version and its SHA-256 live in gradle.properties. A file that does not match the pinned
// hash is never used: it is downloaded again, and the build fails if the download does not match.
// ---------------------------------------------------------------------------------------------
val libV2rayVersion: String = providers.gradleProperty("libv2ray.version").get().trim()
val libV2raySha256: String = providers.gradleProperty("libv2ray.sha256").get().trim().lowercase()
val libV2rayFile = layout.projectDirectory.file("libs/libv2ray.aar").asFile

fun sha256Of(target: File): String {
  val digest = MessageDigest.getInstance("SHA-256")
  target.inputStream().use { input ->
    val buffer = ByteArray(1 shl 16)
    while (true) {
      val read = input.read(buffer)
      if (read < 0) break
      digest.update(buffer, 0, read)
    }
  }
  return digest.digest().joinToString("") { "%02x".format(it) }
}

fun downloadTo(sourceUrl: String, target: File) {
  var currentUrl = sourceUrl
  var connection: HttpURLConnection
  var hops = 0
  while (true) {
    require(currentUrl.startsWith("https://")) { "Refusing to download over a non-HTTPS URL: $currentUrl" }
    connection = (URI(currentUrl).toURL().openConnection() as HttpURLConnection).apply {
      instanceFollowRedirects = false
      connectTimeout = 15_000
      readTimeout = 60_000
      setRequestProperty("User-Agent", "NothingVPN-Gradle/1.0")
    }
    val code = connection.responseCode
    if (code in 300..399 && hops < 6) {
      val next = connection.getHeaderField("Location") ?: error("Redirect without Location header for $currentUrl")
      connection.disconnect()
      currentUrl = URI(currentUrl).resolve(next).toString()
      hops++
    } else {
      break
    }
  }
  if (connection.responseCode !in 200..299) {
    val msg = "Download failed (HTTP ${connection.responseCode}) for $sourceUrl"
    connection.disconnect()
    error(msg)
  }
  connection.inputStream.use { input ->
    target.outputStream().use { output -> input.copyTo(output) }
  }
  connection.disconnect()
}

if (!libV2rayFile.isFile || sha256Of(libV2rayFile) != libV2raySha256) {
  libV2rayFile.parentFile.mkdirs()
  val releaseUrl = "https://github.com/2dust/AndroidLibXrayLite/releases/download/$libV2rayVersion/libv2ray.aar"
  logger.lifecycle("Downloading libv2ray.aar ($libV2rayVersion) from $releaseUrl ...")
  val tempFile = file("${libV2rayFile.absolutePath}.tmp")
  downloadTo(releaseUrl, tempFile)
  val actualSha256 = sha256Of(tempFile)
  if (actualSha256 != libV2raySha256) {
    tempFile.delete()
    error(
      "libv2ray.aar ($libV2rayVersion) does not match the pinned checksum.\n" +
        "  expected $libV2raySha256\n" +
        "  got      $actualSha256\n" +
        "Refusing to build with an unverified Xray core. If you changed libv2ray.version on purpose, " +
        "update libv2ray.sha256 in gradle.properties to the digest shown on the release page."
    )
  }
  libV2rayFile.delete()
  if (!tempFile.renameTo(libV2rayFile)) {
    tempFile.copyTo(libV2rayFile, overwrite = true)
    tempFile.delete()
  }
}

// ---------------------------------------------------------------------------------------------
// Offline world map (src/main/assets/world.bin), generated from Natural Earth by
// scripts/build-map.py. Generated on the first build when it is missing, so a fresh clone gets the
// map without an extra step. Needs python3 and network once; when either is unavailable the build
// carries on and the app simply shows no map outline. CI generates it explicitly and fails loudly.
// ---------------------------------------------------------------------------------------------
abstract class GenerateWorldMap @Inject constructor(private val execOperations: ExecOperations) : DefaultTask() {
  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val script: RegularFileProperty

  @get:OutputFile
  abstract val output: RegularFileProperty

  @TaskAction
  fun generate() {
    val out = output.get().asFile
    val exitCode = try {
      execOperations.exec {
        commandLine("python3", script.get().asFile.absolutePath, "--out", out.absolutePath)
        isIgnoreExitValue = true
      }.exitValue
    } catch (e: Exception) {
      logger.info("python3 could not be started", e)
      -1
    }
    if (exitCode != 0 || !out.isFile || out.length() == 0L) {
      out.delete()
      logger.warn(
        "World map asset was not generated (needs python3 and a network connection). " +
          "The app will build and run, but the map outline will be missing. " +
          "Run `python3 scripts/build-map.py` to create it."
      )
    }
  }
}

val generateWorldMap = tasks.register<GenerateWorldMap>("generateWorldMap") {
  group = "build setup"
  description = "Builds the offline world map asset from Natural Earth data when it is missing."
  script.set(rootProject.layout.projectDirectory.file("scripts/build-map.py"))
  output.set(layout.projectDirectory.file("src/main/assets/world.bin"))
  val outputFile = output
  onlyIf("world.bin is missing") { !outputFile.get().asFile.exists() }
  // Never "up to date": if an earlier attempt failed (no network), the next build must try again.
  outputs.upToDateWhen { false }
}
tasks.named("preBuild") { dependsOn(generateWorldMap) }

// BuildCommitmentsTest reads these files as text when it runs (the privacy notice, the third-party
// notices, the dependency list, the manifest and every URL in the sources). Declaring them as inputs
// makes a change to any of them re-run the tests instead of reusing an up-to-date result.
tasks.withType<Test>().configureEach {
  inputs.files(
    rootProject.file("PRIVACY.md"),
    rootProject.file("THIRD_PARTY_NOTICES.md"),
    rootProject.file("gradle/libs.versions.toml"),
    project.buildFile,
    project.file("src/main/AndroidManifest.xml")
  ).withPropertyName("commitmentDocuments").withPathSensitivity(PathSensitivity.RELATIVE)
  inputs.dir(project.file("src/main/java"))
    .withPropertyName("commitmentSources").withPathSensitivity(PathSensitivity.RELATIVE)
}

dependencies {
  // Only the checksum-verified Xray core. Nothing else placed in libs/ is picked up.
  implementation(files(libV2rayFile))
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.room.runtime)
  implementation(libs.androidx.camera.core)
  implementation(libs.androidx.camera.camera2)
  implementation(libs.androidx.camera.lifecycle)
  implementation(libs.androidx.camera.view)
  implementation(libs.zxing.core)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.okhttp)
  testImplementation(libs.androidx.core)
  testImplementation(libs.junit)
  // Test only: makes a throw-away certificate so a test can run a local HTTPS server.
  testImplementation(libs.okhttp.tls)
  testImplementation(libs.robolectric)
  "ksp"(libs.androidx.room.compiler)
}
