plugins {
    kotlin("jvm")
}

tasks.jar {
    enabled = true
}

dependencies {
    implementation(files("libs/lrclib.jar"))
}
