# PikPak-Droid 界面规范

以 One UI 8 的界面层次和系统反馈为基准。导航栏、底部操作面板、弹窗、表单控件和设置页优先复用项目中的 One UI Design、SESL 与 AndroidX Views。应用代码负责云盘、播放器和缓存的具体交互。参考 [Samsung One UI](https://developer.samsung.com/one-ui) 和 [One UI Design 组件库](https://github.com/tribalfs/oneui-design)。

## 主题和控件

| 项目 | 规则 | 实现入口 |
| --- | --- | --- |
| 颜色 | 从当前主题取正文、次要文字、强调色、表面和错误色。三星的系统配色覆盖应用于正式包名，其他场景使用同一主题的默认色。 | [AppTheme](../app/src/main/res/values/styles.xml)、[ThemeColors](../app/src/main/java/com/snaix/pikpak/ThemeColors.kt) |
| 图标和点按 | 同一组控件用现有的 One UI 图标。图标可以比触控区域小，独立的触控目标使用至少 48 × 48 dp，并提供描述动作的无障碍名称。 | `Symbol`、`control_touch_size`、`PlaybackControl`。参考 [Android 无障碍指南](https://developer.android.com/guide/topics/ui/accessibility/apps#large-controls) |
| 间距和形状 | 独立按钮之间用 `action_button_spacing` 的 8 dp 间距。对话框和底部面板的圆角、阴影及按压反馈由组件主题提供。 | `dialogForm`、SESL `AlertDialog`、`SemBottomSheetDialogFragment` |
| 播放覆盖层 | 视频上的文字和控件保持可读。选中的字幕、画质路由等状态仍读取当前主题的强调色。 | `playback_styles.xml`、[ThemeColors](../app/src/main/java/com/snaix/pikpak/ThemeColors.kt) |

## 列表和弹窗

- 目录名称区负责导航。需要同时支持浏览和多选时，行尾勾选控件有独立的触控区域。行占满列表宽度，分隔线、文字长度和勾选状态都不改变行尾对齐。
- 选目录和字幕使用 `CloudFolderPicker` 的 SESL 列表。封面选择复用目录路径栏、加载状态和云盘文件行组件。向上按钮和系统返回先回父目录，到根目录后返回关闭弹窗。
- 加载、空目录和失败各有独立状态。刷新保留可用的缓存内容。需要核实目标才能提交的操作，在读取成功后启用确认。能重试时在当前页提供重试入口。
- 数字输入用 `positiveIntegerDialog`，按钮和键盘完成使用同一条校验与保存逻辑。控件容不下时换行或纵向排列，弹窗内容可以滚动，确认与取消留在底部。

## 设置与关于页

- 设置首页提供显示与语言、播放器、缓存和清理本机数据四个入口。版本与更新保留在首页，通知入口打开系统设置。子页进入独立的返回层级。
- 用户主动执行的本机清理集中在清理页。确认框写明对象、影响和确认动作，取消时保留数据。目录索引与预览独立清理，忘记已保存的密码保留当前登录会话。
- 关于页有三张独立卡片。顶部卡片展示应用信息、版本和检查更新，玻璃折射与底图裁在卡片圆角内。默认底图是略带主题色的植物和石膏场景，工具栏可以换成自己的照片。云端活动与 Core、项目链接各用一张常规主题卡片。按压和横拖改变竖纹间距，竖纹从上到下保持笔直，松手后间距回弹。系统关闭动画时保持静止，软件渲染及 Android 12L 以下使用静态背景。折射取自 [Paper Fluted Glass 的 Lines / Prism](https://shaders.paper.design/fluted-glass)，Android 版调整了取样坐标、边缘反光和触控间距。
- 项目 README 链接完整规范，应用内在「关于 → 界面设计」展示用户能直接看到的主题与交互约定。

## 验收

界面改动检查浅色、深色、窄宽度、长文件名或较大字体，以及加载、失败、空内容和选中状态。返回、取消和重试应保留对应的页面或输入。`DriveInspectionTest`、`ContentPaletteTest`、`WorkspaceAppearanceTest`、`QualityRoutingTest` 和 `PlaybackAppearanceTest` 覆盖这些交互中的关键路径。
