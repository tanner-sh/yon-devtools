# Yon DevTools

一款面向 **UAP / NC65 / NC6x / NCC** 与 **YonBIP 旗舰版** 双栈研发场景的 IntelliJ IDEA 效率插件（原名 `uap-dev`），基于 Gradle 构建。

> 注：本插件为第三方开源社区开发辅助工具，非用友官方出品。

## 核心能力

### 1. 传统 UAP / NC6x / NCC 开发
- 创建或将现有工程目录转换为标准 UAP 模块与业务组件，自动绑定类路径依赖
- 项目级保存 NC Home、数据源配置与启动模块设置（`Settings -> Tools -> Yon DevTools`）
- 一键生成服务端（Server）与 Swing 客户端（Client）调试运行配置
- UPM 文件与前端鉴权 / Action XML 配置一键同步到 NC Home
- 快速打开 NC Home、启动 `sysConfig`、清理本地重量端缓存（`NCCACHE`）
- 预置 SQL 脚本导出与数据库表结构数据字典导出（支持 Markdown / PDF / HTML）。PDF 使用 IDE 内置 JCEF 渲染。若 JCEF 不可用，可按提示导出 HTML，再用浏览器打印为 PDF。
- `Search Everywhere` 检索 NCC Action 类直跳源码
- 标准 UAP 补丁包导出
- 底部 `Yon DevTools` 工具窗口：日志实时监控与多语资源包检索直跳

### 2. YonBIP 旗舰版开发（零全局污染）
- 项目级 Maven（`.yon-devtools/maven/settings.xml`）与前端 `.npmrc` 依赖托管及源码同步
- 本地 YMS 微服务一键部署、远端配置与 SSL 证书同步及 IDEA 原生 Debug 调试
- 前端本地开发服务（MDF / YNF `npm run debug/dev`）隔离控制台一键启动
- 独立 Chrome 实例拉起并通过 CDP 自动注入 `rdbga` 路由 Cookie 打开联调工作台
- 旗舰版平台 YonBuilder 引擎脚本、UIMeta 单据模板、元数据组件与预置数据下载抽取
- `product.yaml` 可视化管理及 YPR 安装盘 / QP 补丁构建中心

## 快速开始

- 从 Releases（或本地 `build/distributions/`）获取安装包，在 IntelliJ IDEA 中离线安装
- **UAP / NCC 项目**：在 `Settings -> Tools -> Yon DevTools` 中设置 NC Home 与数据源，新建或右键目录转为 UAP 模块
- **YonBIP 旗舰版项目**：在 `Settings -> Tools -> Yon DevTools -> YonBIP 旗舰版` 中配置工作台地址、AK/SK 与 YMS Home

## 兼容性与构建环境

- **插件 ID**：`com.tanner.yon-devtools`
- **IDE 版本要求**：2.0 起最低支持 IntelliJ IDEA `2024.3`，不设置兼容上限；CI 自动验证覆盖至 `2026.2`
- **构建环境**：JDK 21 + 仓库内置 Gradle Wrapper（`9.6.1`）
- **本地构建与验证**：`./gradlew clean build verifyPlugin`

## 许可证

MIT License，请查看 [LICENSE](LICENSE) 文件获取具体信息。
