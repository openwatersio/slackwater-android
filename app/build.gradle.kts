plugins { alias(libs.plugins.android); alias(libs.plugins.compose) }
android {
    namespace = "io.openwaters.slackwater.android"
    compileSdk = 37
    defaultConfig {
        applicationId = "io.openwaters.slackwater.android"
        minSdk = 26
        targetSdk = 37
        // Play accepts each versionCode once; scripts/version-code.mjs supplies the one an uploaded build carries.
        versionCode = providers.gradleProperty("slackwaterVersionCode").map { it.toInt() }.getOrElse(1)
        versionName = "0.1.0"
        // Release and benchmark sell nothing unless a build asks: a Play test build does, to check purchases before the default changes.
        val sold = providers.gradleProperty("premiumEnabled").map { it.toBooleanStrict() }.getOrElse(false)
        buildConfigField("boolean", "PREMIUM_ENABLED", sold.toString())
        manifestPlaceholders["premiumEnabled"] = sold
        testInstrumentationRunner = "io.openwaters.slackwater.android.SlackwaterTestRunner"
    }
    buildTypes.getByName("debug") {
        val enabled = providers.gradleProperty("premiumEnabled").map { it.toBooleanStrict() }.orElse(true)
        buildConfigField("boolean", "PREMIUM_ENABLED", enabled.get().toString())
        manifestPlaceholders["premiumEnabled"] = enabled.get()
    }
    // For a bundle signed on a developer's machine, with the key in ~/.gradle/gradle.properties. The Play upload workflow
    // builds unsigned and signs in a separate job, so the key never sits beside Gradle there.
    val uploadStore = providers.gradleProperty("slackwaterUploadStoreFile")
    if (uploadStore.isPresent) {
        fun upload(name: String) = providers.gradleProperty(name).orNull
            ?: throw GradleException("slackwaterUploadStoreFile is set, so $name must be set too.")
        signingConfigs.create("upload") {
            storeFile = file(uploadStore.get())
            storePassword = upload("slackwaterUploadStorePassword")
            keyAlias = upload("slackwaterUploadKeyAlias")
            keyPassword = upload("slackwaterUploadKeyPassword")
        }
        buildTypes.getByName("release").signingConfig = signingConfigs.getByName("upload")
    }
    // Play measures obfuscation in a release and reads the R8 mapping from the bundle, where the Gradle plugin puts it.
    // Benchmark copies release below, so it measures the code that ships.
    buildTypes.getByName("release") {
        isMinifyEnabled = true
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
    }
    buildTypes.create("benchmark") {
        initWith(buildTypes.getByName("release"))
        applicationIdSuffix = ".benchmark"
        signingConfig = signingConfigs.getByName("debug")
        matchingFallbacks += "release"
    }
    buildFeatures { compose = true; buildConfig = true }
    androidResources { noCompress += listOf("tcdb", "currents.json") }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    // Checks that run both on the JVM and on a device, each through a small subclass in test and androidTest.
    sourceSets.getByName("test").kotlin.srcDir("src/sharedTest/kotlin")
    sourceSets.getByName("androidTest").kotlin.srcDir("src/sharedTest/kotlin")
}
dependencies {
    testImplementation(libs.junit)
    implementation(project(":core"))
    implementation("io.openwaters:almanac:0.12.2")
    implementation("io.openwaters:slackwater-database:0.1.0")
    implementation(platform(libs.compose.bom))
    implementation(libs.activity.compose)
    implementation(libs.material3)
    implementation(libs.datastore)
    implementation(libs.maplibre)
    implementation(libs.work)
    implementation(libs.billing)
    androidTestImplementation(testFixtures(project(":core")))
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.test)
    // Compose still brings Espresso 3.5; API 37 needs the public InputManager lookup.
    androidTestImplementation(libs.espresso)
    // MapLibre supplies OkHttp at runtime; the test hooks its client to delay one style response.
    androidTestCompileOnly("com.squareup.okhttp3:okhttp:4.12.0") { isTransitive = false }
    androidTestImplementation(libs.uiautomator)
    androidTestImplementation(libs.test.runner)
    androidTestImplementation(libs.test.junit)
    debugImplementation(libs.compose.test.manifest)
}

