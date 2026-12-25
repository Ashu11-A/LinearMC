pluginManagement {
	repositories {
		gradlePluginPortal()
		maven("https://maven.canvasmc.io/public")
		maven("https://repo.papermc.io/repository/maven-public/")
	}
}
rootProject.name = "adapter"
includeBuild("../core")
