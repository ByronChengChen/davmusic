# 当前目录歌曲下载详细设计（v1.69 引入，v1.71 验收基线）

## 1. 范围与入口

「下载全部歌曲」在本功能中指更多菜单「下载当前目录歌曲」：服务器内、点击时适配器已有的当前层音频，不递归，不额外 PROPFIND，不扫描远端全库。单首下载按钮复用同一任务路径；下载与播放队列是两个独立快照。需求见 [requirements.md](requirements.md)。

## 2. 调用链与所有权

`MainActivity.downloadCurrentDirectory()` → 复制 `fileListAdapter.getFiles()` → `startDownloads()` → `DirectoryDownloadTask` → `CachedTrackDownloader.download()` → 按条目 serverId 在 `ServerStore` 找归属 → `WebDAVClient.forServer(owner).download()` → `LocalCacheManager.publishDownload()` → 主 Handler 结算任务、刷新进度和当前列表状态。

| 对象 | 持有内容及线程 |
|---|---|
| MainActivity | 单个任务、对话框、listener；主线程创建/操作/结算任务 |
| DirectoryDownloadTask | 过滤目录/非音频后，以 cacheKey 的 LinkedHashMap 去重并保留顺序；一次性串行状态机，无 Android 依赖 |
| CachedTrackDownloader | application Context；网络回调线程写文件/发布，进度与结算 post 到主 Handler；不捕获 Activity |
| activeKeys | 进程级同步集合，同一 cacheKey 不得重复传输；覆盖当前首直到发布/失败结算，亦供本地批量删除及下载迁移判忙 |
| LocalCacheManager | 下载映射、目标存储和发布锁；实际读取位置以映射为准 |

Activity 内未完成任务再次点击只重新打开进度，不启动另一个队列。activeKeys 是跨实例的同曲防线，不是持久全局批量队列；不要据此推断所有不同曲目的请求均受一个进程级串行执行器调度。

## 3. 状态与计数

构造后尚未开始；`start()` 只生效一次。每次 advance：若 cancelled 或已遍历则 finished；否则启动前查 `isDownloaded(cacheKey)`，存在则 skipped++；未存在则设 current、percent=0，等待完成。成功 succeeded++，失败 failed++ 并记录最近一条带歌名的 lastError，再清 current、推进下一首。settled 标记防止重复回调重复计数；advancing 防止同步回调重入造成重复推进。

`total` 为过滤/去重后的数量，已结算数是 succeeded+skipped+failed，`remaining()` 为 total 减已结算数；进行中也含当前首，不能将其称为纯排队数量。取消之后 current 若仍存在，finished 需等其结算，未启动项目不算失败。空目录立即结束。失败继续下一首，不自动重试（含 429）。

## 4. 发布与持久化

传输先写 `cacheDir/download-*.part`；非零长度且已知 contentLength 时必须精确相等，随后工作线程调用 publishDownload。File 目标：复制并 SHA-256 校验到目标目录唯一 .part，再原子替换最终文件；SAF：新建唯一文档并复制校验，不假设 rename 原子。最后同步 commit `davmusic_cache.download_map` 的 cacheKey → 位置，成功才更新内存、通知监听、清临时文件；位置可为绝对路径或 content URI。更多存储语义见 [存储设计](../configurable-storage/design.md)。

失败清理本次传输临时文件，不标为已下载；未知/已删除服务器立即失败，不借用当前浏览服务器。发布后清理旧副本若失败仅日志提示。进程被杀或映射提交失败可能留未引用目标，不能承诺零残留；迁移会携带应用拥有的残留文件，但不将其变成有效下载记录。下载身份不校验远端 ETag 或内容更新，已存在副本会跳过。

## 5. UI、取消与生命周期

`DownloadTaskDialog` 显示当前曲百分比、完成/总数、成功/跳过/失败和最近错误；单个「取消剩余」按钮，结束后变为关闭。导航不改任务快照；listener 仅在 current/已结算数改变时刷新当前目录，不每个百分点刷整表，不注入旧目录数据，不调用 MusicPlayer 队列 API。

`cancelRemaining()` 只设置停止推进标志，不中断当前 HTTP；`onDestroy()` 先 listener=null，再取消剩余并关闭对话框，当前首仍可发布。无服务托管、持久队列或进程死亡续传；重开后重新发起，已有完整副本跳过。取消后仍有 activeKeys 时删除/下载迁移继续拒绝，不能把「取消」当作文件已无人持有。

## 6. 边界与验证

- 无网络入口拒绝；目录快照只含当前可见层，切目录/排序后的新列表不改变已建立任务。
- serverId+相对路径隔离同名文件；文件大小未知仅做非零及发布复制校验，不推断远端完整性。
- 迁移标记在传输入口和登记 activeKeys 时复查；发布时也拒绝迁移中写入。
- `DirectoryDownloadTaskTest` 覆盖串行、去重、跳过、取消、失败继续与一次性结算；`CachedTrackDownloaderTest` 使用 loopback HTTP 覆盖成功、429、长度不匹配和服务器缺失；`DownloadTaskDialogTest`、`MainDirectoryDownloadTest` 覆盖真实对话框、菜单、生命周期与不改播放队列。测试存在不等于本次逐项故障实机复测。

## 交付与验收证据（2026-12-13）

- 用户明确确认「下载全部歌曲、复读、快照/下载目录」三项已完成并验收；本次仅文档收尾，保持 v1.71，不改运行代码或版本。
- 验收 APK：`/home/ubuntu/files/DavMusic171_storage_verify.apk`；源码 `8fd3f39db443a081d8e35888f27f0757334dcc94`。
- 源码 CI：[GitHub Actions 49059179592](https://github.com/ByronChengChen/davmusic/actions/runs/49059179592)，父任务已核实 success、远程 main 指向上述 SHA。历史测试报告记录 190 项通过；该数量属于历史报告，不是本次本地重新执行的结果。
- 功能验收不等于所有机型/字号视觉审计、所有文档提供商兼容性或全故障注入通过。本文引用测试源码说明覆盖意图，未在本次运行本地 Gradle。
