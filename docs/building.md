# 构建 PikPak-Droid

## 本地构建

准备 JDK 21、Android SDK Platform 37.1 和 Build Tools 36.0.0。首次下载 One UI 依赖时，将 GitHub Packages 用户名和具有 `read:packages` 权限的令牌分别设为 `ONEUI_MAVEN_USER` 和 `ONEUI_MAVEN_TOKEN`。

```sh
./gradlew :app:assembleDebug
```

默认 APK 输出到 `app/build/outputs/apk/debug/app-debug.apk`。仓库内附带的 ARM64 核心版本和 SHA-256 记录在[核心清单](../core/bundled/manifest.json)中。当前内置 Core 基于 0.0.69，另含[影视库文件树批量读取与增量同步](library-index.md)。清单记录的是本次构建的本地提交。要从公开源码还原同一份 Android 核心代码，请检出 [pikpaktui 1be21d9](https://github.com/Bengerthelorf/pikpaktui/commit/1be21d94d0271bc211a3c50486488cd498f099aa)，在其根目录用 `git apply` 应用[源码差异](../core/bundled/media-index-source.patch)。该公开提交还包含额外的测试和文档，不影响核心编译。

主题、控件复用和交互约定见[界面规范](design.md)。

## 弹幕配置

默认编入弹幕模块。传入 `-PDANMAKU_ENABLED=false` 可在构建时完整排除该模块。搜索和弹幕响应按账号、服务和请求内容缓存 6 小时，合计最多 32 MiB。

发布者在构建时提供弹弹play 应用凭据。CI 可设置 `DANDANPLAY_APP_ID` 和 `DANDANPLAY_APP_SECRET`。本地构建也可在 Gradle 用户目录的 `pikpak-droid/dandanplay.json` 中保存 `appId` 和 `appSecret` 两个字段。环境变量优先。凭据应保存在源码库之外，打包后仍可从 APK 提取。播放器优先使用包内凭据，缺少时兼容旧开发版的单机配置。自行构建且未配置凭据时，可使用 XML 和兼容服务。[开发者中心](https://dev.dandanplay.com/) · [官方接入文档](https://doc.dandanplay.com/open/)

## TMDB 配置

GitHub Actions 发布构建要求仓库 Secret `TMDB_API_READ_TOKEN`。本地可用同名环境变量提供 API Read Access Token，填写令牌本身并省略 `Bearer` 前缀。留空的自建包可浏览本地库，也可从影视库首页「⋯」里的「在线影视资料」配置。随包提供令牌时使用应用凭据，同一菜单可关闭联网和清除资料缓存。打包后的凭据可从 APK 提取。 [TMDB 应用认证](https://developer.themoviedb.org/docs/authentication-application)

## 真机测试包

真机测试使用 **PikPak-Droid Test**，包名为 `com.snaix.pikpak.qa`。工作区的 `build-android` 通过 `PIKPAK_DROID_TEST_KEYSTORE` 选择固定的测试签名。后续使用同一测试密钥签出的 APK 覆盖安装，以保留测试版数据。

## 自动打包

推送到 `master`、推送 `v*` 标签或在 [Android APK](https://github.com/Bengerthelorf/pikpak-droid/actions/workflows/android.yml) 手动运行即可打包。下载名称含 **arm64-signed** 的产物，内含可安装的 APK 和 SHA-256 校验文件，保留 14 天。流程不会自动发布 GitHub Release。公开仓库的构建产物也可被下载。

构建读取仓库 Secrets 中的 `DANDANPLAY_APP_ID`、`DANDANPLAY_APP_SECRET` 和 `TMDB_API_READ_TOKEN`，缺失时停止。One UI 依赖默认使用本次运行的只读 GitHub Packages 权限。独立的签名任务使用 `android-signing` 环境中的 `ANDROID_KEYSTORE_BASE64`（PKCS12，别名 `pikpak`）和 `ANDROID_KEYSTORE_PASSWORD`。仅允许主分支和版本标签使用此环境。打包检查内置 Core、应用凭据、APK 对齐和签名证书与 0.1.0 的一致性。

小组件预览使用《异形：夺命舰》（2024）的[无字海报](https://image.tmdb.org/t/p/original/f5asi2R1GykmSbY8dH08F7u8fHw.jpg)，图片来自 [TMDB](https://www.themoviedb.org/movie/945961)，版权归原权利人。示例播放时间为固定值。
