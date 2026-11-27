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
    }
}

rootProject.name = "Yolo26nLiteRT"
include(":app")
include(":audio")
include(":hrtfdemo")   // 空间音频 SDK 的实验测试壳；现有 :app 保持不动
