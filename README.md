<div align="center">

<img src="assets/icon.svg" width="100" height="100" alt="PikPak-Droid 图标">

# PikPak-Droid

采用原生 One UI 界面的第三方 PikPak 安卓客户端。浏览云盘、播放视频，也能从其他应用接收磁力链接。

**[下载 0.1.5 APK](https://github.com/Bengerthelorf/pikpak-droid/releases/download/v0.1.5/PikPak-Droid-0.1.5-arm64.apk)** · [版本说明](https://github.com/Bengerthelorf/pikpak-droid/releases/tag/v0.1.5) · [pikpaktui](https://github.com/Bengerthelorf/pikpaktui)

| 云盘 | 侧边栏 | 播放器 |
| :---: | :---: | :---: |
| <img src="assets/screenshots/drive.png" width="238" alt="云盘的文件夹封面和媒体缩略图"> | <img src="assets/screenshots/drawer.png" width="238" alt="侧边栏中的收藏与存储空间"> | <img src="assets/screenshots/player.png" width="238" alt="视频播放画面与原生播放控件"> |

</div>

## 功能

- **浏览云盘**　切换列表与图标视图，自选文件夹封面，按类型、大小或时间分组。打开子目录后返回，会停在之前浏览的位置。
- **查找文件**　搜索整个云盘或当前文件夹。已缓存的目录会先显示，后台刷新时仍可继续浏览。搜索结果中的文件夹可直接进入真实路径，文件菜单的「查看所在目录」会定位到对应文件。
- **缓存和云盘活动**　分别建立目录缓存和图片缓存，预览缓存会先保存目录结构。「关于」按已缓存文件的创建日期展示活动热力图。
- **应用内更新**　在「关于 → 检查更新」下载新版 APK。应用会显示下载进度，验证 APK 后打开 Android 安装确认。自动检查可在设置中开关。
- **播放视频**　切换画质、音轨和字幕，字幕可从手机或云盘选取。双击左右两侧跳转，下滑收为可拖动的小窗，返回桌面可继续画中画播放。长按画面可临时加速。画质面板分别选择片源和本机处理目标，显示实际运行的模型和尺寸。实拍使用 MuLUT，轻档降低模型处理尺寸，画质档按选定尺寸重建。动画使用 Anime4K CNN。1080p 及以下 SDR 片源可选 2～4 倍运动插帧，输出受屏幕刷新率限制。
- **播放记录**　从侧边栏查看 PikPak 云端记录。内置播放器按文件上报进度，再次打开时读取同账号在其他客户端留下的断点。
- **弹幕**　点播放控件中字幕左边的弹幕图标，即可搜索弹弹play、导入本机 XML 或使用兼容服务。确认搜索后才发送片名和集号。设置与播放器共用弹幕显示选项，包括类型、字号、不透明度、覆盖区域和滚动时间。弹幕会跟随视频进入小窗和系统画中画。[弹弹play 开放弹幕网络](https://www.dandanplay.com)
- **管理传输**　上传文件和文件夹，把云端文件下载到手机，或从其他应用分享磁力链接以建立云下载任务。点进度通知查看详情。本机网络传输显示速率和当前文件的预计剩余时间，云下载显示服务器报告的进度。
- **收藏与分享**　从侧边栏直接打开收藏的文件或目录，创建带提取码的分享，也能浏览别人分享的内容并选择转存。

## 安装

需要 **Android 8.0 或更高版本**与 **ARM64** 设备。下载上方 APK，在手机上打开安装，然后用 PikPak 账号登录。支持简体中文、繁體中文和 English。Android 13 及以上可在系统「应用信息 → 语言」中切换。

## 云盘核心

PikPak-Droid 与 pikpaktui 共用 Rust 核心。打开「设置 → PikPak Core」即可检查并安装核心更新，重启应用后生效。界面和播放器更新随新版 APK 提供。[上游核心版本](https://github.com/Bengerthelorf/pikpaktui/releases)

<details>
<summary>从源码构建</summary>

准备 JDK 21、Android SDK Platform 37.1 和 Build Tools 36.0.0。首次下载 One UI 依赖时，将 GitHub Packages 用户名和具有 <code>read:packages</code> 权限的令牌分别设为 <code>ONEUI_MAVEN_USER</code> 和 <code>ONEUI_MAVEN_TOKEN</code>。

```sh
./gradlew :app:assembleDebug
```

默认编入弹幕模块。传入 <code>-PDANMAKU_ENABLED=false</code> 可在构建时完整排除该模块。搜索和弹幕响应按账号、服务和请求内容缓存 6 小时，合计最多 32 MiB。

发布者在构建时提供弹弹play 应用凭据。CI 可设置 <code>DANDANPLAY_APP_ID</code> 和 <code>DANDANPLAY_APP_SECRET</code>。本地构建也可在 Gradle 用户目录的 <code>pikpak-droid/dandanplay.json</code> 中保存 <code>appId</code> 和 <code>appSecret</code> 两个字段。环境变量优先。凭据应保存在源码库之外，打包后仍可从 APK 提取。播放器优先使用包内凭据，缺少时兼容旧开发版的单机配置。自行构建且未配置凭据时，可使用 XML 和兼容服务。[开发者中心](https://dev.dandanplay.com/) · [官方接入文档](https://doc.dandanplay.com/open/)

0.1.5 内置 pikpaktui Core 0.0.69，支持云端播放记录、画质元数据和传输进度。[Core 0.0.69 发布说明](https://github.com/Bengerthelorf/pikpaktui/releases/tag/v0.0.69)

默认 APK 输出到 <code>app/build/outputs/apk/debug/app-debug.apk</code>。仓库内附带的 ARM64 核心版本和 SHA-256 记录在 <a href="core/bundled/manifest.json">核心清单</a>中。

真机测试使用 **PikPak-Droid Test**，包名为 `com.snaix.pikpak.qa`。本机的 `build-android` 通过 `PIKPAK_DROID_TEST_KEYSTORE` 选择固定的测试签名。测试结束后保留手机上的测试版和数据，之后用同一把测试密钥签出的 APK 覆盖安装。

</details>

界面使用 [One UI Design](https://github.com/tribalfs/oneui-design) 与 SESL，播放器使用 [AndroidX Media3](https://developer.android.com/media/media3)。项目采用 [Apache License 2.0](LICENSE)。PikPak 和 One UI 商标归各自权利人所有。主题、控件复用和交互约定见[界面规范](docs/design.md)。

### 自动打包

推送到 `master`、推送 `v*` 标签或在 [Android APK](https://github.com/Bengerthelorf/pikpak-droid/actions/workflows/android.yml) 手动运行即可打包。下载名称含 **arm64-signed** 的产物，内含可安装的 APK 和 SHA-256 校验文件，保留 14 天。流程不会自动发布 GitHub Release。公开仓库的构建产物也可被下载。

构建读取仓库 Secrets 中的 `DANDANPLAY_APP_ID` 和 `DANDANPLAY_APP_SECRET`，缺失时停止。One UI 依赖默认使用本次运行的只读 GitHub Packages 权限。独立的签名任务使用 `android-signing` 环境中的 `ANDROID_KEYSTORE_BASE64`（PKCS12，别名 `pikpak`）和 `ANDROID_KEYSTORE_PASSWORD`。仅允许主分支和版本标签使用此环境。打包检查内置 Core、弹幕配置、APK 对齐和签名证书与 0.1.0 的一致性。
