plugins { id("com.android.application") }

// Test only: a split-tunnel VPN that, like Tailscale, does not let apps go around it.
android {
    namespace = "app.floorplan.fakevpn"
    compileSdk = 37
    defaultConfig { applicationId = "app.floorplan.fakevpn"; minSdk = 29; targetSdk = 36; versionCode = 1; versionName = "1" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
