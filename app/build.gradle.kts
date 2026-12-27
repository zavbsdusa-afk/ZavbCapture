plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
  namespace = "com.example.sfm"; compileSdk = 34
  defaultConfig {
    applicationId = "com.example.sfm"; minSdk = 29; targetSdk = 34
    versionCode = 1; versionName = "1.0"
    ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    externalNativeBuild { cmake {
      arguments += "-DANDROID_STL=c++_shared"
      cppFlags += listOf("-std=c++17", "-O3", "-ffast-math")
    } }
  }
  buildFeatures { prefab = true; compose = true }
  composeOptions { kotlinCompilerExtensionVersion = "1.5.14" }
  externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
  compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
  kotlinOptions { jvmTarget = "17" }
}
dependencies {
  implementation("com.google.mediapipe:tasks-vision:0.10.14")
  implementation(platform("androidx.compose:compose-bom:2024.06.00"))
  implementation("androidx.compose.material3:material3")
  implementation("androidx.activity:activity-compose:1.9.0")
  implementation("org.opencv:opencv:4.10.0")
  implementation("androidx.activity:activity-ktx:1.9.0")
  listOf("camera2", "lifecycle", "view").forEach { implementation("androidx.camera:camera-$it:1.3.4") }
}
