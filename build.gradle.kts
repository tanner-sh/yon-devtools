import org.gradle.api.tasks.compile.JavaCompile
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("java")
    kotlin("jvm") version "2.3.20"
    id("org.jetbrains.intellij.platform") version "2.18.1"
}

group = "com.tanner"
version = "2.0.0-SNAPSHOT"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
        apiVersion = KotlinVersion.KOTLIN_1_9
        languageVersion = KotlinVersion.KOTLIN_2_1
        jvmDefault = JvmDefaultMode.NO_COMPATIBILITY
    }
}

dependencies {
    intellijPlatform {
        intellijIdeaCommunity("2024.2.4")
        bundledPlugin("com.intellij.java")
        bundledPlugin("org.jetbrains.idea.maven")
        testFramework(TestFrameworkType.Platform)
    }

    implementation("com.github.librepdf:openpdf:3.0.5")
    implementation("commons-io:commons-io:2.22.0")
    implementation("org.apache.commons:commons-lang3:3.20.0")
    implementation("org.yaml:snakeyaml:2.6")

    testImplementation("junit:junit:4.13.2")
}

intellijPlatform {
    pluginConfiguration {
        version = project.version.toString()
        ideaVersion {
            sinceBuild = "242"
            untilBuild = provider { null }
        }
        changeNotes = """
            <h3>2.0.0-SNAPSHOT</h3>
            <ul>
                <li>产品正式升级更名为 <b>Yon DevTools</b>，统一覆盖传统 UAP / NC6x / NCC 与 YonBIP 旗舰版双栈研发场景。</li>
                <li>Java 基线升级到 21，最低支持 IntelliJ IDEA 2024.2。</li>
                <li>基于 Kotlin UI DSL v2 全面重构插件 UI，移除旧版 Swing .form 与原生文件选择器，对齐 IDEA 原生交互规范。</li>
                <li>集成配置接入 IDE Settings (Tools -> Yon DevTools)，整合底部 Yon DevTools 多标签工具窗口（日志监控 + 多语编辑器直跳检索），并将 Action 搜索接入 Search Everywhere。</li>
                <li>升级构建体系、PDF、数据库与配置解析依赖，全面适配浅色/暗色主题图标与非阻塞气泡通知。</li>
                <li>新增 YonBIP 旗舰版全流程原生支持（零全局环境污染、零外部 SDK 提取）：项目级 Maven/npm 依赖托管、本地 YMS 微服务部署与 Debug、独立 Chrome CDP 自动注入 RDBGA 联调、平台脚本下载抽取及 YPR 安装盘/QP 补丁构建中心。</li>
            </ul>
        """.trimIndent()
    }

    pluginVerification {
        ides {
            create(IntelliJPlatformType.IntellijIdeaCommunity, "2024.2.4")
            create(IntelliJPlatformType.IntellijIdeaCommunity, "2025.1.7")
            create(IntelliJPlatformType.IntellijIdea, "2026.2.0.1")
        }
    }

    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }

    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 21
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:deprecation", "-Xlint:unchecked"))
}

tasks.withType<Test>().configureEach {
    javaLauncher = javaToolchains.launcherFor {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

tasks.named("build") {
    dependsOn(tasks.named("buildPlugin"))
}
