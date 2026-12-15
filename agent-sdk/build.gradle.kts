plugins {
    id("elastic.android-library")
}

android {
    namespace = "co.elastic.otel.android"
    buildFeatures.buildConfig = true

    defaultConfig {
        buildConfigField("String", "APM_AGENT_VERSION", "\"${project.version}\"")
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.systemProperty("agent_version", project.version)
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
    ignoredClasses.add("co.elastic.otel.android.BuildConfig")
}

dependencyFloors {
    testUnitTestsAtFloors()
}

dependencies {
    api(project(":agent-api"))
    api(project(":instrumentation:api"))
    implementation(libs.opentelemetry.api.incubator)
    implementation(libs.stagemonitor.configuration)
    implementation(libs.opentelemetry.exporter.otlp)
    implementation(libs.bundles.opentelemetry.semconv)
    implementation(libs.opentelemetry.diskBuffering)
    implementation(libs.opentelemetry.opamp)
    implementation(libs.androidx.annotations)
    implementation(libs.dsl.json)
    implementation(libs.okhttp)
    testImplementation(project(":internal-tools:otel-test-common"))
    testImplementation(libs.wireMock)
    testImplementation(libs.opentelemetry.testing)
    testImplementation(libs.robolectric)
    testImplementation(libs.awaitility)
}
// Robolectric 4.18 removed API 23. Its regression runs on 4.17 in isolation;
// the rest of the suite uses the catalog version, including native-graphics tests.
afterEvaluate {
    val mainTest = tasks.named<Test>("testDebugUnitTest")
    mainTest.configure { exclude("**/Api23ScreenTrackingTest*") }
    val mainRuntime = configurations.getByName("debugUnitTestRuntimeClasspath")
    val api23Runtime = configurations.create("api23UnitTestRuntimeClasspath") {
        isCanBeConsumed = false
        extendsFrom(mainRuntime)
        resolutionStrategy.eachDependency {
            if (requested.group == "org.robolectric" && requested.version?.startsWith("4.") == true) {
                useVersion("4.17")
                because("API 23 screen tracking must run on a supported Robolectric runtime")
            }
        }
    }
    fun <T : Any> copyAttribute(key: Attribute<T>) {
        mainRuntime.attributes.getAttribute(key)?.let { api23Runtime.attributes.attribute(key, it) }
    }
    mainRuntime.attributes.keySet().forEach { copyAttribute(it) }
    fun robolectricJars(configuration: Configuration) = configuration.incoming.artifactView {
        componentFilter { id ->
            id is org.gradle.api.artifacts.component.ModuleComponentIdentifier &&
                id.group == "org.robolectric" && id.version.startsWith("4.")
        }
    }.files
    val api23Test = tasks.register<Test>("testApi23") {
        group = "verification"
        description = "Tests screen tracking on the minimum supported Android API."
        val main = mainTest.get()
        testClassesDirs = main.testClassesDirs
        classpath = (main.classpath - robolectricJars(mainRuntime)) + robolectricJars(api23Runtime)
        systemProperties(main.systemProperties)
        jvmArgs(main.jvmArgs ?: emptyList<String>())
        maxHeapSize = main.maxHeapSize
        filter { includeTestsMatching("*.Api23ScreenTrackingTest") }
    }
    tasks.named("check") { dependsOn(api23Test) }
}
