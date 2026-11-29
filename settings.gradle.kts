pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Shevery publishes its API straight from the maven branch of the repo.
        maven {
            url = uri("https://raw.githubusercontent.com/HmnDev-Tech/Shevery-API/maven")
            content {
                includeGroup("com.hamondev.shevery.api")
            }
        }
    }
}

rootProject.name = "cameralogger"
include(":app")
