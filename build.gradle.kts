import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.language.jvm.tasks.ProcessResources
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

val releaseVersion = providers.gradleProperty("pluginVersion")
    .map { it.trim() }
    .orNull
    ?.takeIf { it.isNotEmpty() }

val releaseChangeNotes = providers.gradleProperty("pluginChangeNotesFile")
    .map { it.trim() }
    .orNull
    ?.takeIf { it.isNotEmpty() }
    ?.let { file(it).takeIf { f -> f.isFile }?.readText(Charsets.UTF_8) }

group = "com.tanner"
version = releaseVersion ?: "2.0.0"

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
        // IntelliJ 2024.3 (sinceBuild 243) bundles Kotlin stdlib 2.0.21; never call stdlib APIs newer than 2.0.
        apiVersion = KotlinVersion.KOTLIN_2_0
        languageVersion = KotlinVersion.KOTLIN_2_1
        jvmDefault = JvmDefaultMode.NO_COMPATIBILITY
    }
}

val uapRuntimeStubs = sourceSets.create("uapRuntimeStubs") {
    java.setSrcDirs(listOf("src/uapRuntimeStubs/java"))
}

val uapRuntime = sourceSets.create("uapRuntime") {
    java.setSrcDirs(listOf("src/uapRuntime/java"))
    compileClasspath += uapRuntimeStubs.output
}

val uapRuntimeJar = tasks.register<Jar>("uapRuntimeJar") {
    archiveBaseName.set("uap-debug-runtime")
    archiveVersion.set("")
    from(uapRuntime.output)
    exclude("META-INF/plugin.xml")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

dependencies {
    intellijPlatform {
        intellijIdeaCommunity("2024.3.6")
        bundledPlugin("com.intellij.java")
        bundledPlugin("org.jetbrains.idea.maven")
        testFramework(TestFrameworkType.Platform)
    }

    testImplementation("junit:junit:4.13.2")
    testImplementation(uapRuntime.output)
    testImplementation(uapRuntimeStubs.output)
}

intellijPlatform {
    pluginConfiguration {
        version = project.version.toString()
        ideaVersion {
            sinceBuild = "243"
            untilBuild = provider { null }
        }
        changeNotes = releaseChangeNotes ?: """
            <h3>2.0.0</h3>
            <ul>
                <li>Rebranded as <b>Yon DevTools</b>, unifying classic UAP / NC6x / NCC and YonBIP Flagship Edition workflows.</li>
                <li>Upgraded baseline to Java 21 and IntelliJ IDEA 2024.3+ (no upper bound).</li>
                <li>Rebuilt plugin UI with Kotlin UI DSL v2, integrated settings under <i>Settings -&gt; Tools -&gt; Yon DevTools</i>, added the multi-tab bottom tool window (log watcher + i18n search), and wired Action search into Search Everywhere.</li>
                <li>Removed bundled third-party runtime JARs and fonts; switched data dictionary PDF export to IDE built-in JCEF rendering (package size ~1 MB).</li>
                <li>Added native YonBIP Flagship Edition support: project-scoped Maven/npm dependency management, local YMS microservice deployment &amp; debugging, isolated Chrome CDP debugging with automatic RDBGA injection, platform script download, and YPR/QP build center.</li>
            </ul>
            <h4>中文更新说明</h4>
            <ul>
                <li>产品正式升级更名为 <b>Yon DevTools</b>，统一覆盖传统 UAP / NC6x / NCC 与 YonBIP 旗舰版双栈研发场景。</li>
                <li>Java 基线升级到 21，最低支持 IntelliJ IDEA 2024.3。</li>
                <li>基于 Kotlin UI DSL v2 全面重构插件 UI，移除旧版 Swing .form 与原生文件选择器，对齐 IDEA 原生交互规范。</li>
                <li>集成配置接入 IDE Settings (Tools -&gt; Yon DevTools)，整合底部 Yon DevTools 多标签工具窗口（日志监控 + 多语编辑器直跳检索），并将 Action 搜索接入 Search Everywhere。</li>
                <li>移除全部外部运行时第三方 JAR 与内置字体包，基于 IDEA 内置 JCEF 渲染导出数据字典 PDF，安装包体积缩减至 ~1 MB。</li>
                <li>新增 YonBIP 旗舰版全流程原生支持（零全局环境污染、零外部 SDK 提取）：项目级 Maven/npm 依赖托管、本地 YMS 微服务部署与 Debug、独立 Chrome CDP 自动注入 RDBGA 联调、平台脚本下载抽取及 YPR 安装盘/QP 补丁构建中心。</li>
            </ul>
        """.trimIndent()
    }

    pluginVerification {
        ides {
            create(IntelliJPlatformType.IntellijIdeaCommunity, "2024.3.6")
            create(IntelliJPlatformType.IntellijIdeaCommunity, "2025.1.7")
            create(IntelliJPlatformType.IntellijIdea, "2026.2.0.1")
        }
    }

    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN").map { it.takeIf(String::isNotBlank) }
        privateKey = providers.environmentVariable("PRIVATE_KEY").map { it.takeIf(String::isNotBlank) }
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD").map { it.takeIf(String::isNotBlank) }
    }

    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN").map { it.takeIf(String::isNotBlank) }
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 21
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:deprecation", "-Xlint:unchecked"))
}

tasks.named<JavaCompile>("compileUapRuntimeStubsJava") {
    options.release = 8
    options.compilerArgs.add("-Xlint:-options")
}

tasks.named<JavaCompile>("compileUapRuntimeJava") {
    options.release = 8
    options.compilerArgs.add("-Xlint:-options")
}

tasks.named<ProcessResources>("processResources") {
    dependsOn(uapRuntimeJar)
    from(uapRuntimeJar) {
        into("runtime")
    }
}

tasks.withType<Test>().configureEach {
    javaLauncher = javaToolchains.launcherFor {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

tasks.named("build") {
    dependsOn(tasks.named("buildPlugin"))
}
