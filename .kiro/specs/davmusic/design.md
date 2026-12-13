# Design — davmusic

## v1.71 三项功能验收与规格导航（2026-12-13）

用户已明确确认以下三项完成；旧版本章节作为历史设计保留，涉及本三项的当前状态以此处链接及独立规格为准。本次只对齐文档、保持 1.71，不新增运行代码或重交 APK。

| 已验收功能 | 需求 | 详细设计 | 任务与证据 |
|---|---|---|---|
| 当前目录全部歌曲下载（非递归全库） | [需求](../current-directory-download/requirements.md) | [调用链/状态/并发/发布](../current-directory-download/design.md) | [任务](../current-directory-download/tasks.md) |
| AB 复读 | [需求](../ab-repeat/requirements.md) | [播放器 ownership/保存/边界](../ab-repeat/design.md)、[配色](../ab-repeat/color-design.md) | [任务](../ab-repeat/tasks.md) |
| 独立快照及下载目录 | [需求](../configurable-storage/requirements.md) | [SAF/事务/恢复矩阵](../configurable-storage/design.md) | [任务](../configurable-storage/tasks.md) |

源码 `8fd3f39db443a081d8e35888f27f0757334dcc94`，验收 APK `/home/ubuntu/files/DavMusic171_storage_verify.apk`；[源 CI 49059179592](https://github.com/ByronChengChen/davmusic/actions/runs/49059179592) success 已由父任务核实。历史报告为 190 项通过，非本轮本机重跑。验收不扩大成全机型/字号视觉审计或全故障注入通过；有道笔记等未完成功能保持原未完成状态。


> v1.68 已验收增补：歌词页 AB 复读功能（底部弹窗、按歌曲保存/选择/删除区间、开始/停止、Material Design 3 语义浅深色配色、按钮与区间行至少 8dp 间距）。详细设计见 [AB repeat](../ab-repeat/design.md)。已验收 APK 提交 `13f2b6a`，CI run [43554497840](https://github.com/ByronChengChen/davmusic/actions/runs/43554497840)：158 项测试、0 失败；用户确认复读功能真机测试无问题。

> Android WebDAV 音乐播放器 · 技术设计文档
>
> 本文档描述系统的架构、数据流、接口、数据模型、错误处理与单元测试策略。
> 与 `requirements.md` 中的需求编号（R*、N*）对应。
>
> ⚠️ **动手前请先读 [`AGENTS.md`](../../../AGENTS.md)** —— 那是本项目的**架构决策记录**，
> 记录维护者明确定下的取舍，尤其注意标记 **⛔ 不要加回来** 的已废弃方案
> （如「全局活动服务器 + 切换清缓存」、「失败计数/退避重试」）。
> 本文档描述**系统长什么样**；`AGENTS.md` 描述**为什么这样设计、什么不能改**。两者互补，冲突时以 `AGENTS.md` 为准。
>
> **修订记录**
> - 初版：简化三层 + 单服务器，9 个类 / 2783 行
> - 本次修订（对应代码 v1.30）：新增**多服务器与会话隔离**、**根层级（服务器列表）**、
>   **前台服务与 MediaSession**、**本地离线索引**、**定位当前歌曲**，共 15 个类 / 7634 行
> - v1.43：XML 解析抽成 `WebDAVResponseParser`（纯 JVM 可测），单元测试接入 CI（JUnit + Robolectric，
>   无模拟器），共 18 个类 / 9730 行
> - v1.44：新增全屏歌词页（`LyricsActivity` / `LrcParser` / `LyricLineAdapter`），共 21 个类 / 10368 行
> - v1.45：歌词列表加 96dp 上下留白 + `clipToPadding`，修复首行被顶栏遮挡；副标题改用 `[ar:]`
> - v1.46：歌词搜索（LRCLIB）+ 选中后条件上传同名 `.lrc`，修复 Callback 名称冲突后共 23 个 Java 源文件 / 10791 行
> - v1.47：抽出 `view_player_bar` 供两处复用 + 歌词页播放控制条与双击定位，共 24 个 Java 源文件 / 11053 行
> - v1.48：补齐系统媒体会话 `onSeekTo`，共 24 个 Java 源文件 / 11081 行
> - v1.49–v1.50：夜间色板、主题/图标适配与列表文字色修复
> - 2026-11-01：按 v1.50（`fba3714`，versionCode 150）核对实现；纠正客户端工厂、缓存归属、根列表适配器、歌词布局/双击、线程与测试覆盖描述，标注尚存实现偏差。
>
> v1.56：包含快照原子发布（R6.11）、歌曲搜索（R16）与搜索点击历史（R17）；CI 测试/构建，真机待验收。
> R17：`SearchSongHistoryStore` 私有原子有界持久化；SearchActivity 空查询读历史，点击历史单首队列，搜索结果完整队列；当前配置重建身份、精确 URL/用户名 SHA-256（不含密码）阻止改账户/根路径误播。详见 `../search-song-history/design.md`。
>
> **当前规模口径**：`app/src/main/java/**/*.java` 的 30 个源文件（按文件数，不含内部类、测试、生成代码），逐文件 `splitlines()` 物理行数合计 **11692 行**（含空行/注释）；`MainActivity.java` **3100 行**。历史版本规模仅作为当时记录，v1.46/v1.47 已按相同口径复核。

---

## 1. 架构概览

### 1.1 分层设计（当前版本）

```
┌──────────────────────────────────────────────────────────────┐
│  UI 层                                                        │
│  ├─ ServerConfigActivity    单台服务器配置（首次启动入口）      │
│  ├─ ServerManageActivity    多服务器管理（列表/增删改/进入）    │
│  ├─ MainActivity            根层级 + 文件夹浏览 + 迷你播放器    │
│  ├─ FileListAdapter         文件列表适配器（文件/文件夹两态）  │
│  ├─ ServerListAdapter       服务器管理页列表适配器             │
│  ├─ LyricsActivity / LyricLineAdapter  全屏歌词与高亮行          │
│  └─ PlayerBarController     歌词页播放条绑定（主界面仍自行绑定） │
├──────────────────────────────────────────────────────────────┤
│  业务层                                                        │
│  ├─ WebDAVClient            按服务器实例化的协议客户端           │
│  ├─ MusicPlayer             播放控制 + 播放列表 + 主线程回调    │
│  ├─ MusicService            前台服务 + MediaSession + 通知栏     │
│  ├─ LocalCacheManager       下载缓存 + 快照 + 遗留离线索引       │
│  ├─ LrcParser / LyricsQuery / LyricsSearchClient  歌词解析与搜索  │
│  ├─ WebDAVResponseParser    PROPFIND XML 解析                   │
│  ├─ ServerStore             服务器配置读写与活动服务器解析        │
│  ├─ RemoteLogger            远程日志上报（真机诊断）             │
│  ├─ TrackSorter             列表/队列共用的排序比较器（v1.42）    │
│  └─ HttpDateParser          getlastmodified 解析（RFC/ISO，v1.42）│
├──────────────────────────────────────────────────────────────┤
│  数据层                                                        │
│  ├─ OkHttp                 WebDAV 实例共享传输客户端            │
│  ├─ MediaPlayer            音频解码播放                        │
│  ├─ SharedPreferences      服务器列表 JSON + 活动 id + 下载映射  │
│  └─ 本地文件系统            快照 JSON + 音频文件 + 日志缓冲      │
└──────────────────────────────────────────────────────────────┘
```

**为什么仍不用 MVVM / Room / WorkManager**：主链路（浏览—下载—播放—离线）用 `Activity + 回调 + SharedPreferences + JSON` 已足够表达；引入三者会带来 ViewModel 生命周期、Room schema 迁移、WorkManager 调度等额外复杂度，而对当前需求并非必需。

**与初版的关键结构变化**：

| 变化 | 初版 | 当前 |
|------|------|------|
| 服务器 | 单例 `WebDAVClient`，全局唯一凭据 | **按 `ServerProfile` 实例化**，`clientFor(server)` 取用，凭据不共享 |
| 顶层 | 直接进入 WebDAV 根目录 | **服务器列表即根目录**，进入某台后才显示其 WebDAV 根 |
| 缓存键 | 远程路径 | **`cacheKeyOf(server, path)`**，路径前挂服务器作用域 |
| 播放 | `MediaPlayer` 在 Activity 内 | **MusicPlayer 单例持有播放队列和播放器**，前台服务承载，Activity 只做 UI 绑定 |
| 离线 | 仅文件夹快照 | 快照 **+ 已下载文件的离线索引与目录树重建** |

### 1.2 外部依赖

| 依赖 | 版本 | 用途 |
|------|------|------|
| `okhttp` | 4.12.0 | 唯一的第三方网络库；PROPFIND 自定义方法、GET 流式下载、PUT 上传 |
| `androidx.appcompat` | 1.7.0 | Activity / 主题兼容 |
| `com.google.android.material` | 1.12.0 | Material 组件与主题 |
| `androidx.constraintlayout` | 2.1.4 | 布局 |
| `androidx.recyclerview` | 1.3.2 | 文件列表与服务器列表 |
| `androidx.swiperefreshlayout` | 1.1.0 | 下拉刷新 |
| `androidx.activity` | 1.9.3 | Activity Result API（文件选择、跳转回调） |
| `androidx.media` | 1.7.0 | `MediaSessionCompat` 与媒体通知样式 |

> XML 解析使用 Android 内置的 `XmlPullParser` / DOM，不引入 SimpleXML。JSON 序列化使用 Android 内置 `org.json`，不引入 Gson。

---

## 本次搜索实现（R16，开发中）

- `SearchActivity` 独立于 MainActivity 的目录状态，include 原有播放条并使用 `PlayerBarController`；返回恢复原列表 LayoutManager 状态，不切目录、不重排。
- MainActivity 的 Bundle 保留 serverId、目录/返回栈、搜索返回标记及 LayoutManager Parcelable；先解析已配置服务器再加载，服务器已删则清旧状态回根。AdapterDataObserver 等数据发布后 post 一次性恢复并复核服务器/目录，替代 300ms 定时恢复；未就绪状态跨再次重建保留，普通导航作废旧状态。`test_search_return_jvm.py` 执行原方法（明示 host UI stub），不是 Android 生命周期/Parcelable 编解码验收。
- `SnapshotSearchEngine` 只负责音频/服务器过滤、身份去重、文件名 token AND 匹配与 TrackSorter 排序；不触网、不读 offline_index。静态 Collator 的访问改为同步，允许后台搜索与主线程排序共存。
- `SnapshotSearchController` 单工作线程持有内存 corpus。查询 generation 与 Source revision 在交付时双校验；过期工作不可覆盖新结果。快照变化和服务器配置变更驱动失效，输入仅使用已有内存。
- `LocalCacheManager.loadSearchSnapshots()` 在工作线程枚举持久 `.json`，单份解析失败跳过；发布/删除/清空/汇总串行，继续使用 AtomicSnapshotWriter。清空递增 epoch；MainActivity 发起目录请求时捕获 epoch，通过 saveSnapshotIfCurrent 防止迟到响应复活快照，UI/内存目录缓存发布再次校验。
- `TrackIdentity` 被 MusicPlayer.isSameTrack 委托调用：先隔离 serverId，再比 href / relativePath，避免搜索跨服务器同路径队列误定位。
- 点击时复制完整结果队列；查询、清空、退出不调用播放/队列 API。离线无本地先提示，不替换队列；MusicPlayer 继续本地优先/所属服务器取流，不改网络策略。
- 详细设计及验证边界见 [music-search-design.md](../../../../docs/music-search-design.md)。无新权限/扫描服务/数据库；旧离线浏览键缺口不是本次修复范围。

## 2. 组件设计

### 2.1 WebDAVClient（协议客户端，按服务器实例化）

**职责**：封装 WebDAV 协议细节，把 HTTP/XML 转成 Java 对象。

**设计要点**：

| 要点 | 做法 |
|------|------|
| 实例化 | `WebDAVClient.forServer(ServerProfile)` 按需创建轻量实例；`clientFor(ServerProfile)` 是 MainActivity 的私有包装，不是 WebDAVClient 的方法；底层 `sharedHttpClient` 共享 |
| 认证 | 实例持有该服务器的 URL/用户名/密码，请求时生成 Basic Auth 头 |
| 自定义方法 | OkHttp 的 `Request.Builder.method("PROPFIND", body)` 发起 Depth:1 请求 |
| 超时 | connect 15s / read 60s（对应 N1） |
| 线程 | 常规请求用 `enqueue`；上传错误状态的大小复核通过 `listFolderSync` 在后台同步请求 |
| 取消 | 公开请求方法返回 `void`，不暴露 `Call`；上传界面的取消只清待上传队列，不能中断在途请求 |
| 请求节流 | 遇 429 仅提示，不做自动失败计数与退避（N7，参见 v1.24 决策） |
| 内存缓存 | 位于 **MainActivity** 的 `dirCache` / `dirCacheTime`，TTL 5 分钟；不是 WebDAVClient 或 LocalCacheManager 内部能力（N8） |

**PROPFIND 请求体**（要求服务器返回所需属性）：

```xml
<?xml version="1.0" encoding="utf-8"?>
<D:propfind xmlns:D="DAV:">
  <D:prop>
    <D:displayname/>
    <D:getcontentlength/>
    <D:getlastmodified/>
    <D:getcontenttype/>
    <D:getetag/>
    <D:resourcetype/>
  </D:prop>
</D:propfind>
```

**XML 解析策略**：遍历 `<D:response>` 节点，逐个提取 `<D:href>`、`<D:getcontentlength>`、`<D:getlastmodified>`、`<D:getcontenttype>`、`<D:getetag>`，通过 `<D:resourcetype>` 是否含 `<D:collection/>` 判定文件夹。解析需容忍小写命名空间前缀（`d:`）。

**路径处理**：`href` 需剥离服务器 base 前缀并与相对路径统一，避免路径重复导致 404；拼接 URL 时须做 URL 编码（中文路径必需）。

**过滤规则**（对应 R2.9）：跳过 `.DS_Store`、以 `._` 开头的 macOS 元数据文件、以及路径等于当前目录自身的第一条记录。

**关键方法**：

| 方法 | 说明 |
|------|------|
| `listFolder(path, callback)` | PROPFIND 列目录 |
| `download(remote, dest, progressCb)` | 下载到本地（带进度） |
| `upload(local, remote, progressCb)` | PUT 上传（带进度） |
| `fetchBytes(remotePath, callback)` | 单次 GET 小文件到内存，歌词页自行缓存 |
| `putBytes(remotePath, data, contentType, callback)` | 条件 PUT 歌词，带 `If-None-Match: *` |
| `createFolder(remotePath, cb)` | **MKCOL 新建文件夹**（v1.38，R11.1–R11.4） |
| `deleteRemote(remotePath, isCollection, cb)` | **DELETE 删除远端文件/目录**（v1.36，R11.5–R11.6） |
| `getDownloadUrl(remotePath)` | 拼出可 GET 的完整 URL（含编码） |
| `testConnection(cb)` | 配置页连接测试 |

**写操作的两条防御（真机上踩过）**

- **空路径必须挡住**：`createFolder("")` / `deleteRemote("")` 会退化成对**服务器根目录**发 MKCOL / DELETE，
  因此在客户端入口直接拒绝空路径。
- **响应必须校验实际方法**：重定向会让 OkHttp 把 `DELETE` 改写成 `GET`（301 到带斜杠的规范地址时尤其容易），
  因此回调里要比较 `response.request().method()` 是否仍等于 `MKCOL` / `DELETE`，
  否则会把「其实没删掉」当成成功。

### 2.2 ServerStore / ServerProfile（服务器配置与作用域）

**职责**：管理多服务器的持久化、活动服务器解析与**缓存作用域**。

**ServerProfile 字段**：

```java
public class ServerProfile {
    private String id;        // 唯一标识（UUID）
    private String name;      // 别名（用于展示与去重校验）
    private String url;       // WebDAV 基地址
    private String username;
    private String password;

    public String getDisplayName();  // 展示名（无别名时回落到 host）
    public String getHost();         // 由 url 解析出的主机
    public String getScopeId();      // 缓存作用域标识
    public boolean isComplete();     // 字段是否齐全
    public JSONObject toJson() / static fromJson(JSONObject);
}
```

**ServerStore 设计要点**：

| 项 | 做法 |
|----|------|
| 存储 | SharedPreferences `davmusic_config`：`servers_json`（服务器数组）+ `active_server_id` |
| 读取 | `list()` / `getActive()` / `getActiveScope()` |
| 写入 | `add()`（补 id 后写入）/ `update()` / `setActive()` / `remove()` |
| **回退策略** | `pickActive()`：优先按 `active_server_id` 匹配；**匹配不到则退回列表第一台** —— 服务器可能被删而 id 仍指向它，或 JSON 被外部改坏。绝不允许出现"有服务器却选不出活动服务器"导致跳回配置页 |
| 别名去重 | `isAliasTaken(alias, self)` 阻止重名保存（R1.9） |
| 作用域 | `getScopeId()` 是遗留 URL/用户名派生标识；当前下载/在线快照键由条目的 `serverId` 或 MainActivity 的 `cacheKeyOf(server, path)` 显式构造（R1.10） |

**为什么需要归属键**：两台服务器都可能有 `/music/周杰伦/`，若缓存键只用路径，会互相串扰。当前键使用 `serverId + ":" + path`；遗留离线读写仍有未统一的路径键，见 2.3。

### 2.3 LocalCacheManager（本地状态层）

**职责**：管理三类本地数据 —— **已下载文件**、**文件夹快照**、**离线索引**。下载与在线快照通过调用方传入的 serverId 键隔离；遗留离线索引尚未统一，不能宣称全部隔离。

**设计要点**：

**① 下载文件存储**

| 项 | 做法 |
|----|------|
| 位置 | 默认 `context.getExternalFilesDir(null)/music`，可迁移至 SAF 专用子目录（R4.7 / N6） |
| 命名 | `SHA-256(cacheKey)` 的前 16 位十六进制 + 原扩展名；SAF/迁移可能追加唯一后缀，外部私有目录不可用时报错、不回退 |
| 映射 | serverId:相对路径 → File 路径/content URI，同步提交至 davmusic_cache.download_map |

**② 文件夹快照**（对应 R6.1–R6.6、R6.11）

- 用户每次成功列出某文件夹后，把 `List<WebDAVFile>` 序列化为 JSON 写入本地文件
- `saveSnapshot` 先完成 JSON 序列化，File 目标再委托 Android 无关的 `AtomicSnapshotWriter`：同目录 `Files.createTempFile` 唯一临时文件 → UTF-8 → flush → `FileDescriptor.sync()` → 关闭 → `Files.move(ATOMIC_MOVE, REPLACE_EXISTING)`；不支持原子移动时失败关闭，绝不降级复制/直接覆盖。
- 写入/发布异常时删除本次临时文件，清理异常附加到原异常；目标从未先行截断。进程被杀可能遗留临时文件，普通读取/exists 不把临时文件当快照；原子可见性不承诺断电后的目录项持久性（未 fsync 父目录）。
- LocalCacheManager monitor 串行化快照发布、读取、搜索汇总、删除、清空和迁移；读取经 StorageIO 一次取得完整字节。File 内部原子替换；SAF 写独立不可变文档、回读 JSON 后提交 snapshot_pointers，旧指针对应文档最后清理。迁移/清空递增 epoch 拒绝旧回调。
- 快照键由**作用域 + 文件夹路径**派生
- 目录为 `filesDir/snapshots`；序列化字段：`href`、`relativePath`、`serverId`、`serverName`、`displayName`、`contentLength`、`contentType`、`lastModified`、`etag`、`isCollection`、`downloadState`、`localPath`
- `downloadState` / `localPath` **实际会入快照**；MainActivity 展示前用 `updateFileDownloadStates()` 按 `getCacheKey()` 查询磁盘与映射，覆盖恢复出的本地状态

**③ 离线索引与本地文件树**（对应 R6.7–R6.8）

- 遗留 `indexOfflineFile()` 接口可记录路径、显示名、大小；现下载发布链未写此索引，不能以它代表所有已下载曲目
- `listLocalTree(path)` 把已下载文件**按远程路径归组**重建出目录树，供离线时浏览
- 删除经 deleteDownloadedCopy，成功后清映射及同键 offline_index；历史键不一致造成的旧索引仍不能保证完整重建
- `getOfflineFileCount()` 供"关于"页展示离线文件数

⚠️ **当前代码偏差，未在本次文档审校中修代码**：现下载链路只经 publishDownload 写 getCacheKey 映射，不写遗留 indexOfflineFile；旧版曾按 href 写该索引；`showLocalDownloads()` 仍用裸 `requestPath` 读快照，`listLocalTree()` 用索引裸路径查映射，而在线快照按 `cacheKeyOf(server, path)` 保存。行内本地删除现已按 getCacheKey 查映射；该旧 href 描述不再成立。因此多服务器离线回退、计数和本地删除不能据接口存在就视作已完整实现；`clearAllCache()` 亦未清空 offline_index。

**关键方法**：

| 方法 | 说明 |
|------|------|
| `getInstance(Context)` | 单例 |
| `getLocalUri(String cacheKey)` / `getLocalFile(String cacheKey)` | 当前映射 URI；File 接口对 SAF 返回 null，播放/预加载/分享必须取 URI |
| `isDownloaded(String remotePath)` | 是否已下载 |
| `getDownloadDestination(String)` | 计算下载目标路径 |
| `markFileDownloaded(String, File)` | 记录下载完成 |
| `removeDownloadedFile(String)` | 删除本地文件 + 清除记录（R4.6） |
| `indexOfflineFile(...)` / `removeOfflineIndex(...)` | 离线索引维护 |
| `listLocalTree(String currentPath)` | 由离线索引重建目录树（R6.8） |
| `getOfflineFileCount()` | 离线文件计数 |
| `saveSnapshot(String, List<WebDAVFile>)` / `loadSnapshot(String)` / `deleteSnapshot(String)` / `hasSnapshot(String)` / `clearSnapshots()` | 快照读写 |
| `clearAllCache()` / `getCacheSize()` | 缓存清理 |

> **作用域传入方式**：早期实现依赖 `ServerStore.getActiveScope()` 隐式取值，在多服务器场景下会串扰。当前实现由调用方把作用域（或已拼好的 cacheKey）显式传入。

### 2.4 MusicPlayer / MusicService（播放层）

**职责**：`MusicPlayer` 封装 `MediaPlayer` 与播放列表；`MusicService` 作为前台服务承载播放器，向上提供通知栏/锁屏/耳机控制。

**MusicPlayer 设计要点**：

| 要点 | 做法 |
|------|------|
| **线程模型** | 当前为主 Looper 的 Handler + 主线程 Activity/Service 调用，并无独立播放线程或所有公开方法统一入队机制；`prepareAsync` 异步准备（R9.7 的独立线程描述不等于已实现） |
| **在线播放** | `setDataSource(Context, Uri, Map<String,String> headers)` —— headers 携带 `Authorization`（R5.2） |
| **本地播放** | 直接 `setDataSource(filePath)`，无网络请求（R6.3） |
| 进度更新 | MusicPlayer 的 Handler 每 1 秒发送 `onProgress`；MusicService 播放中另每 1 秒刷新媒体会话；歌词高亮另用 80ms 轮询 |
| 播放列表 | 持有 `List<WebDAVFile>` 与当前索引，支持上一首/下一首 |
| **播放模式** | 顺序播放 / 列表循环（默认）/ 单曲循环 / 随机播放；见下方「播放模式设计」（R5.11–R5.14） |
| **重排队列** | `reorderPlaylist(comparator)` 只重写列表顺序、当前索引与预加载目标，**不碰 MediaPlayer**（R13.5–R13.6） |
| 状态回调 | `OnPlaybackListener`：`onTrackChanged` / `onPlayStateChanged` / `onProgress` / `onPlayModeChanged` / `onError` |
| 错误抑制 | 切歌过程中抑制中间态误报错误（R5.10） |
| 资源释放 | `release()` 停止轮询、释放 MediaPlayer、清空监听器 |

**MusicService 设计要点**（对应 R9）：

| 要点 | 做法 |
|------|------|
| 启动 | `startForegroundService()` → `onCreate` 内 5 秒内必须调用 `startForeground` |
| 通知 | `NotificationCompat.MediaStyle` + 播放/暂停、上一首、下一首 action |
| 通知渠道 | `IMPORTANCE_LOW`（不响铃不震动），`VISIBILITY_PUBLIC`（锁屏可见） |
| 媒体会话 | 使用 **androidx 的 `MediaSessionCompat`**，而非平台版 `MediaSession`。原因：`androidx.media.app.NotificationCompat.MediaStyle` 要求 `MediaSessionCompat.Token`，与平台版 Token 类型不兼容 |
| 按键映射 | `Callback.onPlay/onPause/onSkipToNext/onSkipToPrevious`；耳机单击=播放暂停、双击=下一首、三击=上一首（由系统/耳机固件转换为 MediaSession 回调） |
| **进度同步** | `PlaybackState.position` 是**静态快照**，只在状态变化时更新会导致系统进度条停住。因此每秒周期性刷新 `updateMediaSessionState()` |
| **系统 seek（v1.48）** | actions 声明 `ACTION_SEEK_TO` 并实现 `Callback.onSeekTo(long)`；已知 duration 时夹到 `[0, duration]`，未知时仅保留下界 0，交 `player.seekTo()`；取消旧 `syncPlaybackState` 并延迟 400ms 回写真实位置，不自动播放 |
| 播完续播 | `onCompletion` → 下一首，锁屏/后台状态下同样成立（R9.6） |
| 释放 | `stopSelf()` 结束服务 |

**播放源决策逻辑**（R5.1）：

```
playFile(WebDAVFile file):
    if LocalCacheManager.isDownloaded(file.getCacheKey()):
        → 播放本地文件路径
    else:
        → 播放 getDownloadUrl(file.href)，携带 Authorization 头
```

**播放模式设计**（R5.11–R5.14）：

| 模式 | 一首播完（自动接续） | 用户点「下一首」 |
|------|---------------------|-----------------|
| 顺序播放 | 列表下一首；**最后一首播完停止** | 列表下一首，末尾回到第一首 |
| 列表循环（默认） | 列表下一首；最后一首回到第一首 | 同左 |
| 单曲循环 | **重播当前曲目** | 列表下一首（主动切歌优先于模式） |
| 随机播放 | 随机挑一首（≠ 当前） | 同左 |

默认值取**列表循环**，与本功能实现前的既有行为（顺序播放 + 播完回到开头）一致。

关键实现约束 —— 动这块之前务必读懂，每条都对应一个真实的错法：

1. **决策逻辑只有一处**：`MusicPlayer.nextIndexOf(mode, pos, size, userInitiated)`
   是纯静态函数，**预加载**与**播完切歌**都调它（`userInitiated` 区分两者）。
   任何一处另写一份算法，都会出现"预加载的是 A、状态推进到 B"的错位 ——
   随机模式下表现为界面显示的曲目与耳朵里听到的不是同一首。
2. **单曲循环交给 `MediaPlayer.setLooping(true)`**，而不是靠 `onCompletion` 重播：
   - native 层无缝重播，循环点**不需要重新取流**；
   - 官方文档：当前 player 处于 looping 时，**已设置的 next player 不会被启动** ——
     这给了第二层保险（即使预加载残留也不会打断循环）；
   - 循环标记随实例走（新建/顶替都会复位），因此 `onPrepared` 里必须按当前模式重设。
3. **切模式必须立即生效**，否则用户看到的是"选了单曲循环却还是换歌了"：
   - 已挂载的下一首是按【旧模式】挑的 → 用 `setNextMediaPlayer(null)` 取消
     （文档明确允许用 `null` 表示"播完不接下一首"），再按新模式重挂；
   - **目标没变就不重挂** —— 重挂会重新拉一路流，而服务端对请求量敏感
     （见 AGENTS.md 网络策略），所以先比 `preloadedPosition`/`preparingPosition`；
   - 取消后**不当场 `release()`**：native 层的切换有可能刚刚开始，
     当场释放会掐断刚开始播的那一首。改为记入 `pendingReleasePlayer`，
     在下一个安全点（stop / 切歌 / 释放）回收。
4. **预加载目标必须记下下标**（`preloadedPosition`）：播完时**不能**再用
   `currentPosition + 1` 推进 —— 随机模式下 +1 会让状态与声音对不上，
   且下一次切歌会从错的位置继续。
5. **在途预加载靠代号作废**（`preloadGeneration`）：`prepareAsync()` 是异步的，
   切模式时旧目标可能**正在 prepare**；没有代号，它会在新目标之后挂上去，
   把已经算好的下一首换回旧模式的曲目。回调里代号对不上就丢弃自己。

### 2.5 RemoteLogger（诊断）

**职责**：把关键路径的日志上报到远端，用于真机定位难以复现的问题（尤其是锁屏/后台播放，无法连 IDE 看 logcat）（N9 / R12）。

- 提供 `i` / `w` / `e` 级别方法，带 TAG
- 日志逐条落本地文件并轮转；用户主动 `upload()` 时批量 PUT，独立单线程执行上传，并非周期自动上报
- 典型用途：定位"锁屏后台切歌失败"、"预加载被自己销毁"等仅在真机长时运行下出现的问题
- **上报成功即精确清理该份内容**，避免下次重复上传（v1.34，R12.6）

**端点（R12.1）**

- 端点的「主机:端口」**由用户在 App 内配置**，源码里不含任何收集端地址；
  **未配置时上报直接跳过**，不会去连默认地址 —— 这样源码里就不存在可被指认的收集端
- 用户漏填协议头时自动补 `http://`（v1.37）

**鉴权：HMAC-SHA256，凭据绝不进仓库（R12.2 / R12.3）**

v1.33 由 Basic Auth 改为签名鉴权。原因是一次真实事故：旧实现把「用户名 + 口令」明文写成
`RemoteLogger.ENDPOINTS` 里的常量，而本仓库是公开的 —— 等于把收集端凭据一起公开了。

```
canonical = "PUT\n" + path + "\n" + timestamp + "\n" + nonce + "\n" + sha256hex(body)
signature = hex(HMAC-SHA256(key = 令牌, msg = canonical))
```

请求头：`X-Davmusic-Timestamp` / `X-Davmusic-Nonce` / `X-Davmusic-Body-Sha256` / `X-Davmusic-Signature`

- **令牌由用户手动输入**（菜单 → 设置上报令牌），存在应用私有 SharedPreferences，**从不离开设备**
- 时间窗 ±300 秒；重放靠 nonce 去重（仅验签通过的 nonce 入表）
- 链路上嗅探只能拿到一次性签名：既不能伪造新请求，也不能重放
- **时钟偏移必须显式暴露**（R12.4）：服务端超窗回 `401` + `X-Davmusic-Error: clock_skew`，
  App 据此提示「设备时间不准」，**不得静默失败** —— 否则就退化成「以为传了其实没传」
- 手动上报走 `RemoteLogger.UploadCallback`，结果用 Toast 告知（R12.5）
- 收集端令牌存在仅属主可读的独立文件（权限 600），配置文件只存其路径 ——
  配置文件被复制或贴出也不带出秘密
- ⛔ **不要把任何凭据写回源码**，也不要为「更安全」把签名逻辑挪进 `.so`：
  令牌不在 `.so` 里，HMAC-SHA256 是公开标准，挪进去安全性质不变，只会引入 NDK 代价并与「纯 Java」冲突

**历史**：v1.32 曾同时上报本机与远端两个收集端点互为备份，后收敛为单端点 + 签名鉴权。

### 2.6 UI 层

**ServerConfigActivity**

- 输入框：WebDAV 地址 / 用户名 / 密码 / 别名
- "测试连接"按钮 → `WebDAVClient.testConnection()` → Toast 反馈（R1.4）
- "保存"按钮 → `ServerStore` 持久化 → 返回主界面
- 支持编辑模式：进入时回填当前值（R1.5）

**ServerManageActivity**

- 服务器管理列表（`ServerListAdapter`）：展示别名 / 主机，支持新增、编辑、删除；点击条目由 `onSwitch()` **回传进入目标 id**，不是设置全局活动服务器
- 删除仅 `ServerStore.remove()` 配置；**未同步清理**该服务器的本地下载与快照。MainActivity 回前台发现正在浏览的服务器已删时退回根层级
- `EXTRA_ENTER_SERVER_ID` 是管理页结果 Intent 的 extra，MainActivity 的 Activity Result 回调读出后调用 `enterServer()`

**MainActivity**（3049 行，当前最大的 Java 源文件，v1.50）

| 区域 | 内容 |
|------|------|
| 顶部 | 返回按钮 + 面包屑路径（含服务器名）+ 在线/离线状态标识 |
| 中部 | RecyclerView 列表（**根层级显示服务器列表，进入服务器后显示文件列表**） |
| 底部 | 迷你播放器（曲目名 / 播放暂停 / 上下一首 / 进度条 / 时间） |
| 上传 | 右下角悬浮按钮 `fabUpload`（不在菜单里）；离线或未进入服务器时给提示 |
| 菜单 | **新建文件夹**（仅在已进入某台服务器时可见）、**排序方式**（同上，v1.42）、刷新、服务器管理、定位到当前歌曲、设置/缓存/日志、关于 |

关键逻辑：

- `onBackPressed()`：**三层回退** —— 服务器内非根目录 → 上跳一级文件夹；服务器根目录 → 返回服务器列表；服务器列表 → 交给系统退出（R2.4）
- `currentServer` 为 null 时即处于服务器列表根层级（R2.0）
- 点击文件夹 → 更新路径 → `loadCurrentPath()`；点击音频 → `MusicPlayer.playFile()`（R2.3 / R5.1）
- 单首/目录下载 → DirectoryDownloadTask → CachedTrackDownloader → worker 校验并 publishDownload；主 Handler 显示任务百分比和结算（R4.1 / R4.2 / N2）
- **请求期服务器快照**：请求发出时用 `final ServerProfile serverAtRequest = currentServer` 固化，
  回调里用该实例算 cacheKey；否则用户请求途中切服务器会把 A 的结果写进 B 的作用域（R2.10）
- `loadCurrentPath()`：在线时**5 分钟内存缓存零请求 → 过期缓存先显示再静默刷新 → 未命中时磁盘快照先显示再请求**；网络失败且已有内容时保留缓存，无内容且离线计数大于 0 才尝试 `showLocalDownloads()`（其键偏差见 2.3）
- `locateCurrentTrack()`：仅在当前可见列表内查找并滚动；未命中只提示完整路径，不跨目录跳转（R10）
- 滚动位置需按目录保存/恢复，否则"离线返回后目录看似消失"（v1.20 真因）

**FileListAdapter**

- 一个 `item_file.xml` / ViewHolder，`onBindViewHolder()` 按 `isCollection()` 区分文件夹/文件状态，未覆盖 `getItemViewType()`
- **可见性过滤集中在 `setFiles()`：只保留文件夹与音频**，图片/歌词/文档/系统文件一律丢弃
  （适配器内保留图片与歌词的图标分支，但被过滤挡住、不可达；见 requirements R3.5）
- 音频条目右侧三态 UI：下载按钮（未下载）· 进度条（下载中）· 删除按钮（已下载，**只删本地**）
- **左滑删除作用于远端**（`ItemTouchHelper` + 条目背后红底「删除」）：
  行内已经承载下载状态与进度条，再加按钮会放大误触；删除是破坏性操作，用左滑手势而非按钮
  （v1.36，R11.5）
- **文字色使用资源**：播放中优先 `item_playing_text`；否则 DOWNLOADED/DOWNLOADING 使用 `download_state_downloaded` 语义资源，其他歌名/文件夹使用 `text_primary`；当前实际颜色以浅深色资源为准，不硬编码黑色（v1.50）
- 提供 `updateDownloadState(href, state)` 做局部刷新，避免整表重绘
- **ViewHolder 复用需重置全部状态**，否则出现列表渲染错乱（v1.21 真因）

### 2.7 工具类

| 类 | 职责 |
|----|------|
| `FileUtils` | 扩展名判定（`isAudioFile` / `isImageFile` / `isLyricsFile`）、大小与时长格式化、路径操作 |
| `LyricsQuery` | 文件名 → 搜索关键词（去扩展名与曲目编号，纯逻辑） |
| `LyricsSearchClient` | LRCLIB 搜索与结果解析（只接受带时间轴的版本） |
| `WebDAVResponseParser` | PROPFIND 响应解析（href 剥前缀 / URL 解码 / 剔除目录自身 / 属性与类型判定）；纯静态，不依赖 OkHttp 与 Context，由 `WebDAVClient` 委托调用 |
| `NetworkUtils` | 网络连通性检测、网络类型判定、`getNetworkStatusString` 供 UI 显示在线/离线（R6.4） |

**音频扩展名白名单**（R3.1）：
`mp3` · `m4a` · `flac` · `wav` · `wma` · `aac` · `ogg` · `ape` · `opus`（大小写不敏感）

### 2.8 TrackSorter（排序，v1.42）

**职责**：为**目录列表**与**播放队列**提供同一个比较器。做成独立类而不是各写一份，
是因为两处规则一旦分叉，会出现「界面顺序」与「下一首顺序」不一致 —— 表现为点下一首
跳到了屏幕上不相邻的歌。

| 要点 | 做法 |
|------|------|
| 模式 | `MODE_TIME`（默认，最新在前）/ `MODE_NAME`；持久化在 `player_prefs` 的 `file_sort_mode` |
| 文件夹 | **始终置顶**，组内按当前规则排序（含按时间，R13.4） |
| 时间 | 倒序；`lastModified == 0`（未知）**沉到底部**，不冒充「最旧」 |
| 名称 | 中文 `Collator`（PRIMARY，忽略大小写）+ 数字自然序（`2` < `10`） |
| 确定性 | 时间相同 → 名称 → 相对路径 → serverId，逐级兜底，保证刷新前后顺序稳定 |
| 单点应用 | `FileListAdapter.setFiles()` 每次渲染都排序，因此后台静默刷新不会冲掉偏好 |

**时间数据必须是真的**：`WebDAVClient` 曾把 `getlastmodified` 读出来后**丢弃**，
改设 `System.currentTimeMillis()`，等于「文件时间 = 这次列目录的时刻」。现在由
`HttpDateParser` 解析（RFC 1123 / RFC 850 / asctime / ISO-8601，整串消费完才算成功），
解析失败返回 0。⛔ 不要改回 `now()` —— 时间排序会立刻退化成「随机」。

**重排播放队列的约束**（`MusicPlayer.reorderPlaylist`）：

1. 只排**现有队列**，不拿可见列表重建 —— 队列可能含别的目录的条目，覆盖会丢条目，
   甚至让 `getCurrentTrack()` 变 null（迷你播放器空白）。
2. 当前索引按 `isSameTrack` 重新查找，**不能沿用旧下标**。
3. 预加载按**曲目身份**判断，不按下标：`setPlayMode()` 那种下标比较只在顺序未变时成立。
   目标变了才 `cancelPreloadedTrack()` + `prepareNextTrack()`；目标没变只改
   `preloadedPosition`，避免白拉一路流。正在 prepare 中的目标一律取消重来
   （其 `onPrepared` 捕获的是旧下标，无法安全重映射）。
4. 全程不 stop / reset / release 当前播放器，也不调用 `playFile()`（R13.5）。

### 2.9 LyricsActivity（全屏歌词，v1.44）

| 件 | 职责 |
|----|------|
| `LyricsActivity` | 全屏页面：加载歌词、80ms 轮询 `getCurrentPosition()`、行号变化时滚动居中 |
| `LrcParser` | 纯逻辑：LRC 解析 + 编码回退 + 同名 `.lrc` 路径推导（纯 JVM 可测） |
| `LyricLineAdapter` | 只负责「哪一行高亮」；滚动由 Activity 控制 |
| `PlayerBarController` | 播放控制条绑定：进度拖动、播放/暂停、切歌、模式；拖动中抑制自动刷新 |
| `WebDAVClient.fetchBytes` | 单次 GET 到内存：不落盘、不计数、不重试；404/403 由调用方当「无歌词」 |

**数据获取**：列表过滤掉了歌词条目（R3.5），所以不知道文件是否存在。做法是按同名规则
直接拼出路径 GET 一次（`歌.mp3 → 歌.lrc`），404/403 → 「暂无歌词」，其它错误 → 「加载失败」。
⛔ 不要为此去列目录：一次多目录 PROPFIND 换一个「可能不存在」的文件，违背请求预算。

**同步**：`MusicPlayer.onProgress` 是 1 秒一次，不能用来驱动滚动；页面用 80ms 轮询
（纯内存读）+ `findViewByPosition` 计算 dy 后 `smoothScrollBy`。轮询只在 `onStart`/`onStop`
之间运行。切歌由 `onTrackChanged` 触发重载，请求返回时用「当前 key 是否还是发起时那首」
丢弃过期结果。

**布局约束**：v1.45 曾为上下各 96dp；v1.47 改为 RecyclerView **上 72dp / 下 48dp** padding + `clipToPadding=true`，下方另有固定 **78dp** 播放条。顶栏仍为覆盖层。居中目标 = `padTop + max(0, (可用高度 - 72dp 行高) / 2)`；目标行不在屏幕上时先 `scrollToPositionWithOffset(index, padTop)`，下一帧再 `scrollBy` 精修。

**编码**：BOM → 严格 UTF-8 → GB18030 → 宽松 UTF-8。顺序不能变：GB18030 几乎不会解码
失败，放在严格 UTF-8 之前会把所有 UTF-8 文件抢走。

**缓存**：`filesDir/lyrics/<sha256(key) 前 16 位>.lrc`，先写 `.tmp` 再 rename；「清空缓存」
一并删除该目录（`LocalCacheManager.clearAllCache`）。

**歌词搜索（v1.46）**：`LyricsSearchClient` 调 LRCLIB `/api/search?q=`。选它是因为公开、免密钥、
允许客户端调用，且中文曲库实测可用；⛔ 不要换成网易云/QQ 音乐的非官方接口。
`LyricsQuery.fromFileName` 只做保守规范化（去扩展名、去 `10 `/`第10首` 前缀），
**不拆「歌手 - 歌名」**：拆错比不拆更糟，用户在弹窗里能自己改关键词。
搜索按钮仅在无歌词或加载失败状态显示（已有可用歌词时状态容器隐藏），无当前曲目时不提供搜索。
请求携带 User-Agent / Accept，独立 OkHttpClient connect 10s / read 15s；结果排除纯音乐与 `syncedLyrics` 空白条目，按与当前曲目
时长差排序。选中后先写本地缓存并显示，再 `putBytes` 上传到同目录同名 `.lrc`；
上传用 `If-None-Match: *`，遵守该条件的服务器已有同名文件返回 412 → 提示未覆盖；上传失败不撤销本地缓存。**部分 WebDAV 驱动可能忽略条件头，不能保证服务端绝不覆盖**；入口也未强制先得到 404（403/其它加载错误亦能进入搜索）。搜索请求回调没有曲目 key 校验，选中时作用于当时的 `loadedKey` / 当前曲目，搜索期间切歌仍是待修风险。
单次请求、429 即停，符合 AGENTS.md 的网络克制。

**播放控制条（v1.47）**：把主界面的迷你播放器整块抽成 `view_player_bar.xml`，两处 `<include>`
同一份布局（内部控件 id 一致；主页面 include id 为 `miniPlayerLayout`，歌词页为 `playerBar`）。**仅共享布局，不共用绑定控制器**：MainActivity 沿用自身监听与绑定；歌词页的绑定逻辑放在
`PlayerBarController`：拖动进度条期间屏蔽 `onProgress` 回写、松手调用 `seekTo`；构造时注册播放监听并刷新，歌词页 `onDestroy()` 调 `release()` 移除监听，避免持有已销毁 Activity。

**双击定位（v1.47）**：`GestureDetector` 挂在 RecyclerView 的 `onInterceptTouchEvent`
（返回 false，不影响滚动），`findChildViewUnder` + `getChildAdapterPosition` 找被双击的行，取该行 `timeMs`，**不是调用 `LrcParser.indexAt()`**（后者用于 ticker 按播放进度找当前行）。按用户要求**只 seek 不播放**；立即高亮/居中目标行并屏蔽 ticker 1000ms。准备中、duration ≤ 0、目标 ≥ duration − 300ms 会提示；未命中行或 adapter 下标无效则直接返回。

### 2.10 系统深色模式（v1.49–v1.50）

- `Theme.DavMusic` 继承 `Theme.MaterialComponents.DayNight.DarkActionBar`，`Theme.DavMusic.NoActionBar` 继承它并显式关闭 ActionBar。随系统夜间配置选择 `values/colors.xml` / `values-night/colors.xml`；没有 App 内手动主题切换项。
- 夜间背景 `#121212`、表面 `#1E1E1E`、播放条 `#1A1A1A`、正文 `#E6FFFFFF`，播放行背景 `#16283D`；主题补 `colorSurface` / `colorOnSurface` / `colorOnBackground` / `colorError`，对话框 windowBackground 使用 surface。
- 16 个普通矢量图标改用 `@color/icon_normal`，列表 ripple 使用 `@color/ripple`。MainActivity 与歌词搜索弹窗使用 AppCompat AlertDialog，配合已有服务器页面弹窗跟随 DayNight；不把全部平台对话框都视为已替换（MainActivity 仍使用平台 ProgressDialog）。
- v1.50 修复 FileListAdapter 两处绕过主题的 `android.R.color.black`，文件夹名与普通文件名改用 `R.color.text_primary`；该修复是历史记录；当前适配器仍按下载状态选择 download_state_downloaded 语义资源，实际颜色由当前色板决定，播放高亮保留。

---

## 3. 数据模型

### 3.1 WebDAVFile

```java
public class WebDAVFile {
    private String href;            // 原始 href，跨服务器不唯一
    private String relativePath;    // 解码、剥 basePath 后的相对路径
    private String serverId;        // 条目归属与缓存隔离
    private String serverName;      // 来源别名
    private String displayName;     // 显示名称
    private long contentLength;     // 字节数
    private String contentType;     // MIME
    private long lastModified;      // 时间戳
    private String etag;            // 版本标识（用于快照更新判定）
    private boolean isCollection;   // true = 文件夹
    private DownloadState downloadState;  // 入快照，展示前重查
    private String localPath;       // 入快照，展示前重查

    public enum DownloadState {
        NOT_DOWNLOADED, DOWNLOADING, DOWNLOADED
    }
}
```

**设计说明**：`downloadState` 与 `localPath` 实际会写入快照，MainActivity 渲染前通过 `updateFileDownloadStates()` 按 `file.getCacheKey()` 重新核验本地状态。`getCacheKey()` 为 `serverId + ":" + relativePath`；无 serverId 的旧条目回退 relativePath。

### 3.2 服务器配置（持久化模型）

```
SharedPreferences "davmusic_config"
  ├─ servers_json      → JSON 数组，元素为 ServerProfile 序列化对象
  └─ active_server_id  → 当前活动服务器的 id

ServerProfile (JSON)
  ├─ id        唯一标识
  ├─ name      别名（展示 + 去重）
  ├─ url       WebDAV 基地址
  ├─ username
  └─ password
```

**当前归属键**：条目下载/歌词用 `WebDAVFile.getCacheKey()`，目录内存缓存/在线快照用 MainActivity 的 `cacheKeyOf(server, path)`：

```
trackCacheKey = serverId + ":" + relativePath
folderCacheKey = serverId + ":" + requestPath  // 空路径先转为 "/"
```

**设计含义**：同一远端路径在不同服务器下必然得到不同的 cacheKey，因此：
- 快照不会被跨服务器误读（A 的 `/music/` 不会覆盖 B 的 `/music/`）
- 下载映射不会撞车（两台服务器都有 `/a.mp3` 时各存各的）
- 删除服务器目前仅删除配置，未按 serverId 清理本地数据；离线裸路径键偏差见 2.3

`ServerProfile.getScopeId()` 仍保留：URL（trim/小写）+ `|` + 用户名（trim）做 SHA-256，取前 12 位十六进制，不含密码；它不是上述当前键的前缀。

**旧键兼容**：`server_url` / `username` / `password` / `is_configured` 不仅用于迁移读取，`ServerStore.save()` 仍将遗留活动配置镜像写回；当前浏览/播放不靠该指针切换来源。

### 3.3 播放列表

不单独建类，直接用 `List<WebDAVFile>` + 当前索引表示。播放列表来自"当前文件夹的全部音频文件"，简化了跨目录队列的复杂度。

**与初版的差异**：播放列表由 `MusicPlayer` 单例（进程级）持有，跨 Activity 生命周期存活，Activity 销毁重建不影响播放；播放器由 `MusicService` 前台服务托管，通过 MediaSession 与系统媒体控制中心保持同步。

**与目录列表的关系**：播放列表是**点击播放那一刻的快照**（只含音频）。之后刷新目录、切换目录都不会改动它；
排序改变时按 R13.6 重排这份队列，而不是用可见列表覆盖。

---

## 4. 数据流

### 4.0 启动与根层级（对应 R1、R2.0）

```
应用启动
  → ServerStore.list() 有服务器？
      ├─ 无 → ServerConfigActivity 强制配置（R1.1）
      └─ 有 → 首台配置初始化遗留兼容客户端字段（不等于全局活动服务器）
              → MainActivity 进入根层级：currentServer = null
                  → showServerRoot() 构造虚拟 WebDAVFile 文件夹，交 FileListAdapter
                  → 用户点击某台 → currentServer = 该 profile
                                    → enterServer() → 以其 WebDAV 根为当前路径 → loadCurrentPath()
```

### 4.1 浏览文件夹（在线）

```
用户点击文件夹
  → MainActivity.loadCurrentPath()（currentPath 已更新）
  → final ServerProfile serverAtRequest = currentServer   ← 固化，防请求途中切换（R2.10）
  → final String cacheKey = cacheKeyOf(serverAtRequest, path)   ← 作用域隔离
  → WebDAVClient.listFolder(path, callback)
  → PROPFIND Depth:1 → 解析 XML → List<WebDAVFile>
  → 过滤系统文件 + 按类型分组排序
  → LocalCacheManager.saveSnapshot(cacheKey, files)   ← 落快照（带 serverId）
  → LocalCacheManager.isDownloaded() 标注每个条目的下载状态
  → FileListAdapter.setFiles(files) → 渲染（按映射核验下载状态，使用当前主题语义资源）
```

### 4.2 浏览文件夹（离线，对应 R6.2 / R6.5 / R6.8）

```
用户点击文件夹
  → MainActivity.loadCurrentPath()
  → NetworkUtils.isNetworkConnected() == false
  → 降级链：
      ① LocalCacheManager.loadSnapshot(path)   ← 曾在线访问过
      ② LocalCacheManager.listLocalTree(path)  ← 仅凭已下载文件重建目录树（R6.8）
      ③ 都没有 → 提示"该文件夹无本地快照，需联网加载"（R6.5）
```

### 4.2.1 网络恢复（对应 R6.10）

```
MainActivity.onResume() 检测到此前离线、现在联网
  → refreshOfflineFlag() 复位 → loadCurrentPath()
  → 用服务器结果覆盖快照与列表（从本地视图切回在线视图）
```

没有 NetworkUtils 的实时网络回调；每次加载前也会复位离线标志。在线缓存优先次序见 2.6，离线键偏差见 2.3。

### 4.3 下载音乐（对应 R4）

```
用户点击单首/当前目录下载
  → MainActivity.startDownloads → DirectoryDownloadTask（音频快照、去重、串行）
  → CachedTrackDownloader 按 serverId 下载到唯一 .part
  → 进度 post 主 Handler → DownloadTaskDialog 百分比与汇总
  → worker 长度检查 → LocalCacheManager.publishDownload（File/SAF 复制校验与映射提交）
  → 主 Handler 成功/失败结算 → 继续下一首；当前列表重新查状态，不改变播放队列
  → 取消只停剩余；失败清临时文件、记录错误、无自动重试
```

### 4.4 播放与后台保活（对应 R5.1、R9）

```
用户点击音频条目
  → MusicService 启动（startForegroundService）+ 创建媒体通知与 MediaSession（R9.1–R9.3）
  → MusicPlayer.setPlaylist(当前文件夹的音频列表, 点击项索引)
  → MusicPlayer.playFile(file)   ← 由主线程调用，非独立播放线程（见 2.4）
      → LocalCacheManager.isDownloaded(file.getCacheKey())?
          是 → setDataSource(Context, getLocalUri(cacheKey))         ← 无网络请求
          否 → setDataSource(uri, headers={Authorization})  ← 流式播放
  → onTrackChanged / onPlayStateChanged → MainActivity 更新迷你播放器
  → MusicPlayer 定时进度回调（1s） → 更新进度条与时长显示
  → updateMediaSessionState() 每秒刷新 → 系统媒体控制中心进度条持续走动（R9.5）

曲目播完
  → 预加载已挂上（setNextMediaPlayer）：native 层无缝接续，回调里只同步状态，
    索引推进到【预加载时记下的 preloadedPosition】（随机模式下不能 +1）
  → 未预加载（首次播放 / 预加载失败 / 单曲循环 / 顺序播放到底）：
    nextIndexOf(mode, pos, size, userInitiated=false) 决定下一首；返回 -1 则停止
  → 该行为在锁屏/后台（Activity 已销毁）下同样成立（R9.6）

用户点击播放模式按钮
  → MusicPlayer.cyclePlayMode() → setPlayMode()
  → 1) desired = nextIndexOf(新模式, pos, size, false)
     2) desired 与已有目标（preloadedPosition/preparingPosition）不同时：
        setNextMediaPlayer(null) 取消旧目标 → 按新模式重挂预加载
     3) 按模式设置 setLooping（单曲循环 = true）
  → onPlayModeChanged → MainActivity 换图标；模式写入 SharedPreferences（R5.13）
  → 单曲循环下当前曲目在 native 层无缝重播，循环点不产生新的取流请求（R5.12）

用户从通知栏/锁屏/蓝牙耳机操作
  → MediaSessionCompat.Callback（onPlay / onPause / onSkipToNext / onSkipToPrevious / onSeekTo）
  → MusicPlayer 对应动作（主动切歌优先于播放模式，见 R5.14）
  → 系统 seek 后延迟 400ms 同步 PlaybackState（v1.48）
```

### 4.5 上传（对应 R7）

```
用户点击上传按钮 → 系统文件选择器 → 选中文件
  → SAF 可多选任意文件（*/*）或选择音频（audio/*），不强制扩展名校验（R8.1）
  → 复制到私有临时缓存，串行 WebDAVClient.upload(localFile, 当前目录 + 文件名, progressCallback)
  → 进度回调 → 更新 UI（R7.3）
  → 成功 → 使目录缓存失效并重新 loadCurrentPath() 刷新列表（R7.4）
  → 失败 → Toast 提示（R7.5）
```

### 4.6 定位到当前歌曲（对应 R10）

```
用户在"更多"菜单选择"定位到当前歌曲"
  → 取当前播放曲目（无则提示，R10.2）
  → 在当前可见列表按 MusicPlayer.isSameTrack 查找
  → 命中：平滑滚动到条目，沿用播放高亮（R10.3）
  → 未命中：Toast 显示服务器别名与完整路径，不加载其它目录
```

### 4.7 进入另一台服务器（对应 R1.7、R1.10）

```
用户从服务器根列表点击另一台，或从管理页点击条目回传 EXTRA_ENTER_SERVER_ID
  → MainActivity.enterServer(profile)，更新 currentServer 与目录栈
  → loadCurrentPath() 按目标服务器请求，使用 serverId 缓存键
  → 旧服务器的快照/下载映射保持独立，不受影响
```

浏览不需要 `ServerStore.setActive()`，不清播放队列或全部缓存；active_server_id 仅属遗留持久化兼容。

### 4.8 改变排序方式（对应 R13）

```
用户在"更多"菜单选择"排序方式" → 选定"按修改时间"或"按名称"
  → TrackSorter.setMode() 持久化（全局一份）
  → FileListAdapter.setSortMode()：对内存里的可见列表重排 + notifyDataSetChanged（不发请求）
  → MusicPlayer.reorderPlaylist(TrackSorter.comparator(mode))
        · 按 isSameTrack 重新定位 currentPosition
        · 预加载按曲目身份比对：同一首只改下标，不同则 cancel + prepareNextTrack
        · 不碰 MediaPlayer，正在播的歌继续播（R13.5）
  → post 到下一帧后 scrollToPositionWithOffset(当前曲目, 视口 1/3)（R13.7）
  → 当前曲目不在本目录时 scrollToPosition(0)
```

---

## 5. 接口契约

### 5.1 回调接口

```java
// WebDAVClient 通用回调
public interface WebDAVCallback<T> {
    void onSuccess(T result);
    void onError(Exception e);
}

// WebDAVClient 进度回调（下载/上传）
public interface ProgressCallback {
    void onProgress(int progress);       // 0-100
    void onSuccess(Object result);
    void onError(Exception e);
}

// MusicPlayer 播放状态回调
public interface OnPlaybackListener {
    void onTrackChanged(WebDAVFile track);
    void onPlayStateChanged(boolean isPlaying);
    void onProgress(int position, int duration);
    void onPlayModeChanged(int mode);     // 见 MODE_* 常量（R5.11）
    void onError(String error);
}
```

### 5.2 线程契约

| 操作 | 线程 | UI 更新方式 |
|------|------|------------|
| 网络请求 | OkHttp 异步回调线程 | 调用方用 `runOnUiThread` |
| 文件下载 | ExecutorService 发起，OkHttp 回调线程写文件 | 成功/失败 mainHandler.post；进度当前仅日志 |
| 歌词搜索/字节 GET/PUT | OkHttp 回调线程（校验失败可同步回调） | LyricsActivity 用 runOnUiThread；普通 upload 的进度另已切主线程 |
| MediaPlayer 操作 | 主线程 | 直接更新 |
| 进度轮询 | Handler（主线程） | 直接更新 |

**目标原则**（N2）：阻塞操作应后台化，View 操作应在主线程。但当前歌词缓存读写、部分快照读取仍在 UI 路径同步执行，MediaPlayer.setDataSource 也由主线程调用，不能宣称所有 I/O 已后台化。

---

## 6. 错误处理

| 场景 | 处理策略 | 需求 |
|------|---------|------|
| 网络不可用 | 降级链：快照 → 本地离线索引 → 提示 | R6.2 / R6.5 / R6.8 |
| 认证失败（401） | 连接测试反馈失败；目录加载走通用错误/缓存回退，未自动跳配置页 | R1.4 |
| 目录不存在（404） | 通用 HTTP 错误/缓存回退，未专门返回上级 | R2.8 |
| 服务器错误（5xx） | 显示状态码 + 可读提示 | R2.8 |
| **限流（429）** | **仅 Toast 提示，不自动重试**（避免失败计数与退避和服务器限制自锁，见 v1.24 决策） | N7 |
| XML 解析失败 | DOM 语法错误使整次请求失败；缺 href 跳过条目，坏大小忽略，坏日期置 0；合法 XML 无 response 返回空列表 | R2.8 |
| 下载中断 | 状态回退并提示，未清理半成品 destFile | R4.8 |
| 上传失败 | Toast 提示，不影响其他功能 | R7.5 |
| **新建文件夹失败** | 按状态码提示：`401`/`403`/`429` 与删除同源；`405` 同名已存在或服务端不支持；`409` 父目录不存在；`415` 不接受请求体（v1.38） | R11.4 |
| **远端删除失败** | 按 `401` / `403` / `429` 给出可排障提示（v1.36） | R11.6 |
| **写操作被重定向** | 校验 `response.request().method()` 仍是 `MKCOL`/`DELETE`，避免把 GET 的 2xx 当成写成功 | R11.2 / R11.5 |
| 播放失败（格式不支持/网络断） | `onError` 回调 → 提示与日志，未自动跳过下一首 | R5.7 |
| **切歌过程中的中间态错误** | **抑制误报**，不弹错误提示（v1.26 修复） | R5.10 |
| 缓冲态 | 保持稳定不崩溃，缓冲结束继续播放 | R5.9 |
| 超时 | connect 15s / read 60s，超时按网络错误处理 | N1 |
| **活动服务器 id 失效** | **回退到列表第一台**，不跳回配置页 | R1.8 |
| **请求途中切换服务器** | 回调按请求发出时的服务器实例算 cacheKey，不污染新作用域 | R2.10 |
| **列表渲染错乱** | ViewHolder 复用时重置全部状态（v1.21 真因） | R2.2 |
| **离线返回后条目消失** | 按目录保存/恢复滚动位置（v1.20 真因） | R2.5 |

---

## 7. 已知技术风险

| 风险 | 影响 | 缓解 |
|------|------|------|
| WebDAV 服务器实现差异 | PROPFIND 响应结构不一 | namespace-aware DOM 按 DAV: URI 匹配任意前缀；坏 XML 整次失败；合法 XML 无 response 返回空列表，存在误写空快照风险 |
| 在线流式播放需 `Authorization` 头 | 若服务器重定向到 CDN，headers 可能丢失 | 已实测目标服务器支持 Range 与 302 回源，需真机验证 |
| MediaPlayer 对流式的缓冲 | 弱网下可能卡顿 | 提示用户下载后离线播放（这也是产品设计的核心动机） |
| 快照与真实内容不一致 | 离线看到已删除的文件 | 快照带 `lastModified`；在线时以服务器结果为准并覆盖快照；并补离线索引以兜底 |
| **多服务器缓存串扰** | A 服务器的快照/下载被 B 读到 | 下载/在线快照用 **serverId 前缀**，请求期固化 `serverAtRequest`；遗留离线路径键仍有缺口，见 2.3（R1.10 / R2.10） |
| **Android 后台限制** | 切后台/锁屏播放被系统杀死 | **已实现前台服务 + 媒体通知**（v 前台服务提交）；配合 `WAKE_LOCK` |
| **锁屏/后台事件难以复现调试** | 无法连 IDE 看 logcat | **RemoteLogger 远程日志上报**，从真机回收日志定位根因 |
| **`startForeground` 超时** | 服务启动 5 秒内未调用会 ANR/崩溃 | `onCreate` 中立即调用 `startForegroundCompat()` |
| **MediaSession 类型不兼容** | 平台版 Token 无法用于 androidx MediaStyle | androidx.media 依赖实际提供 `android.support.v4.media.session.MediaSessionCompat`，不是不存在的 androidx.media.session 包 |
| **系统媒体进度条不动** | `PlaybackState.position` 是静态快照 | 每秒周期性 `updateMediaSessionState()`（R9.5） |
| 大量文件时列表卡顿 | 目录含数百音频 | RecyclerView 复用 + 局部刷新（`updateDownloadState`）而非整表重绘 |
| 离线索引与磁盘/映射不一致 | serverId 与 href 键混用使已下载曲目无法离线列举；删除后索引残留 | 已知偏差见 2.3；`removeDownloadedFile()` 未调用 `removeOfflineIndex()`，不应视为已缓解 |
| **CI 构建环境变更** | `sdkmanager` 移除 `tools` 包导致 SDK 安装失败 | 工作流已适配（不再安装 `tools`）；见 tasks.md 任务 10 |
| **切模式撞上"曲目刚结束"的竞态** | 在 native 层已切换、而 `onCompletion` 尚未派发的极窄窗口内切模式：此时 `setNextMediaPlayer(null)` 已撤不回那次切换，被记为"待回收"的实例可能在下一个安全点被释放，表现为新曲目短暂中断后重新开始 | 窗口为毫秒级，且**状态最终一致**（不会错播曲目、不会崩）；单曲循环另有 `setLooping` 兜底。已列入真机验证项 |

---

## 8. 单元测试策略

### 8.1 可测试性设计

当前不做依赖注入，但通过**纯函数抽取**和**接口隔离**保留可测性：

| 可测单元 | 测试方式 |
|---------|---------|
| `FileUtils` 的扩展名判定 | 纯函数，输入字符串 → 断言布尔值，无需 Android 环境 |
| `FileUtils` 的大小/时长格式化 | 纯函数，覆盖边界值（0、负数、超大值） |
| `WebDAVClient` 的 XML 解析 | 已抽成 `WebDAVResponseParser`，用样例 XML 断言结果（纯 JVM） |
| `ServerProfile` 的 JSON 往返 / `getScopeId` | 纯函数，构造对象 → 序列化 → 反序列化 → 断言字段一致 |
| `ServerStore.pickActive` 的回退逻辑 | 私有纯逻辑，可经 getActive + Robolectric 间接测；失效 activeId 的直接分支尚无现有用例 |
| `LocalCacheManager` 的 JSON 序列化 | 构造 `List<WebDAVFile>` → 序列化 → 反序列化 → 断言字段一致 |
| `LrcParser` 的解析与编码 | 纯函数：文本 → 行列表；字节 → 文本（编码回退顺序不能错） |
| `LocalCacheManager.listLocalTree` 的目录重建 | 给定离线索引条目集合 → 断言重建出的树结构 |
| `NetworkUtils` 的判断逻辑 | 依赖 `Context`，需 Robolectric 或仪器测试 |

### 8.2 测试用例清单

**`FileUtilsTest`（JUnit，纯 JVM —— 已实现，9 个用例）**

| 用例 | 输入 | 期望 |
|------|------|------|
| 识别 mp3 | `"song.mp3"` | `true` |
| 识别 m4a | `"01 黄色月亮.m4a"` | `true` |
| 大小写不敏感 | `"SONG.MP3"` | `true` |
| 拒绝非音频 | `"cover.jpg"` | `false` |
| 拒绝无扩展名 | `"README"` | `false` |
| 中文文件名 | `"02 被动.m4a"` | `true` |
| 格式化大小 | `7793636` | `"7.4 MB"` |
| 格式化 0 字节 | `0` | `"0 B"` |
| 提取扩展名 | `"a.b.mp3"` | `"mp3"` |
| 去扩展名 | `"01 黄色月亮.m4a"` | `"01 黄色月亮"` |

**`WebDAVResponseParserTest`（JUnit，纯 JVM —— 已实现，13 个用例；下表区分已有断言与待补样例）**

| 用例 | 说明 |
|------|------|
| 解析文件夹响应 | 含 `<D:collection/>` 的条目 → `isCollection() == true` |
| 解析文件响应 | 含 `<D:getcontentlength>` 的条目 → 大小正确 |
| 解析中文路径 | `href` 为 URL 编码的中文 → 正确解码为可读名称 |
| 跳过自身条目 | 响应首条通常是目录本身 → 应被过滤 |
| 过滤 `.DS_Store` | macOS 元数据文件 → 不出现在结果中 |
| 过滤 `._` 前缀 | `._.DS_Store` → 被过滤 |
| 空目录（待补独立样例） | 仅含自身条目 → 返回空列表；现有 dropsTheDirectoryItself 为含文件的混合响应 |
| 命名空间变体（待补） | 前缀按 URI 解析，但现有 fixture 均用 D:，没有小写/无前缀专门断言 |

**`ServerStoreTest`（Robolectric —— 已实现，12 个用例；包括 ServerProfile JSON/scopeId，仓库没有独立 ServerProfileTest）**

| 用例 | 说明 |
|------|------|
| JSON 往返 | `toJson` → `fromJson` → 各字段一致 |
| scopeId 稳定性 | 同一 profile 多次调用 `getScopeId()` 结果一致 |
| scopeId 区分性 | 两台不同 url 的服务器 → scopeId 不同 |
| 展示名回落 | 无别名时 `getDisplayName()` 回落到 host |
| 活动服务器匹配 | activeId 命中 → 返回该台 |
| 删除活动服务器 | remove() 将指针转到首台；未直接覆盖「存储中 activeId 已失效」的 pickActive 分支（R1.8） |
| 空列表 | 无服务器 → `getActive()` 返回 null |
| 别名重复检测 | 与其它服务器同名 → `isAliasTaken` 返回 true |

**`AtomicSnapshotWriterTest`（纯 JVM，新增 7 个用例，待 CI）**

共享 `AtomicSnapshotWriterChecks` 的真实文件检查：新建（中文/emoji）、长→短覆盖、写中 IOException 保留旧文件、首次失败不发布、发布前可读旧文件、move 失败、并发读写；成功/失败均检查临时文件清理。该 Checks 的 main 可独立 javac/java 运行，不依赖 JUnit / Android SDK。

本地证据：旧直接覆盖 baseline 在注入写中失败后读到 `{partial`（RED）；新 helper 的 7 场景均 PASS，包括 3 写线程共 450 次发布与 3 读线程共 450 次读取。额外复现旧读取 stat/open 竞争后，改用一次打开完整读取。JUnit/Robolectric、APK 与 Android 真机尚未运行，不将主机文件系统结果等同于 Android 验收。

**`LocalCacheManagerTest`（Robolectric —— 已实现，8 个用例，其中新增并发读写待 CI）**

| 用例 | 说明 |
|------|------|
| 快照存取往返 | `saveSnapshot` → `loadSnapshot` 字段一致 |
| 快照字段保真 | 序列化**包含** `downloadState` / `localPath`（v1.29 起为恢复后的状态一致而保留）；仓库实现与旧设计不同，以本条为准 |
| 快照缺失 | `loadSnapshot` 返回 null |
| 空目录快照 | 空列表持久化，区别于无快照 |
| 删除快照 | `deleteSnapshot` 后读回 null |
| 快照覆盖更新 | 重复 `saveSnapshot` 同路径 → 内容被覆盖而非追加 |
| **目录间隔离** | 不同 folderPath 的快照互不影响；删除一个不影响另一个 |
| **损坏 JSON 降级** | 半截 JSON → `loadSnapshot` 返回 null，不崩溃 |
下载映射、文件删除、离线索引同步与目录树重建尚无该测试类的用例；方法存在不等于已测。

**`LrcParserTest`（JUnit，纯 JVM —— 已实现，21 个用例）**

| 用例 | 说明 |
|------|------|
| 基础解析 | `[00:01.00]第一句` → 1000ms + 文本 |
| 毫秒位数 | `.5` / `.50` / `.500` 都是 500ms |
| 冒号小数 | `[00:01:23]` → 1230ms（少数生成器格式） |
| 一行多标签 | `[00:10.00][01:20.00]副歌` → 展开为两条 |
| offset | 正数提前、负数延后；不得产生负数时间 |
| 元信息 | `[ti:]/[ar:]/[al:]/[by:]` 不产生歌词行；`artist()` 取 `[ar:]` |
| 排序 | 文件乱序 → 输出按时间升序 |
| 当前行查找 | `indexAt` 返回不晚于播放位置的最后一行，覆盖前奏与尾部 |
| 空文本行 | 保留（间奏占位） |
| 非法行 | 跳过，不影响其它行 |
| 编码 · UTF-8 | 正常解码；去掉 BOM 后首行标签仍可解析 |
| 编码 · GBK | 中文环境老歌词不得变乱码 |
| 编码 · UTF-16LE | BOM 识别 |
| 路径规则 | `歌.mp3 → 歌.lrc`；含点的文件名、无扩展名；空/目录路径返回 null |

**`LyricsQueryTest`（JUnit，纯 JVM —— 已实现，6 个用例）**

| 用例 | 说明 |
|------|------|
| 去曲目编号 | `10 爱…` / `01 - 夜曲` / `03.歌名` / `7、歌名` → 去掉编号 |
| 中文编号 | `第10首 夜曲` → `夜曲` |
| 年份前缀 | `2012 世界末日` 保持不变（四位数字不当作编号） |
| 下划线 | 转空格 |
| 空输入 | null / "" → "" |

**`LyricsSearchClientTest`（Robolectric —— 已实现，8 个用例）**

| 用例 | 说明 |
|------|------|
| 解析结果 | 字段完整、时长四舍五入 |
| 过滤纯文本 | `syncedLyrics` 为空 → 不入选 |
| 过滤纯音乐 | `instrumental=true` → 不入选 |
| 空响应 | `[]` / `""` / null → 空列表 |
| 错误对象 | 非数组 JSON → 抛异常（上层提示失败） |
| 展示行 | 歌名 — 歌手 · 专辑 (m:ss) |
| 时长排序 | 最接近当前歌曲的排前，时长未知排最后 |
| 时长未知 | 不打乱原顺序 |

**`MusicPlayerTest`（未实现；`nextIndexOf()` 可纯 JVM 测，其余需 ShadowMediaPlayer）**

| 用例 | 说明 |
|------|------|
| 播放源选择 | 已下载 → 本地路径；未下载 → 在线 URL |
| 播放列表索引 | `setPlaylist(list, 3)` → 当前曲目为第 4 项 |
| 上一首边界 | 第一首时 `playPrevious()` → 行为符合设计 |
| 错误回调 | 设置无效数据源 → 触发 `onError` |
| **切歌不误报** | 连续切歌过程 → 不产生误报 `onError`（R5.10） |
| **单一线程** | 并发发起多个播放操作 → 状态不乱（R9.7） |

`nextIndexOf()` 已抽成**纯静态函数**（不依赖 MediaPlayer / Context），
因此播放模式这块可以直接用普通 JUnit 覆盖，不需要仪器测试：

| 用例 | 说明 |
|------|------|
| 顺序播放 · 自动 · 中间位置 | `(SEQUENTIAL, 1, 5, false)` → 2 |
| 顺序播放 · 自动 · 最后一首 | `(SEQUENTIAL, 4, 5, false)` → **-1**（停止，不回第一首） |
| 顺序播放 · 手动 · 最后一首 | `(SEQUENTIAL, 4, 5, true)` → 0（手动切歌必须换歌） |
| 列表循环 · 自动 · 最后一首 | `(LIST_LOOP, 4, 5, false)` → 0 |
| 单曲循环 · 自动 | `(SINGLE_LOOP, 2, 5, false)` → **-1**（交给 `setLooping` 重播） |
| 单曲循环 · 手动 | `(SINGLE_LOOP, 2, 5, true)` → 3（主动切歌优先于模式，R5.14） |
| 随机 · 任意 | `(SHUFFLE, pos, 5, *)` → 结果 ≠ pos（列表 ≥2 首） |
| 仅一首 · 自动 | `(any, 0, 1, false)` → -1（保持既有行为：播完停止） |
| 仅一首 · 手动 | `(any, 0, 1, true)` → 0 |
| 空列表 / 越界下标 | `size=0` → -1；`currentPos=-1` → 0 |

**`NetworkUtilsTest`（未实现，需 Robolectric）**

| 用例 | 说明 |
|------|------|
| 无网络检测 | 模拟断网 → `isNetworkConnected()` 返回 false |
| 网络状态字符串 | 离线 → 返回可读的离线描述（供 UI 显示） |

另外已有 `TrackSorterTest` **11** 个与 `HttpDateParserTest` **10** 个用例：自然序/文件夹置顶/未知时间下沉/确定性兜底，以及 RFC/ISO 时间解析、无效值与尾随垃圾。历史 v1.50 为 9 个测试类 / 97 个 `@Test`；当前共 **13 个测试类 / 113 个 `@Test`**（静态清点，不代表全部执行）。本次 SDK-free JUnit 实际执行 71 例 + 存储共享检查；其余 Robolectric/网络相关测试待 CI。

### 8.3 不在当前版本覆盖的部分

| 项 | 原因 |
|----|------|
| UI 交互测试（Espresso） | 优先验证核心链路，UI 测试成本高 |
| 真实 WebDAV 服务器集成测试 | 需要稳定测试环境与凭据，改用 MockWebServer 后续补充 |
| MediaPlayer 真实解码测试 | 依赖音频文件与设备能力，手工验证 |
| **MediaSession / 通知栏交互** | 依赖系统媒体控制中心，真机手工验证 |
| **播放模式切换的真实接续行为** | `nextIndexOf()` 是纯函数可直接单测，但 `setNextMediaPlayer(null)` 取消/重挂、`setLooping` 无缝重播都依赖真实 MediaPlayer，只能真机验证 |
| **前台服务保活时长** | 依赖厂商 ROM 后台策略，真机长时验证 |
| 性能测试 | 数据量小，暂不需要 |

## 当前目录本地下载删除（v1.70）

新增与目录下载相邻的本地删除，严格 serverId / 直接父目录隔离，下载冲突整批拒绝，播放/预加载保护跳过；不调用远端 DELETE。详见 `../current-directory-delete/requirements.md`、`design.md` 与 `verification.md`。真机验收前不打 tag。

### 8.4 测试依赖（v1.43 已落地）

```gradle
testImplementation 'junit:junit:4.13.2'
testImplementation 'org.robolectric:robolectric:4.13'          // 需要 Context 的场景
// testImplementation 'com.squareup.okhttp3:mockwebserver:4.12.0'  // 后续补网络层测试
androidTestImplementation 'androidx.test.ext:junit:1.1.5'
androidTestImplementation 'androidx.test.espresso:espresso-core:3.5.1'
```

`app/build.gradle` 另需：

```gradle
testOptions {
    unitTests {
        includeAndroidResources = true   // Robolectric 读取资源
        returnDefaultValues = true       // 未被 shadow 的 android.* 返回默认值
    }
}
```

> **在哪里跑**：GitHub Actions 的 `./gradlew testDebugUnitTest`（见 `.github/workflows/build.yml`），
> 在 `assembleDebug` 之前执行 —— 测试红了就不产出 APK。**不需要模拟器**：纯 JVM 测试直接跑在
> runner 的 JVM 上，Robolectric 在同一 JVM 内加载 Android 框架影子实现，只有 `androidTest`
> 仪器测试才需要设备/AVD，本项目不采用。测试报告作为 `unit-test-report` artifact 上传。
>
> MockWebServer 未引入；当前用例不触网（`WebDAVResponseParser` 接受 XML 字符串，不需要 HTTP）。

## 可配置存储
参见 [独立存储规格](../configurable-storage/design.md)；默认路径兼容、SAF 与事务迁移规则以该规格为准。
