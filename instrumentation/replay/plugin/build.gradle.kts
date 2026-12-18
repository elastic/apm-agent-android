plugins {
    id("elastic.instrumentation-plugin")
}

elasticBuildConfig {
    libraryUri()
}

elasticInstrumentationPlugins {
    create {
        implementationClass = "co.elastic.otel.android.replay.ReplayInstrumentationPlugin"
        displayName = "Elastic OTel Android instrumentation for mobile session replay (POC)"
    }
}
