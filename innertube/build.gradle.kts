plugins {
    alias(libs.plugins.kotlin.jvm)
}

tasks.jar {
    enabled = true
}

dependencies {
    implementation(files("libs/innertube.jar"))
}