tasks.register("checkStudioSources") {
    group = "verification"
    description = "Resolve published source variants for the app and its debug tests."
    val classpaths = listOf(
        "debugCompileClasspath", "debugRuntimeClasspath",
        "debugUnitTestCompileClasspath", "debugUnitTestRuntimeClasspath",
        "debugAndroidTestCompileClasspath", "debugAndroidTestRuntimeClasspath",
    )
    for (classpath in classpaths) {
        val sources = configurations.getByName(classpath).incoming.artifactView {
            withVariantReselection()
            componentFilter { it is ModuleComponentIdentifier }
            attributes {
                attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.DOCUMENTATION))
                attribute(DocsType.DOCS_TYPE_ATTRIBUTE, objects.named(DocsType.SOURCES))
                attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
            }
        }
        inputs.files(sources.files)
    }
    doLast { logger.lifecycle("Verified ${inputs.files.files.size} dependency source archives.") }
}

// Lint's NewApi check reads only Android modules, so the JVM code the app ships from :core and the vendored builds is
// checked here against the same API database (#288).
val checkApiLevel = tasks.register<Exec>("checkApiLevel") {
    group = "verification"
    description = "Check that the app's JVM modules call no platform API Android lacks at minSdk."
    val minSdk = android.defaultConfig.minSdk!!
    val apiVersions = androidComponents.sdkComponents.sdkDirectory.map {
        it.file("platforms/android-${android.compileSdk}.0/data/api-versions.xml")
    }
    fun jars(filter: (ComponentIdentifier) -> Boolean) = configurations.getByName("releaseRuntimeClasspath").incoming.artifactView {
        componentFilter(filter)
        attributes { attribute(Attribute.of("artifactType", String::class.java), "jar") }
    }.files
    // :core and the included builds are checked; the libraries only supply the supertypes and classes they define.
    val checked = jars { it is ProjectComponentIdentifier }
    val libraries = jars { it !is ProjectComponentIdentifier }
    val checker = rootProject.file("scripts/check-api-level.py")
    val stamp = layout.buildDirectory.file("checkApiLevel/checked")
    inputs.files(checked, libraries, checker)
    // files(), not file(): Gradle would refuse a missing file before doFirst can name the platform to install.
    inputs.files(apiVersions)
    inputs.property("minSdk", minSdk)
    outputs.file(stamp)
    executable = providers.gradleProperty("pythonExecutable").getOrElse("python3")
    argumentProviders.add(CommandLineArgumentProvider {
        listOf(checker.path, minSdk.toString(), apiVersions.get().asFile.path) + checked.files.map { it.path } +
            "--classpath" + libraries.files.map { it.path }
    })
    doFirst {
        if (!apiVersions.get().asFile.isFile) throw GradleException(
            "No API database at ${apiVersions.get().asFile}; install the SDK platform for compileSdk ${android.compileSdk}.")
    }
    doLast { stamp.get().asFile.writeText("ok\n") }
}

val currentIndexDir = layout.buildDirectory.dir("generated/currentIndex/assets")
val generateCurrentIndex = tasks.register<Exec>("generateCurrentIndex") {
    val catalog = file("src/main/assets/slackwater/currents.json")
    val generator = rootProject.file("scripts/index-currents.py")
    val index = currentIndexDir.get().file("slackwater/current-index.tsv").asFile
    inputs.files(catalog, generator)
    outputs.file(index)
    commandLine(providers.gradleProperty("pythonExecutable").getOrElse("python3"), generator, catalog, index)
}
android.sourceSets.getByName("main").assets.srcDir(currentIndexDir.get().asFile)
tasks.named("preBuild").configure { dependsOn(generateCurrentIndex) }
