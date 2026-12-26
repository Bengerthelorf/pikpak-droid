# 构建 PikPak-Droid

## 本地构建

准备 JDK 21、Android SDK Platform 37.1、Build Tools 36.0.0、Android NDK r27d（`27.3.13750724`）、Python 3.10+ 和 Go 1.27.5。首次下载 One UI 依赖时，将 GitHub Packages 用户名和具有 `read:packages` 权限的令牌分别设为 `ONEUI_MAVEN_USER` 和 `ONEUI_MAVEN_TOKEN`。

```sh
./gradlew :app:assembleDebug
```

默认 APK 输出到 `app/build/outputs/apk/debug/app-debug.apk`。构建无需下载或编译 Core。运行时由应用从 [pikpaktui 最新稳定版](https://github.com/Bengerthelorf/pikpaktui/releases/latest) 获取 `pikpaktui-android-arm64-v8a-api1.so`，核对发布文件的 SHA-256 和 JNI 接口后保存在应用私有目录。首次运行需要能访问 GitHub 的 Android ARM64 设备。

Gradle 在 `:app:buildMetaTube` 中交叉编译 ARM64 版 [MetaTube SDK Go](../metadata-go/go.mod)。`ANDROID_NDK_HOME` 应指向上述 NDK。首次构建需要下载锁定版本的 Go 模块，缓存默认在 Gradle 用户目录的 `pikpak-metadata` 下，也可以设置 `PIKPAK_METADATA_GO_HOME`。模块已缓存时可以离线构建。构建脚本只修改生成目录里的 SDK 副本，并将依赖许可随包附上。MetaTube 库和运行时下载的 PikPak Core 各自独立。

主题、控件复用和交互约定见[界面规范](design.md)。

## 弹幕配置

所有构建都包含弹幕。可在播放器中开启或关闭显示。搜索和弹幕响应按账号、服务和请求内容缓存 6 小时，合计最多 32 MiB。

发布者在构建时提供弹弹play 应用凭据。CI 可设置 `DANDANPLAY_APP_ID` 和 `DANDANPLAY_APP_SECRET`。本地构建也可在 Gradle 用户目录的 `pikpak-droid/dandanplay.json` 中保存 `appId` 和 `appSecret` 两个字段。环境变量优先。凭据应保存在源码库之外，打包后仍可从 APK 提取。播放器优先使用包内凭据，缺少时兼容旧开发版的单机配置。自行构建且未配置凭据时，可使用 XML 和兼容服务。[开发者中心](https://dev.dandanplay.com/) · [官方接入文档](https://doc.dandanplay.com/open/)

## TMDB 配置

GitHub Actions 发布构建要求仓库 Secret `TMDB_API_READ_TOKEN`。本地可用同名环境变量提供 API Read Access Token，填写令牌本身并省略 `Bearer` 前缀。留空的自建包可浏览本地库，也可从影视库首页「⋯」里的「在线影视资料」配置。随包提供令牌时使用应用凭据，同一菜单可关闭联网和清除资料缓存。打包后的凭据可从 APK 提取。 [TMDB 应用认证](https://developer.themoviedb.org/docs/authentication-application)

## 真机测试包

真机测试使用 **PikPak-Droid Test**，包名为 `com.snaix.pikpak.qa`。工作区的 `build-android` 通过 `PIKPAK_DROID_TEST_KEYSTORE` 选择固定的测试签名。后续使用同一测试密钥签出的 APK 覆盖安装，以保留测试版数据。

## 测试与主题验证

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease
python3 .github/check-theme.py --qa --aapt2 "$ANDROID_HOME/build-tools/36.0.0/aapt2" app/build/outputs/apk/debug/app-debug.apk
python3 .github/check-theme.py --aapt2 "$ANDROID_HOME/build-tools/36.0.0/aapt2" app/build/outputs/apk/release/app-release-unsigned.apk
```

检查脚本读取 APK 中的 Manifest、资源表和编译后的 XML，核对目标包名和 SESL 声明。更新版本时同步检查 [正式版](../app/src/main/res/xml/oneui_theme_meta.xml) 和 [Test](../app/src/debug/res/xml/oneui_theme_meta.xml) 的版本标记。Release 会缩短资源文件名，不能按 APK 内的文件路径判断主题是否存在。保留 [资源压缩规则](../app/src/main/res/raw/pikpak_theme_keep.xml)，因为系统通过字符串名称查找这份 XML。

在独立 ARM64 测试设备上运行 `./gradlew :app:connectedDebugAndroidTest`，检查日夜配色、主按钮对比度、跨进程状态、账号切换、密码遮罩、系统文件选择器草稿、播放路由和列表复用。CI 执行 JVM 测试并编译仪器测试，真机交互仍需单独验证。

`MobileUxTest` 用隔离缓存和测试数据检查本机来源注册、授权隔离、剧照解析、索引吸附及文件夹内容变更，无需访问用户的文件或第三方资料站点。

`DriveBackMotionTest` 需要竖屏、可见的应用窗口和已启用的系统动画。它加载实际云盘布局，用两组独立的本机测试数据验证两侧返回、取消、动画中断和确认。检查实际绘制的进度条和路径栏，并在动画中逐帧核对标题、路径、列表和缩略图的位置。默认在测试进程打开设置窗口。对由真机控制器负责打开窗口的测试，可传入 `-e waitForSettings true`，收到 `waiting_for_settings` 后在 60 秒内进入 Test 的设置页。测试不更改系统显示或锁屏选项。系统手势的识别和触感需另行体验。

## 自动打包

推送到 `master`、推送 `v*` 标签或在 [Android APK](https://github.com/Bengerthelorf/pikpak-droid/actions/workflows/android.yml) 手动运行即可打包。下载名称含 **arm64-signed** 的产物，内含可安装的 APK 和 SHA-256 校验文件，保留 14 天。流程不会自动发布 GitHub Release。公开仓库的构建产物也可被下载。

构建读取仓库 Secrets 中的 `DANDANPLAY_APP_ID`、`DANDANPLAY_APP_SECRET` 和 `TMDB_API_READ_TOKEN`，缺失时停止。One UI 依赖默认使用本次运行的只读 GitHub Packages 权限。独立的签名任务使用 `android-signing` 环境中的 `ANDROID_KEYSTORE_BASE64`（PKCS12，别名 `pikpak`）和 `ANDROID_KEYSTORE_PASSWORD`。仅允许主分支和版本标签使用此环境。打包时检查 APK 未包含 Core，并核对应用凭据、APK 对齐及签名证书。签名证书须与 0.1.0 一致。

小组件预览使用《异形：夺命舰》（2024）的[无字海报](https://image.tmdb.org/t/p/original/f5asi2R1GykmSbY8dH08F7u8fHw.jpg)，图片来自 [TMDB](https://www.themoviedb.org/movie/945961)，版权归原权利人。示例播放时间为固定值。
