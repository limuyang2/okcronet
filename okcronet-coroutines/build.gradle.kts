import java.util.Properties

plugins {
    alias(libs.plugins.androidLibrary)
    `maven-publish`
    signing
}

android {
    namespace = "okcronet.coroutines"
    compileSdk = 34

    defaultConfig {
        minSdk = 21
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlin {
        jvmToolchain(21)
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    api(project(":okcronet"))
    api(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.cronet.api)
    testImplementation(libs.squareup.okio)
}

val versionName = "2.0.1"

afterEvaluate {
    publishing {
        publications.create<MavenPublication>("release") {
            from(components["release"])
            groupId = "io.github.limuyang2"
            artifactId = "okcronet-coroutines"
            version = versionName

            pom {
                name.value("okcronet-coroutines")
                description.value("Kotlin coroutine support for okcronet")
                url.value("https://github.com/limuyang2/okcronet")

                licenses {
                    license {
                        name.value("The MIT License")
                        url.value("https://github.com/limuyang2/okcronet/blob/main/LICENSE")
                    }
                }

                developers {
                    developer {
                        id.value("limuyang2")
                        name.value("limuyang")
                        email.value("limuyang2@hotmail.com")
                    }
                }

                scm {
                    connection.value("scm:git@github.com:limuyang2/okcronet.git")
                    developerConnection.value("scm:git@github.com:limuyang2/okcronet.git")
                    url.value("https://github.com/limuyang2/okcronet")
                }
            }
        }

        repositories {
            maven {
                setUrl("$rootDir/RepoDir")
            }
        }
    }
}

val signingProperties = Properties().apply {
    val localProperties = rootProject.file("local.properties")
    if (localProperties.exists()) localProperties.reader().use { load(it) }
}

gradle.taskGraph.whenReady {
    if (allTasks.any { it is Sign }) {
        for (key in listOf("signing.keyId", "signing.secretKeyRingFile", "signing.password")) {
            project.extra[key] = signingProperties.getProperty(key, "")
        }
    }
}

signing {
    sign(publishing.publications)
}
