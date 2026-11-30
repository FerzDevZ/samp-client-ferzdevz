plugins {
    id("com.android.application")
}

android {
    compileSdk = 36

    namespace = "com.ferzdevzgta.game"

    defaultConfig {
        applicationId = "com.ferzdevzgta.game"
        minSdk = 28
        targetSdk = 36
        // One counter from CI, never a branch-local number: a hotfix branch that reuses the last
        // uploaded code is rejected by Play. BUILD_NUMBER starts at 1, so the offset keeps a CI
        // build above the last hand-uploaded code (4) and leaves local builds at 4.
        versionCode = 10 + (System.getenv("BUILD_NUMBER")?.toIntOrNull() ?: 0)
        versionName = System.getenv("VERSION_NAME") ?: "0.5.5"

        multiDexEnabled = true

        ndk {
            abiFilters.add("arm64-v8a")
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    packaging {
        jniLibs {
            excludes.add("META-INF/*")
        }
        resources {
            excludes.add("META-INF/*")
        }
    }

    ndkVersion = "26.2.11394342"

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            // Pinned: docs/BUILD.md records that a different cmake usually fails this
            // tree, and AGP otherwise silently uses whatever cmake the SDK ships.
            version = "3.22.1"
        }
    }

    applicationVariants.all {
        outputs.all {
            val apkName = "samp-client-${buildType.name}.apk"
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName = apkName
        }
    }

    // Release signing is optional. All four values come from the environment so no secret ever
    // lands in the tree:
    //   KEYSTORE_PATH, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD
    // AGP rejects a signingConfig whose properties are null, so the config is only created when
    // every variable is present. Otherwise the release variant stays unsigned and a local build
    // with no keystore still works; bin/android-build.sh reports that state and re-signs with the
    // local patcher key, or points at bin/patch-apk.sh for a distributable artifact.
    val keystorePath = System.getenv("KEYSTORE_PATH").orEmpty()
    val keystorePassword = System.getenv("KEYSTORE_PASSWORD").orEmpty()
    val keystoreKeyAlias = System.getenv("KEY_ALIAS").orEmpty()
    val keystoreKeyPassword = System.getenv("KEY_PASSWORD").orEmpty()
    val hasReleaseSigning = listOf(
        keystorePath,
        keystorePassword,
        keystoreKeyAlias,
        keystoreKeyPassword
    ).none { it.isBlank() }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = keystorePassword
                keyAlias = keystoreKeyAlias
                keyPassword = keystoreKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            isDebuggable = true
            isJniDebuggable = true
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            ndk {
                debugSymbolLevel = "FULL"
            }
        }
        release {
            // null when KEYSTORE_* is incomplete: AGP then emits an unsigned APK instead of
            // failing configuration, which is what a local build without secrets needs.
            signingConfig = signingConfigs.findByName("release")

            ndk {
                debugSymbolLevel = "FULL"
            }

            isDebuggable = false
            isJniDebuggable = false
            // R8 stays off on purpose, and this is a decision, not an oversight.
            // libGame.so resolves Java members by name (cpp/samp/java/jniutil.cpp: GetObjectClass +
            // GetMethodID for showLoadingScreen/hideLoadingScreen/setPauseState/showDialog/exitGame/
            // showEditObject/hideEditObject, plus NvAPKFile fields), and the keep rules that cover it
            // were only just written. Turning this on is unverifiable without an Android SDK here:
            // a rename or a stripped reflection target crashes on launch and nowhere else, and the
            // only honest proof is a signed assembleRelease that boots the engine on a device.
            // To flip it: set isMinifyEnabled/isShrinkResources to true, then run
            //   ./gradlew :app:assembleRelease && ./gradlew :app:signingReport
            // and launch the APK on a device before shipping.
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    // A transitive dependency pins kotlin-stdlib-jdk7/jdk8 1.6.21 while the Kotlin 2.2 plugin
    // brings kotlin-stdlib 1.8.22; since 1.8 those artifacts are empty shims merged into
    // kotlin-stdlib, so the two sets define the same classes and the dex merge refuses to build
    // ("Duplicate class kotlin.time.jdk8.DurationConversionsJDK8Kt"). Aligning the three to one
    // version keeps the shims empty and the duplicate-class check quiet.
    configurations.all {
        resolutionStrategy {
            force("org.jetbrains.kotlin:kotlin-stdlib:1.8.22")
            force("org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.8.22")
            force("org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.22")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // Lint used to be off, which is how a broken manifest and a permission nobody uses ship
        // without anyone seeing them. A release build now fails on a lint error.
        // No lint-baseline.xml exists yet: generate it once an SDK is available with
        //   ./gradlew :app:updateLintBaseline
        // and reference it here with baseline = file("lint-baseline.xml") so that pre-existing
        // findings are grandfathered instead of suppressed.
        checkReleaseBuilds = true
        abortOnError = true
        warningsAsErrors = false
    }

    buildFeatures {
        prefab = true
        // Version name is read from generated code instead of copied into a string that drifts.
        buildConfig = true
    }
}

dependencies {
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.jar"))))
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.9.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.navigation:navigation-fragment:2.7.2")
    implementation("androidx.navigation:navigation-ui:2.7.2")
    implementation("androidx.core:core-ktx:1.12.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.1")
    implementation("com.android.volley:volley:1.2.1")
    implementation("com.intuit.sdp:sdp-android:1.1.0")
    implementation("androidx.datastore:datastore-preferences:1.0.0")
    implementation("androidx.datastore:datastore-core:1.0.0")
    implementation("org.ini4j:ini4j:0.5.4")
    implementation("com.github.bumptech.glide:glide:4.15.1")
    annotationProcessor("com.github.bumptech.glide:compiler:4.15.1")
    implementation("androidx.lifecycle:lifecycle-process:2.6.2")
    // Only `import com.joom.paranoid.Obfuscate` is used (five classes). The artifact is a Gradle
    // plugin, never applied in the plugins block, so it is a compile-time annotation jar here and
    // must not be packaged into the APK: compileOnly keeps javac happy and ships nothing.
    compileOnly("com.joom.paranoid:paranoid-gradle-plugin:0.3.14")
    implementation("com.bytedance.android:shadowhook:1.0.10")
    implementation("androidx.multidex:multidex:2.0.1")
    implementation("com.github.amitshekhariitbhu:PRDownloader:1.0.2")
}