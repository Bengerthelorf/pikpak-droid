<div align="center">

<img src="assets/icon.svg" width="88" height="88" alt="PikPak-Droid 图标">

# PikPak-Droid

采用原生 One UI 界面的第三方 PikPak Android 客户端。按文件夹浏览云盘，按海报选片，跨设备续播。

**[下载 0.1.16 APK](https://github.com/Bengerthelorf/pikpak-droid/releases/download/v0.1.16/PikPak-Droid-0.1.16-arm64.apk)** · [版本说明](https://github.com/Bengerthelorf/pikpak-droid/releases/tag/v0.1.16) · [SHA-256 校验值](https://github.com/Bengerthelorf/pikpak-droid/releases/download/v0.1.16/SHA256SUMS)

Android 8.0 及以上 · ARM64 · 简体中文、繁體中文、English

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="assets/screenshots/drive-dark.webp">
  <img src="assets/screenshots/drive.png" width="32%" alt="云盘图标视图中的文件夹封面、视频和照片">
</picture>
<picture>
  <source media="(prefers-color-scheme: dark)" srcset="assets/screenshots/library-dark.webp">
  <img src="assets/screenshots/library.webp" width="32%" alt="影视库首页的最近观看、类型和电影海报">
</picture>
<picture>
  <source media="(prefers-color-scheme: dark)" srcset="assets/screenshots/episodes-dark.webp">
  <img src="assets/screenshots/episodes.webp" width="32%" alt="《苍穹浩瀚》详情页的续播进度、剧季和分集">
</picture>

</div>

## 快速上手

1. 在手机上打开 APK。首次启动需要联网，应用会从 [pikpaktui 的 GitHub Releases](https://github.com/Bengerthelorf/pikpaktui/releases) 下载并校验 **PikPak Core**。安装完成后，用 PikPak 账号登录。
2. 点云盘文件夹旁的 **「⋮ → 加入影视库」**，或在首次打开影视库时点「添加目录」。应用会扫描该目录及其子目录，从 TMDB 获取海报和简介。未匹配的视频也能播放。
3. 下次从影视库的 **「最近观看」** 打开作品，或把 **「继续观看」** 小组件放到桌面。想直接进入影视库，可在「设置 → 首页与浏览 → 启动页」选择「影视库」。已添加目录并启用「自动更新目录」后，应用会先展示已有内容，再通过云盘索引检查文件变化。

## 影视库与播放

- **浏览作品**　按类型找片，或浏览电影、电视剧、动漫、综艺、演唱会和纪录片。详情页可查看演员资料，切换剧季、分集和片源。返回时会保留之前的分类和剧季。按片名排序时，可从右侧按首字母或笔画跳转。
- **海报与资料**　可以更换海报、修正配对或跳过自动匹配。在「设置 → 影视库 → 目录配对」为不同目录选择资料来源和查询顺序。MetaTube 可使用[手机内置 Go 来源、可编辑的 JSON 规则或远端服务器](docs/custom-metadata-sources.md)。有剧照的作品可在详情页展开查看。
- **手势与连播**　双击画面左右两侧快退或快进，长按临时加速，下滑收为小窗。返回桌面可用系统画中画。点视频旁的「⋮ → 播放选项」加入队列，再调整顺序或开启连播。
- **默认播放画质**　在「设置 → 播放器」选择原画或 4K（2160p）到 360p 的转码档位。也可以播放时点右上角画质图标，选择片源画质，勾选「设为默认播放画质」再确认。临时切换只影响当前视频。指定分辨率时优先匹配转码片源，缺少该档位时先选最接近的较低档，再试较高档和原画。右栏的「输出分辨率」只控制手机上的画面处理。
- **播放网速**　控制栏出现或缓冲时，右上角显示当前视频的下载速度。播放已缓存的片段时，速度可能回到 0。可在「设置 → 播放器」选择始终显示或关闭。
- **字幕与弹幕**　切换音轨，从手机或云盘加载字幕，也可添加第二字幕轨。弹幕支持[弹弹play](https://www.dandanplay.com)、本机 XML 和兼容服务。默认按已配对的片名查询弹幕，跳过 NSFW 和未分类作品。可在「设置 → 播放器」关闭自动加载。
- **画质与补帧**　片源画质和本机处理分辨率可分别选择。实拍视频可用 MuLUT，动画可用 Anime4K CNN。1080p 及以下的 SDR 片源支持 2～4 倍运动插帧，实际输出受屏幕刷新率限制。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/screenshots/drawer-dark.webp">
    <img src="assets/screenshots/drawer.png" width="32%" alt="侧边栏中的影视库、任务、离线库、收藏和容量">
  </picture>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/screenshots/genres-dark.webp">
    <img src="assets/screenshots/genres.webp" width="32%" alt="按科幻、动画、冒险等类型浏览影视库">
  </picture>
  <img src="assets/screenshots/player.png" width="32%" alt="内置播放器中的快退、快进、弹幕和字幕控件">
</p>

## 云盘与传输

- **目录导航**　进入子目录和返回时，标题栏保持当前的展开或收起状态。点路径栏中的上级目录可以跨层返回，左侧主页图标可直接回到云盘根目录。
- **浏览与搜索**　点项目数旁的按钮切换列表和图标视图。右侧点排序字段选择排序方式，点箭头切换升降序。还可以按类型、大小或时间分组。搜索全盘或当前目录，从结果菜单点「查看所在目录」定位原文件。已缓存的目录会先显示，再在后台刷新。
- **文件夹封面**　图标视图优先使用文件夹内的视频和图片缩略图。文件替换后会按新内容重选，确认目录为空时恢复普通文件夹。也可以下拉刷新，或在「首页与浏览」关闭缩略图。
- **整理与分享**　长按多选即可移动、复制或分享。「编辑」里可以改名、标色、写备注或选择文件夹封面。分享可设置提取码，也能转存别人分享的文件、关注分享目录的更新。
- **上传与下载**　上传文件或文件夹，或从其他应用分享磁力链接来创建云下载任务。在「任务」里查看本机传输速率、云下载进度和暂停或失败的原因。下载到手机的音视频可从「离线库」打开。
- **压缩包与种子**　浏览云端压缩包，将本机 ZIP 中选定的文件解压到指定目录，或预览本机 BitTorrent v1 种子的内容。

## 同步与换机

内置播放器会将播放进度保存到 PikPak。用同一账号在其他客户端看过的视频，可以从上次的位置继续播放。长按「最近观看」卡片，可从头播放、在本机标记为已看完或移出本机列表。

要把设置和手动整理的内容带到新手机，进入 **「设置 → 同步」**，在自己的 PikPak 云盘中备份所选数据。同步范围包括文件备注与封面、影视库目录与配对、播放书签、片头片尾、弹幕校准、应用设置和 MetaTube 规则。这里也能开启自动同步、查看上次同步时间和恢复冲突副本。

> 「服务地址与令牌」默认不勾选。**明文备份中的令牌可被直接读取。** 使用加密备份时，请保管好同步密码。换机恢复时需要输入密码，遗忘后无法找回。

## 外观与更新

- 在「设置 → 外观与语言」切换深浅模式和语言。支持 One UI 调色板的三星设备可以跟随系统配色。
- 在「设置 → 关于 PikPak-Droid」检查应用更新。下载并校验 APK 后，由 Android 确认安装。这里的「云盘活动」按已缓存文件的创建日期显示热力图。
- APK 不含 PikPak Core。从内置核心的旧版升级也需要联网下载一次。应用会校验 SHA-256，并在独立进程检查接口。之后可在「设置 → PikPak Core」更新或切回上一个可用版本，重启后生效。

## 开发

[构建 APK](docs/building.md) · [界面规范](docs/design.md) · [影视库索引](docs/library-index.md) · [pikpaktui](https://github.com/Bengerthelorf/pikpaktui)

<details>
<summary>源码导航</summary>

[MainActivity](app/src/main/java/com/snaix/pikpak/MainActivity.kt) 负责启动与导航，[DroidApplication](app/src/main/java/com/snaix/pikpak/DroidApplication.kt) 持有账号和跨页面共享状态。Android 注册的组件和 JNI 入口保留原类名。

| 模块 | 入口 |
| --- | --- |
| 首页与侧边栏 | [workspace](app/src/main/java/com/snaix/pikpak/workspace) 中的 `WorkspaceView` 组织页面，`WorkspaceAdapter` 渲染列表，`CloudModel` 协调数据与后台任务。 |
| Core | [CoreInstall](app/src/main/java/com/snaix/pikpak/update/CoreInstall.kt) 管理下载和验证，[CoreRuntime](app/src/main/java/com/snaix/pikpak/CoreRuntime.kt) 负责加载和回退。 |
| 云盘 | [drive](app/src/main/java/com/snaix/pikpak/drive) 管理文件操作、搜索、预览与目录树，[cloud](app/src/main/java/com/snaix/pikpak/cloud) 封装 Core 请求。 |
| 影视库 | [界面](app/src/main/java/com/snaix/pikpak/library/ui) · [资料来源](app/src/main/java/com/snaix/pikpak/library/metadata) · [批量配对](app/src/main/java/com/snaix/pikpak/workspace/LibraryMatching.kt) |
| 播放器 | [播放与队列](app/src/main/java/com/snaix/pikpak/player) · [画质与插帧](app/src/main/java/com/snaix/pikpak/player/video) · [弹幕](app/src/main/java/com/snaix/pikpak/player/danmaku) |
| 传输与账号数据 | [上传与下载](app/src/main/java/com/snaix/pikpak/transfer) · [分享](app/src/main/java/com/snaix/pikpak/share) · [同步与恢复](app/src/main/java/com/snaix/pikpak/sync) |
| 设置与控件 | [设置页](app/src/main/java/com/snaix/pikpak/settings) · [通用控件与主题](app/src/main/java/com/snaix/pikpak/ui) |

</details>

## 许可与致谢

项目采用 [Apache License 2.0](LICENSE)。界面使用 [One UI Design](https://github.com/tribalfs/oneui-design) 与 SESL，播放器使用 [AndroidX Media3](https://developer.android.com/media/media3)。PikPak 和 One UI 商标归各自权利人所有。

截图使用示例数据。影视海报和剧照来自 [TMDB](https://www.themoviedb.org/)，版权归各自权利人所有。视频画面来自 [NASA 戈达德航天中心](https://svs.gsfc.nasa.gov/14544/)。
