# 快照与下载可配置存储详细设计（v1.71）

## 1. 范围、入口与数据所有权

主界面更多菜单 →「设置 / 存储目录」→ 快照目录/下载目录 → 选择目录或恢复默认。两类独立配置，任何改动均迁移全部现有应用数据，不是仅后续新文件改地址；不扫描导入用户目录。默认快照 `filesDir/snapshots`，下载 `getExternalFilesDir(null)/music`；外部私有目录不可用直接报错，不回退内部目录。

`ACTION_OPEN_DOCUMENT_TREE` 请求持久读写与 prefix grant；回调须具备读写两个 flag，再 takePersistableUriPermission。选择的是用户父目录，`StorageIO.dedicated()` 创建 `DavMusic-snapshots-UUID` 或 `DavMusic-music-UUID` 独立子目录，绝不接管原有目录；返回 URI 用原 tree scope 重建，不能转 File。允许系统提供的 SD 子目录，不能绕过 Android 11+ 的根目录/Download/Android/data/obb 限制。保存 picker 类型用于 Activity 重建后的结果归属。

## 2. 组件、调用链与并发边界

`MainActivity.startStorageMigration`（主线程检查 ownership）→ beginStorageMigration → 新 storage-migration 线程 → synchronized `LocalCacheManager.migrateStorage` → `StorageIO` → 恢复/清理 → finally endStorageMigration → 活着的 Activity 展示结果。UI 不持锁执行文件复制；并非 UI 完全不会等待：其他 synchronized 缓存访问仍可能等该 monitor。

| 所有者 | 责任 |
|---|---|
| StorageIO | File/DocumentsContract 的 list/find/create/read/write/size/delete/probe/copyVerified；content URI 永远按文档 API 访问 |
| LocalCacheManager | `davmusic_cache` 中根配置、映射、快照指针、迁移日志；monitor 串行化快照发布/读/搜索汇总/删除/清空/迁移及下载映射修改 |
| MainActivity | 主线程入口、持久授权、迁移判忙、取消信号、进度提示；不悄悄 stop 播放 |
| MusicPlayer | currentSourceOwned、mounted/preparing、pendingRelease 和取消但仍在 prepare 的所有权；播放/预加载从 getLocalUri/cacheKey 映射取数据 |
| CachedTrackDownloader | activeKeys、临时传输和工作线程发布，禁止迁移中启动/发布 |

下载迁移要求无 unfinished 页面任务、无进程 activeKeys、`storageMigrationBlocked()` 为 false。暂停也占有源；预加载/延迟释放保守判忙，不以 isPlaying=false 当作安全。用户可主动选「停止播放（迁移前释放文件）」；若在途 ownership 尚未消退仍需等待，不以迁移名义强制释放。快照迁移不要求停播放，但共享的 volatile storageMigrating 标记也会暂时挡新播放/下载入口，不能描述为完全零干扰。每次 migrateStorage 开始递增 snapshotEpoch，旧目录请求的磁盘、内存/UI 发布须校验 epoch；迁移后 snapshotsChanged 使搜索 revision 失效，避免旧 corpus 永久保留。

## 3. 持久格式与消费者

`davmusic_cache`：`snapshot_root` / `download_root` 保存目标位置，缺失用默认；`download_map` 保存 cacheKey→File 路径或 content URI；`snapshot_pointers` 保存逻辑 hash.json→唯一 SAF 文档；`storage_migration` 保存事务 JSON。根 URI/授权不包含服务器凭据；账户仍由 ServerStore 管理。

File 快照继续 AtomicSnapshotWriter 唯一临时文件+fsync+原子替换；SAF 快照新建不可变文档、写完关闭并回读解析 JSON，再同步 commit 指针，最后尝试删除旧文档，不依赖 provider rename 原子。monitor 内读取整份字节后解码；单份不可读搜索跳过，loadSnapshot 返回 null。失败不应伪造目录空刷新；快照里持久化的 localPath/downloadState 是旧元数据，渲染重新查映射，播放、预加载、分享以 getLocalUri 为准。`getLocalFile` 对 SAF 返回 null，不能把它当作未下载判据。

下载传输先内部 .part，长度验证后 `publishDownload` 复制校验到选中存储；File 使用目标目录 staging 原子移动，SAF 用独立文档；映射提交成功才对外标记完成。统计和删除走 StorageIO；介质不可读时 isDownloaded 可返回 false/统计不计不可读文件，但不会自动删映射或切默认目录。重新授权/插卡可恢复已有位置；普通发布异常可能留孤立文档，不能保证任意时刻无垃圾文件。

## 4. 事务算法与持久决策点

