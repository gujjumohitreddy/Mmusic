plugins {
    kotlin("jvm")
}

tasks.jar {
    enabled = true
}

dependencies {
    implementation(files("libs/kugou.jar"))
}
