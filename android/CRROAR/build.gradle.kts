import java.util.Properties

plugins {
    id("com.android.application")
}

// Release signing: env vars (CI) or android/keystore.properties (local, git-ignored).
//   CRROAR_KEYSTORE=/path/release.jks  CRROAR_KEYSTORE_PASSWORD=...  CRROAR_KEY_ALIAS=...  CRROAR_KEY_PASSWORD=...
// Without them, release builds come out unsigned.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingValue(env: String, prop: String): String? =
    System.getenv(env)?.takeIf { it.isNotBlank() }
        ?: keystoreProps.getProperty(prop)?.takeIf { it.isNotBlank() }

val releaseStore = signingValue("CRROAR_KEYSTORE", "storeFile")

// ---------------------------------------------------------------------------------------------
// Version from the git tag. Release commits are tagged vMAJOR.MINOR.PATCH, optionally with a
// pre-release suffix -alpha.N / -beta.N / -rc.N (N = 0..29).
//
//   versionCode = MAJOR*1_000_000 + MINOR*10_000 + PATCH*100 + STAGE
//   STAGE       = alpha.N -> N,  beta.N -> 30+N,  rc.N -> 60+N,  final release -> 99
//
// Builds from an untagged commit or a modified tree keep the nearest tag's versionCode
// (bounded below by crroar.fallbackVersion in gradle.properties).
// ---------------------------------------------------------------------------------------------
data class GitVersion(val name: String, val code: Int, val commit: String)

fun parseSimpleVersion(raw: String): Pair<String, Int>? {
    val m = Regex("""^(\d+)\.(\d+)\.(\d+)(?:-(alpha|beta|rc)\.(\d+))?$""").matchEntire(raw.trim()) ?: return null
    val (maj, min, pat, stage, n) = m.destructured
    val major = maj.toLongOrNull() ?: return null
    val minor = min.toLongOrNull() ?: return null
    val patch = pat.toLongOrNull() ?: return null
    if (minor > 99 || patch > 99 || major > 2099) return null
    val stageCode = if (stage.isEmpty()) 99 else {
        val num = n.toLongOrNull() ?: return null
        if (num > 29) return null
        when (stage) { "alpha" -> num.toInt(); "beta" -> 30 + num.toInt(); else -> 60 + num.toInt() }
    }
    return raw.trim() to (major * 1_000_000 + minor * 10_000 + patch * 100 + stageCode).toInt()
}

fun gitVersion(): GitVersion {
    val fallback = providers.gradleProperty("crroar.fallbackVersion").orNull?.let { parseSimpleVersion(it) }
    val describe = try {
        providers.exec {
            commandLine("git", "describe", "--tags", "--match", "v[0-9]*.[0-9]*.[0-9]*", "--long", "--dirty",
                "--always", "--abbrev=7")
            isIgnoreExitValue = true
        }.standardOutput.asText.get().trim()
    } catch (e: Exception) {
        logger.warn("git describe failed (${e.message}); falling back to gradle.properties version")
        ""
    }

    val tagged = Regex("""^v(\d+)\.(\d+)\.(\d+)(?:-(alpha|beta|rc)\.(\d+))?-(\d+)-g([0-9a-f]+)(-dirty)?$""")
        .matchEntire(describe)
    if (tagged == null) {
        if (describe.startsWith("v"))
            throw GradleException("Nearest tag in '$describe' is not vX.Y.Z or vX.Y.Z-alpha|beta|rc.N")
        val hash = Regex("""^([0-9a-f]+)(-dirty)?$""").matchEntire(describe)
        if (fallback != null) {
            if (hash == null) return GitVersion("${fallback.first}-dev+local", fallback.second, "local")
            val (sha, dirty) = hash.destructured
            val name = "${fallback.first}-dev+$sha" + (if (dirty.isEmpty()) "" else ".dirty")
            return GitVersion(name, fallback.second, sha)
        }
        if (hash == null) return GitVersion("0.0.0-dev", 1, "unknown")
        val (sha, dirty) = hash.destructured
        return GitVersion("0.0.0-dev+$sha" + (if (dirty.isEmpty()) "" else ".dirty"), 1, sha)
    }
    val (maj, min, pat, stage, n, ahead, sha, dirty) = tagged.destructured
    val major = maj.toLongOrNull() ?: Long.MAX_VALUE
    val minor = min.toLongOrNull() ?: Long.MAX_VALUE
    val patch = pat.toLongOrNull() ?: Long.MAX_VALUE
    if (minor > 99 || patch > 99 || major > 2099)
        throw GradleException("Tag v$maj.$min.$pat: minor/patch must be 0..99 and major 0..2099")
    val stageCode = if (stage.isEmpty()) 99 else {
        val num = n.toLongOrNull() ?: Long.MAX_VALUE
        if (num > 29) throw GradleException("Tag pre-release number must be 0..29 (got $stage.$n)")
        when (stage) { "alpha" -> num.toInt(); "beta" -> 30 + num.toInt(); else -> 60 + num.toInt() }
    }
    val tagCode = (major * 1_000_000 + minor * 10_000 + patch * 100 + stageCode).toInt()
    val dirtySuffix = if (dirty.isEmpty()) "" else ".dirty"
    val base = "$major.$minor.$patch" + (if (stage.isEmpty()) "" else "-$stage.$n")
    val exact = ahead == "0" && dirty.isEmpty()
    // Never regress versionCode below crroar.fallbackVersion on untagged dev checkouts lacking a newer fork tag.
    if (!exact && fallback != null && fallback.second > tagCode) {
        return GitVersion("${fallback.first}-dev.$ahead+$sha$dirtySuffix", fallback.second, sha)
    }
    val name = if (exact) base else "$base-dev.$ahead+$sha$dirtySuffix"
    return GitVersion(name, tagCode, sha)
}

