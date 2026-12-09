# 影视库本地索引

## 数据归属

Core 管理网盘文件树。Droid 用系统 SQLiteOpenHelper 打开 `noBackupFilesDir/library.sqlite`，启用 WAL。所有查询按账号隔离。作品使用源文件关联，分季和多版本可以共享同一份作品资料。图片单独存文件，影视海报与云盘缩略图各自清理。

| 数据 | 写入与读取 |
| --- | --- |
| records | 保存目录、排除项、视频、目录成员、标注、配对、各语言资料和同步版本。重叠目录中的相同视频记录按内容去重。 |
| imported | 每个账号、每类旧数据各有一条迁移标记。数据和标记一起提交，提交成功后再清理旧文件。 |
| groups 域 | 保存作品合并结果和输入摘要。改变解析或合并规则时同步递增 LibraryGrouping 的格式号。 |
| works、versions、facets | 可重建的浏览索引。保存分类、文件归属、季集、类型、人物和标签。 |
| titles | FTS4 搜索。按作品关联账号，另用子串匹配保留中文片段搜索。演员搜索依赖已经取得的演职员资料。 |

升级前若需要回退到只读旧文件的安装包，应先备份数据。旧包无法读取 SQLite 中的新配对。后续改表时须提供非破坏性升级路径。

## 刷新与页面

1. Droid 按能力选择 Core 接口。首次按子树分页读取，后续优先比较版本并应用变更。目录有排除项且版本变化时重新读取本地子树。
2. 整批数据通过校验后才提交目录快照及版本。版本过期、跨页变化或目录有更新的本地访问记录时，重新读快照或回退到本地逐目录遍历。影视索引不会为补齐目录发起网盘扫描。
3. 旧 JSONL 仅在确认归属和覆盖条件后清理。保留比索引新的目录记录。旧 Core 仍可使用本地逐目录路径。
4. 按账号和语言保存有限的首页卡片。命中时先显示首屏，点击可单独读取作品及版本。未分类和 NSFW 不进入首屏快照。完整索引在后台恢复，分类等长列表分批生成界面行，排序和筛选仍使用内存索引。
5. 分组会检查输入及关联关系，复用未变化的作品。配对或手动绑定改变时，受影响的组可以合并或拆分。检查依赖和全局排序仍与库规模有关。
6. 服务保存任务和逐项完成记录。进程中断后，下次打开并解锁同一账号时根据本地树重建队列。输入、来源或凭据变化、失败及未提交完成记录的工作可能重试。主动取消会丢弃本轮断点。

## 真机核对

在已登录、有完整本地目录索引的 Test 包运行下列显式测试。它会触发正常迁移及重复目录清理。测试逐目录比较批量快照、同版本复用和本地遍历，计时仅覆盖这些本地操作。页面首帧和网络耗时需单独测量。

```sh
adb shell am instrument -w -e liveLibrary yes \
  -e class com.snaix.pikpak.LiveLibraryIndexTest \
  com.snaix.pikpak.qa.test/androidx.test.runner.AndroidJUnitRunner
adb logcat -d -s LibraryTiming:I
```

另可在 Test 包的已授权后台显示屏运行以下显式检查。使用同一 instrumentation runner，传入实际 displayId。

- LiveLibraryFramesTest 传 liveFrames=yes、card=首页可见片名、runs=轮数。测量点击回调至含可操作目标的帧提交。immediate=yes 可在首屏出现时立即点入。badgePreview=yes 仅预览续登提示外观。
- LiveLibraryResumeTest 要求启动页为云盘。传 liveResume=interrupt 启动真实配对，写入断点后测试会主动终止自身进程，预期 instrumentation 报中断。再传 liveResume=verify 打开云盘，核对 reusedFiles 日志、任务完成和断点清理。不要对正式包执行中断测试。
