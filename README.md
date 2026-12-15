<div align="center">

<img src="assets/icon.svg" width="100" height="100" alt="PikPak-Droid 图标">

# PikPak-Droid

采用原生 One UI 界面的第三方 PikPak 安卓客户端。浏览云盘、播放视频，也能从其他应用接收磁力链接。

**[下载 0.1.14.fix.1 APK](https://github.com/Bengerthelorf/pikpak-droid/releases/download/v0.1.14.fix.1/PikPak-Droid-0.1.14.fix.1-arm64.apk)** · [版本说明](https://github.com/Bengerthelorf/pikpak-droid/releases/tag/v0.1.14.fix.1) · [pikpaktui](https://github.com/Bengerthelorf/pikpaktui)

| 云盘 | 侧边栏 | 播放器 |
| :---: | :---: | :---: |
| <img src="assets/screenshots/drive.png" width="238" alt="云盘的文件夹封面和媒体缩略图"> | <img src="assets/screenshots/drawer.png" width="238" alt="侧边栏中的收藏与存储空间"> | <img src="assets/screenshots/player.png" width="238" alt="视频播放画面与原生播放控件"> |

</div>

## 功能

- **浏览云盘**　切换列表与图标视图，自选文件夹封面，按类型、大小或时间分组。打开子目录后返回，会停在之前浏览的位置。
- **影视库**　从云盘选取影视目录，用 TMDB 配对海报和影片资料。按电影、剧集、动漫、综艺、演唱会和纪录片浏览，可隐藏不想显示的分类。未匹配的视频仍可播放，也可以在详情里跳过自动匹配。同一作品的分段和不同片源可在详情页选择。MetaTube 支持用 JSON 添加本机资料来源。来源规则与查询设置可通过自己的 PikPak 网盘同步。[自定义来源指南](docs/custom-metadata-sources.md)
- **设置与数据同步**　通过同一 PikPak 账号同步应用设置、影视库来源开关、MetaTube 规则、服务地址与令牌，以及文件的颜色与备注、手选文件夹封面、影视库目录与手动配对、自定义筛选、播放书签、片头片尾和弹幕校准。可选明文或整份 JSON 加密。明文备份中勾选的令牌可直接读取。换机接续加密备份时需要密码。可在「设置 → 同步」选择同步范围、开关自动同步、查看上次成功时间及恢复冲突副本。
- **继续观看**　从影视库或桌面小组件接着播放。可在设置中选择启动时打开云盘或影视库。点按小组件后，云盘提示正在获取链接，影视库右上角显示加载状态，按返回可取消。长按影视库的继续观看卡片，可以从头播放、在本机标记为已看完或移出本机列表。
- **查找文件**　搜索整个云盘或当前文件夹。已缓存的目录会先显示，后台刷新时仍可继续浏览。搜索结果中的文件夹可直接进入真实路径，文件菜单的「查看所在目录」会定位到对应文件。
- **整理文件**　长按文件或文件夹可多选，直接移动、复制、创建分享或移到垃圾桶。单项菜单的「编辑」可以重命名、修改文件标签与备注，或选择文件夹封面。
- **缓存和云盘活动**　分别建立目录缓存和图片缓存，预览缓存会先保存目录结构。「关于」按已缓存文件的创建日期展示活动热力图。
- **应用内更新**　在「关于 → 检查更新」下载新版 APK。应用会显示下载进度，验证 APK 后打开 Android 安装确认。自动检查可在设置中开关。
- **播放队列**　在视频的「⋮ → 播放选项」中添加视频或查看当前队列。已有队列也可以从观看历史打开。在播放器的队列中可调整顺序、移除其他视频或开启自动连播。
- **播放视频**　切换画质、音轨和字幕，字幕可从手机或云盘选取。双击左右两侧跳转，下滑收为可拖动的小窗，返回桌面可继续画中画播放。长按画面可临时加速。画质面板分别选择片源和本机处理目标，显示实际运行的模型和尺寸。实拍使用 MuLUT，轻档降低模型处理尺寸，画质档按选定尺寸重建。动画使用 Anime4K CNN。1080p 及以下 SDR 片源可选 2～4 倍运动插帧，输出受屏幕刷新率限制。
- **播放记录**　从侧边栏查看 PikPak 云端记录。内置播放器按文件上报进度，再次打开时读取同账号在其他客户端留下的断点。
- **弹幕**　点播放控件中字幕左边的弹幕图标，即可搜索弹弹play、导入本机 XML 或使用兼容服务。播放已配对的影视库作品时，默认用资料库片名自动查找弹幕，跳过 NSFW 和未分类作品。可在播放器设置中关闭自动查询。设置与播放器共用弹幕显示选项，包括类型、字号、不透明度、覆盖区域和滚动时间。弹幕会跟随视频进入小窗和系统画中画。前台播放已载入弹幕的视频时会请求 120 Hz，暂停、关闭弹幕或进入小窗时释放请求。系统根据屏幕能力和电源策略决定实际刷新率。[弹弹play 开放弹幕网络](https://www.dandanplay.com)
- **管理传输**　上传文件和文件夹，把云端文件下载到手机，或从其他应用分享磁力链接以建立云下载任务。点进度通知查看详情。本机网络传输显示速率和当前文件的预计剩余时间，云下载显示服务器报告的进度。
- **收藏与分享**　从侧边栏直接打开收藏的文件或目录，创建带提取码的分享，也能浏览别人分享的内容并选择转存。

## 安装

需要 **Android 8.0 或更高版本**与 **ARM64** 设备。下载上方 APK，在手机上打开安装，然后用 PikPak 账号登录。支持简体中文、繁體中文和 English。Android 13 及以上可在系统「应用信息 → 语言」中切换。

## 云盘核心

APK 不含 PikPak Core。首次打开时，应用会从 [pikpaktui 的 GitHub Releases](https://github.com/Bengerthelorf/pikpaktui/releases) 下载最新稳定版 Android ARM64 核心，校验 SHA-256 并在独立进程检查接口。安装成功后自动继续，之后从本机加载。仅使用过旧版内置核心的用户，升级后也需要联网下载一次。

在「设置 → PikPak Core」检查更新。更新在重启后生效，可切回上一个可用版本。界面和播放器随 APK 更新。

## 开源许可

界面使用 [One UI Design](https://github.com/tribalfs/oneui-design) 与 SESL，播放器使用 [AndroidX Media3](https://developer.android.com/media/media3)。项目采用 [Apache License 2.0](LICENSE)。PikPak 和 One UI 商标归各自权利人所有。

## 开发

[构建 APK](docs/building.md) · [界面规范](docs/design.md) · [影视库索引](docs/library-index.md)

从 [MainActivity](app/src/main/java/com/snaix/pikpak/MainActivity.kt) 看启动和导航。[DroidApplication](app/src/main/java/com/snaix/pikpak/DroidApplication.kt) 持有当前账号和跨页面共享的状态。Android 注册的组件和 JNI 入口保留原类名。

| 想改什么 | 从哪里看 |
| --- | --- |
| 首页、抽屉、页面切换 | [workspace](app/src/main/java/com/snaix/pikpak/workspace) 中的 `WorkspaceView` 组织页面，`WorkspaceAdapter` 渲染列表，`CloudModel` 协调数据和后台任务。 |
| Core 安装与更新 | [CoreInstall](app/src/main/java/com/snaix/pikpak/update/CoreInstall.kt) 管理下载和验证，[CoreRuntime](app/src/main/java/com/snaix/pikpak/CoreRuntime.kt) 负责加载和回退。 |
| 云盘文件和目录 | [drive](app/src/main/java/com/snaix/pikpak/drive) 管理文件操作、搜索、预览和目录树。[cloud](app/src/main/java/com/snaix/pikpak/cloud) 封装 Core 请求。 |
| 影视库 | [library](app/src/main/java/com/snaix/pikpak/library) 按浏览、缓存和资料来源分包。改海报墙看 `ui`，改配对规则看 `metadata` 和对应来源，批量配对从 [LibraryMatching](app/src/main/java/com/snaix/pikpak/workspace/LibraryMatching.kt) 开始。 |
| 播放、字幕和画质 | [player](app/src/main/java/com/snaix/pikpak/player) 管理队列、手势和视频处理。[弹幕](app/src/main/java/com/snaix/pikpak/player/danmaku) 随播放器一起构建，可在播放时开关。 |
| 上传、下载和分享 | [transfer](app/src/main/java/com/snaix/pikpak/transfer) 管理任务与断点，[share](app/src/main/java/com/snaix/pikpak/share) 处理分享链接。 |
| 设置与通用控件 | [settings](app/src/main/java/com/snaix/pikpak/settings) 放各设置页，[ui](app/src/main/java/com/snaix/pikpak/ui) 放跨页面复用的控件和主题。 |