val appVersion = gitVersion()

android {
    namespace = "com.crroar.bridge"
    compileSdk = 37
    // android.util stubs (BLog -> Log.i) return defaults in JVM unit tests instead of throwing
    testOptions.unitTests.isReturnDefaultValues = true

    defaultConfig {
        applicationId = "com.crroar.bridge"
        minSdk = 26
        targetSdk = 37
        versionCode = appVersion.code
        versionName = appVersion.name
        buildConfigField("String", "GIT_COMMIT", "\"${appVersion.commit}\"")
        val repoUrl = providers.gradleProperty("crroar.repoUrl").orElse("").get()
            .replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "REPO_URL", "\"$repoUrl\"")
    }

    // Keep the flat module layout: manifest, src/, res/, assets/ at the module root.
    // models/scanners.json, models/mirror-protocol.json, and CHANGELOG.md are added by bundleSharedAssets.
    sourceSets {
        getByName("main") {
            manifest.srcFile("AndroidManifest.xml")
            java.setSrcDirs(listOf("src"))
            res.setSrcDirs(listOf("res"))
            assets.setSrcDirs(listOf("assets"))
        }
        getByName("test") { java.setSrcDirs(listOf("test")) }
    }

    signingConfigs {
        getByName("debug") {
            val ks = file("debug.keystore")
            if (ks.exists()) {
                storeFile = ks
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        if (releaseStore != null) {
            create("release") {
                storeFile = rootProject.file(releaseStore)
                storePassword = signingValue("CRROAR_KEYSTORE_PASSWORD", "storePassword")
                keyAlias = signingValue("CRROAR_KEY_ALIAS", "keyAlias")
                keyPassword = signingValue("CRROAR_KEY_PASSWORD", "keyPassword")
            }
        }
    }

    buildTypes {
        getByName("debug") { }
        getByName("release") {
            isMinifyEnabled = false
            if (releaseStore != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Pure Android framework at runtime: zero third-party or Google Play Services dependencies.
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")   // real org.json for JVM tests (android.jar only has stubs)
}

// ---------------------------------------------------------------------------------------------
// Files shared with the rest of the repo, bundled as assets:
//   models/scanners.json        -> assets/scanners.json        (validated as JSON)
//   models/mirror-protocol.json -> assets/mirror-protocol.json (validated as JSON; mirror viewer labels)
//   CHANGELOG.md                -> assets/CHANGELOG.md         ("What's new" in the app)
// A release build (exact tag) fails unless CHANGELOG.md has a dated "## [X.Y.Z] - YYYY-MM-DD" section.
// ---------------------------------------------------------------------------------------------
abstract class BundleSharedAssets : DefaultTask() {
    @get:InputFile abstract val scannerModels: RegularFileProperty
    @get:InputFile abstract val mirrorProtocol: RegularFileProperty
    @get:InputFile abstract val changelog: RegularFileProperty
    @get:Input abstract val releaseVersion: Property<String>   // "" for dev builds
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun bundle() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()

        // Strip markdown/HTML credit links to the original creator's repo when bundling assets into the APK so
        // the app carries plain-text credit only (zero external creator URLs in the APK).
        val upstreamMdLink = Regex("""\[([^\]]+)\]\(https?://github\.com/NickLD[^)\s]*\)""", RegexOption.IGNORE_CASE)
        val upstreamHtmlLink = Regex("""<a\s+[^>]*href="https?://github\.com/NickLD[^"]*"[^>]*>(.*?)</a>""", RegexOption.IGNORE_CASE)
        fun sanitizeForApp(s: String): String =
            upstreamHtmlLink.replace(upstreamMdLink.replace(s, "$1"), "$1")
        val forbiddenInApk = listOf("github.com/nickld", "ko-fi.com", "workers.dev", "printables.com")
        fun assertNoUpstreamLinks(label: String, text: String) {
            val lower = text.lowercase()
            for (bad in forbiddenInApk) {
                if (lower.contains(bad))
                    throw GradleException("Bundled APK asset $label must not contain upstream link '$bad'")
            }
        }

        val models = scannerModels.get().asFile
        try {
            groovy.json.JsonSlurper().parse(models)
        } catch (e: Exception) {
            throw GradleException("${models.path} is not valid JSON: ${e.message}")
        }
        assertNoUpstreamLinks("scanners.json", models.readText())
        models.copyTo(File(out, "scanners.json"))

        val protocol = mirrorProtocol.get().asFile
        try {
            groovy.json.JsonSlurper().parse(protocol)
        } catch (e: Exception) {
            throw GradleException("${protocol.path} is not valid JSON: ${e.message}")
        }
        assertNoUpstreamLinks("mirror-protocol.json", protocol.readText())
        protocol.copyTo(File(out, "mirror-protocol.json"))

        val log = changelog.get().asFile
        val logText = sanitizeForApp(log.readText())
        val version = releaseVersion.get()
        if (version.isNotEmpty()) {
            val heading = Regex("""^## \[${Regex.escape(version)}\] - \d{4}-\d{2}-\d{2}\s*$""", RegexOption.MULTILINE)
            if (!heading.containsMatchIn(logText))
                throw GradleException("CHANGELOG.md needs a '## [$version] - YYYY-MM-DD' section (with the release date) for v$version")
        }
        // Bundle only the single latest released section (or the exact releaseVersion section on tagged builds)
        // so the APK never carries older changelog history even if CHANGELOG.md accumulates older sections.
        fun latestReleaseSection(text: String, targetVersion: String): String {
            val norm = text.replace("\r\n", "\n").replace("\r", "\n")
            val headingRe = if (targetVersion.isNotEmpty()) {
                Regex("""^## \[${Regex.escape(targetVersion)}\] - \d{4}-\d{2}-\d{2}\s*$""", RegexOption.MULTILINE)
            } else {
                Regex("""^## \[\d+\.\d+\.\d+(?:-(?:alpha|beta|rc)\.\d+)?\] - \d{4}-\d{2}-\d{2}\s*$""", RegexOption.MULTILINE)
            }
            val m = headingRe.find(norm) ?: return norm
            val nextHeading = Regex("""^## """, RegexOption.MULTILINE).find(norm, m.range.last + 1)
            val end = nextHeading?.range?.first ?: norm.length
            return norm.substring(m.range.first, end).trim() + "\n"
        }
        val bundledLog = latestReleaseSection(logText, version)
        assertNoUpstreamLinks("CHANGELOG.md", bundledLog)
        File(out, "CHANGELOG.md").writeText(bundledLog)
    }
}

val bundleSharedAssets = tasks.register<BundleSharedAssets>("bundleSharedAssets") {
    scannerModels.set(rootProject.file("../models/scanners.json"))
    mirrorProtocol.set(rootProject.file("../models/mirror-protocol.json"))
    changelog.set(rootProject.file("../CHANGELOG.md"))
    releaseVersion.set(if (appVersion.name.contains("-dev")) "" else appVersion.name)
    outputDir.set(layout.buildDirectory.dir("generated/sharedAssets"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(bundleSharedAssets, BundleSharedAssets::outputDir)
    }
}

// `./gradlew -q :CRROAR:printVersion` -> key=value lines.
tasks.register("printVersion") {
    val name = appVersion.name
    val code = appVersion.code
    val commit = appVersion.commit
    doLast {
        println("versionName=$name")
        println("versionCode=$code")
        println("commit=$commit")
    }
}
