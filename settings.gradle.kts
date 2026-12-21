pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google { content { includeGroupByRegex("androidx\\..*"); includeGroupByRegex("com\\.android.*") } }
    }
}
rootProject.name = "coda-windows"
