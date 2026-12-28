plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
}

val aegisVersionCode = providers.gradleProperty("aegisVersionCode")
  .map(String::toInt)
  .orElse(10000)
  .get()
val aegisVersionName = providers.gradleProperty("aegisVersionName")
  .orElse("1.0.0")
  .get()
val aegisSplitApks = providers.gradleProperty("aegisSplitApks")
  .map(String::toBoolean)
  .orElse(false)
  .get()

val releaseKeystorePath = System.getenv("ANDROID_KEYSTORE_PATH")
val releaseKeystorePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
val releaseKeyAlias = System.getenv("ANDROID_KEY_ALIAS")
val releaseKeyPassword = System.getenv("ANDROID_KEY_PASSWORD")
val hasReleaseSigning = !releaseKeystorePath.isNullOrBlank() &&
  file(releaseKeystorePath).isFile &&
  !releaseKeystorePassword.isNullOrBlank() &&
  !releaseKeyAlias.isNullOrBlank() &&
  !releaseKeyPassword.isNullOrBlank()

android {
  namespace = "io.github.beingnoability.aegisbox"
  compileSdk {
    version = release(37) {
      minorApiLevel = 1
    }
  }
  ndkVersion = "28.2.13676358"

  defaultConfig {
    applicationId = "io.github.beingnoability.aegisbox"
    minSdk = 33
    targetSdk = 35
    versionCode = aegisVersionCode
    versionName = aegisVersionName
    manifestPlaceholders["appLabel"] = "AegisBox"

    if (!aegisSplitApks) {
      ndk {
        abiFilters += listOf("arm64-v8a", "x86_64")
      }
    }
    externalNativeBuild {
      cmake {
        arguments += listOf("-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
      }
    }
  }

  if (aegisSplitApks) {
    splits {
      abi {
        isEnable = true
        reset()
        include("arm64-v8a", "x86_64")
        isUniversalApk = true
      }
    }
  }

  externalNativeBuild {
    cmake {
      path = file("src/main/cpp/CMakeLists.txt")
      version = "3.31.6"
    }
  }

  signingConfigs {
    if (hasReleaseSigning) {
      create("release") {
        storeFile = file(releaseKeystorePath!!)
        storePassword = releaseKeystorePassword
        keyAlias = releaseKeyAlias
        keyPassword = releaseKeyPassword
        enableV1Signing = false
        enableV2Signing = true
        enableV3Signing = true
      }
    }
  }

  flavorDimensions += "distribution"
  productFlavors {
    create("standard") {
      dimension = "distribution"
      isDefault = true
    }
    create("github") {
      dimension = "distribution"
      applicationIdSuffix = ".github"
    }
  }

  buildTypes {
    debug {
      applicationIdSuffix = ".debug"
      versionNameSuffix = "-debug"
      manifestPlaceholders["appLabel"] = "AegisBox Debug"
    }
    release {
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      if (hasReleaseSigning) {
        signingConfig = signingConfigs.getByName("release")
      }
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  buildFeatures {
    compose = true
    aidl = false
    buildConfig = true
    shaders = false
  }

  testOptions {
    unitTests {
      isIncludeAndroidResources = true
    }
  }

  packaging {
    jniLibs {
      // Required so libaegisd.so, libaegis_init.so, libaegis_sudo.so, libaegis_oci.so,
      // libaegis_presenter.so, libaegis_virgl.so, and libaegis_xlorie.so extract to read-only
      // nativeLibraryDir and vanish 100% tracelessly on APK uninstall.
      useLegacyPackaging = true
    }
    resources {
      excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
  }
}

kotlin {
  jvmToolchain(21)
}

dependencies {
  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)

  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.connectbot.termlib)
  implementation(libs.snakeyaml.engine)
  implementation(libs.kotlinx.serialization.json)

  debugImplementation(libs.androidx.compose.ui.tooling)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  testImplementation(composeBom)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.compose.ui.test.manifest)
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.espresso.core)
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}