1. 若已有日志，先恢复；恢复仍失败则拒绝覆盖日志。递增 epoch，解析旧根和新根，探测二者读写。恢复默认且根相同直接提示；再次选择同一个用户父目录仍建新独立子目录。
2. 枚举全部来源：快照逻辑项/下载映射，以及旧专用目录中的应用管理残留（例如 hash 前缀、.part、.snapshot-；SAF 专用子目录中的文件）。下载来源须通过 ownedDownload 检查。孤立文件复制但不凭空加入有效索引。
3. 先持久化 `committed=false, sourceRoot, targetRoot, entries=[]`。每项在 create 前先将 `{source,name}` commit，create 后补 `{target}` 再 commit；进程死在两者间可按预期 name 查找回滚。
4. 独立目标名避免覆盖用户已有字节；目标碰撞即停止。逐项 `copyVerified`：64KiB 分块、检查取消、flush、FileOutputStream 才 fsync、关闭后源/目标 SHA-256 比较；不匹配不允许提交。progress 是复制并校验的项数，不宣称逐字节百分比。
5. 提交前再次检查取消；用同一次 SharedPreferences.Editor.commit 同时写新根、完整 map/pointers 及 committed=true 日志，这才是决策点。成功后更新内存/监听。commit=false 时 SharedPreferences 内存也可能已改变，所以显式恢复旧根、旧映射和未提交日志，再走回滚；这不是任意底层磁盘永久失效时的数据库级保证。
6. 调用 recoverStorageMigration 做提交后旧源清理；只清日志列出的、仍位于该根直接文件列表的项目，绝不递归删根目录。清理失败保留日志及 warning，返回「迁移完成」加警告，而不是把已提交切换说成失败。

## 5. 状态、取消与故障恢复矩阵

| 中断点/情况 | 配置与处理 |
|---|---|
| 授权不足、旧根不可用、probe 失败 | 不提交新根；旧记录保留，不改写其他目录 |
| 复制/校验/提交前取消 | 未提交，删除本事务目标，保留源与旧配置；空专用目录可能残留 |
| create 前后进程死亡 | 未提交日志用 target 或 targetRoot/name 恢复，只删目标 |
| 决策点之后进程死亡 | committed 日志只删 source；继续用已提交的新配置 |
| 清理时介质拔除/授权失效 | 保留日志+警告；恢复介质/授权后重启重试；下一次迁移先处理旧日志 |
| 日志损坏/无法持久保存 | 明确警告/失败，不推断哪一侧可删；不能承诺自动恢复所有存储硬件故障 |

取消为协作式 AtomicBoolean；复制分块及提交前检查，不强制中断 ContentProvider 阻塞 I/O 或 SHA 摘要读取。按取消后按钮禁用、弹窗保持「正在取消并保留原目录」直到 rollback 完成，避免 8fd3f39 所修复的过早关闭。worker finally 才释放 busy 标记；Activity 已结束则不更新旧 UI。事务可在进程存活时继续，进程死亡由 singleton 构造在 loadDownloadMap 前先恢复；无持久化后台调度/进度会话恢复承诺。提交后的取消不倒转已经提交的配置。

## 6. 删除边界与非目标

只删应用拥有且日志/映射记录的直接文件，用户所选父目录和无关文件不删。SAF 旧专用目录可保留空壳；不提供既有文件导入、卸载重装恢复、跨设备同步、远端重扫或 provider 的 seek/持久写入担保。迁移只复制本地数据，不向 WebDAV 发送额外请求、不重排/重建播放队列。快照迁移不修复遗留 offline_index 的元数据链路。

## 7. 测试证据分层

- `StorageMigrationTest`：默认路径不变、复制校验保留源和取消保留源；完整事务与下载映射由下述 SAF 集成测试覆盖。
- `SafStorageIntegrationTest`：File→SAF→默认的快照搜索/epoch、下载/无关文件保护、取消与只读、播放器映射/预加载、首项复制后中断、清理失败重启、未提交回滚及已提交源清理。测试 provider 不是实体 SD 卡。
- `SnapshotSearchStorageTest`、`AtomicSnapshotWriterTest` 与下载/删除测试覆盖共享持久层边界；测试源码存在不等于本轮重跑。
- 用户已完成功能验收，但未提供逐项故障注入记录：实体 SD 拔插、所有授权撤销/只读/磁盘满组合、硬断电、全机型 MediaPlayer seek/分享及全部字号视觉审计，均不冒称逐项通过。

## 交付与验收证据（2026-12-13）

- 用户明确确认「下载全部歌曲、复读、快照/下载目录」三项已完成并验收；本次仅文档收尾，保持 v1.71，不改运行代码或版本。
- 验收 APK：`/home/ubuntu/files/DavMusic171_storage_verify.apk`；源码 `8fd3f39db443a081d8e35888f27f0757334dcc94`。
- 源码 CI：[GitHub Actions 49059179592](https://github.com/ByronChengChen/davmusic/actions/runs/49059179592)，父任务已核实 success、远程 main 指向上述 SHA。历史测试报告记录 190 项通过；该数量属于历史报告，不是本次本地重新执行的结果。
- 功能验收不等于所有机型/字号视觉审计、所有文档提供商兼容性或全故障注入通过。本文引用测试源码说明覆盖意图，未在本次运行本地 Gradle。
