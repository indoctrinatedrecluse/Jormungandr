plugins {
    kotlin("jvm")
    id("org.jetbrains.intellij.platform.module")
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        intellijIdeaCommunity(providers.gradleProperty("platformVersion"))
    }

    implementation(project(":modules:extension-core"))
    implementation(project(":modules:dataframe-viewer"))
    implementation("org.xerial:sqlite-jdbc:3.47.1.0")
    implementation("org.duckdb:duckdb_jdbc:1.1.3")
    implementation("org.mongodb:mongodb-driver-sync:5.2.1")
    implementation("org.apache.kafka:kafka-clients:3.8.1")
    implementation("com.google.code.gson:gson:2.11.0")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
