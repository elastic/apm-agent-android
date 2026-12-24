plugins {
    id("elastic.instrumentation-library")
}

android {
    namespace = "co.elastic.otel.android.instrumentation.replay"

    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                // Required by Robolectric 4.17+ on JDK 17+
                it.jvmArgs(
                    "--add-opens=java.base/java.lang=ALL-UNNAMED",
                    "--add-opens=java.base/java.util=ALL-UNNAMED",
                    "--add-opens=java.base/java.io=ALL-UNNAMED",
                    "--add-opens=java.base/java.net=ALL-UNNAMED",
                    "--add-opens=java.base/java.security=ALL-UNNAMED",
                    "--add-opens=java.base/java.text=ALL-UNNAMED",
                    "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
                    "--add-opens=java.desktop/java.awt.font=ALL-UNNAMED",
                    "--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
                )
            }
        }
    }
}

apiValidation {
    ignoredClasses.add("co.elastic.otel.android.instrumentation.replay.BuildConfig")
}

dependencies {
    compileOnly(libs.androidx.annotations)
    compileOnly(instrumentation.androidx.compose.ui)
    compileOnly(instrumentation.androidx.fragment)

    testImplementation(libs.androidx.annotations)
    testImplementation(instrumentation.androidx.compose.ui)
    testImplementation(instrumentation.androidx.compose.foundation)
    testImplementation(instrumentation.androidx.fragment)
    testImplementation(libs.robolectric)
    testImplementation(libs.opentelemetry.sdk)
    testImplementation(libs.opentelemetry.testing)
    testImplementation(project(":internal-tools:otel-test-common"))
}
