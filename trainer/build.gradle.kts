plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
  namespace = "com.example.trainer"; compileSdk = 34
  defaultConfig { applicationId = "com.example.trainer"; minSdk = 29; targetSdk = 34; versionCode = 1; versionName = "1.0" }
  compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
  kotlinOptions { jvmTarget = "17" }
}
dependencies {
  implementation("com.google.mediapipe:tasks-vision:0.10.14")
  implementation("androidx.activity:activity-ktx:1.9.0")
}
