plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.orbittv.app"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.orbittv.app"
        minSdk = 24
        targetSdk = 34
        val ciVersionCode = (project.findProperty("appVersionCode") as String?)?.toIntOrNull() ?: 1
        versionCode = ciVersionCode
        versionName = "1.0.$ciVersionCode"
    }
    signingConfigs {
        getByName("debug") {
            // بدون هاد، كل بناء على GitHub Actions يوقّع بمفتاح debug عشوائي
            // مختلف (لأنه كل مرة فيه جهاز افتراضي جديد)، فتثبيت نسخة جديدة
            // فوق القديمة يفشل برسالة "App not installed" (توقيع مش متطابق).
            // هيك منثبّت نفس المفتاح بكل نسخة، فالتحديث من داخل التطبيق يشتغل.
            storeFile = file("../keystore/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
    // لازم نفعّلها صراحة: AGP 8+ بيعطّل توليد BuildConfig افتراضيًا. محتاجينها
    // عشان ميزة "فحص التحديثات" (راجع checkForUpdate بـMainActivity.kt) تقارن
    // BuildConfig.VERSION_CODE الحالي مع رقم آخر Release على GitHub.
    buildFeatures {
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += "-Xskip-metadata-version-check"
    }
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    // لتخزين بيانات تسجيل دخول Xtream (سيرفر/يوزر/باسورد) مشفّرة على الجهاز —
    // نفس الأسلوب المثبت بمشاريع سابقة، مكتوب من جديد هون
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    // مشغّل فيديو حقيقي (ExoPlayer عبر Media3) — يدعم MPEG-TS (الصيغة الأشيع
    // بسيرفرات Xtream لايف) أصلًا بدون مكتبة إضافية، وHLS (m3u8) عبر الموديول
    // المخصّص. PlayerView (media3-ui) بدون أي تحكمات افتراضية ظاهرة — التحكم
    // كله من واجهتنا نفسها بالـD-pad، مش من شريط تحكم ExoPlayer الجاهز.
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.ui)
    // محرك تشغيل ثاني مدمج (VLC الرسمية) — طلب صريح من المستخدم بعد ما شاف
    // تطبيق مرجعي (Plex) بيدمج VLC/MPV جوا نفس التطبيق بدل الاعتماد على
    // تطبيق خارجي منفصل. libvlc-all تدعم كل أنواع الصوت/الفيديو (AC3/EAC3
    // وغيرها) عبر FFmpeg داخلي، وهاد بالضبط سبب مشكلة الصوت الناقص بـExoPlayer
    // على بعض الأجهزة. راجع MainActivity.kt (ensureVlcPlayer) للتنفيذ الفعلي.
    implementation("org.videolan.android:libvlc-all:3.7.6")
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}

tasks.configureEach {
    if (name.endsWith("AarMetadata")) enabled = false
}
