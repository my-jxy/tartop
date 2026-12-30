pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }
apply(from = "vendor/liquiddroid/liquiddroid.settings.gradle")
rootProject.name = "picklestatus"
include(":app")
