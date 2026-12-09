<div align="center">

<img src="assets/icon.svg" width="100" height="100" alt="PikPak-Droid 图标">

# PikPak-Droid

采用原生 One UI 界面的第三方 PikPak 安卓客户端。浏览云盘、播放视频，也能从其他应用接收磁力链接。

**[下载 0.1.7.fix.1 APK](https://github.com/Bengerthelorf/pikpak-droid/releases/download/v0.1.7.fix.1/PikPak-Droid-0.1.7.fix.1-arm64.apk)** · [版本说明](https://github.com/Bengerthelorf/pikpak-droid/releases/tag/v0.1.7.fix.1) · [pikpaktui](https://github.com/Bengerthelorf/pikpaktui)

| 云盘 | 侧边栏 | 播放器 |
| :---: | :---: | :---: |
| <img src="assets/screenshots/drive.png" width="238" alt="云盘的文件夹封面和媒体缩略图"> | <img src="assets/screenshots/drawer.png" width="238" alt="侧边栏中的收藏与存储空间"> | <img src="assets/screenshots/player.png" width="238" alt="视频播放画面与原生播放控件"> |

</div>

## 功能

- **浏览云盘**　切换列表与图标视图，自选文件夹封面，按类型、大小或时间分组。打开子目录后返回，会停在之前浏览的位置。
- **影视库**　从云盘选取影视目录，用 TMDB 配对海报和影片资料。按电影、剧集与番剧浏览，查看主创、剧照、分集和文件版本。
- **继续观看**　从影视库或桌面小组件接着播放。可在设置中选择启动时打开云盘或影视库。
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

## 开源许可

界面使用 [One UI Design](https://github.com/tribalfs/oneui-design) 与 SESL，播放器使用 [AndroidX Media3](https://developer.android.com/media/media3)。项目采用 [Apache License 2.0](LICENSE)。PikPak 和 One UI 商标归各自权利人所有。

[从源码构建](docs/building.md)
