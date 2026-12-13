# AB repeat design

## Ownership
`MusicPlayer` owns the active repeat controller and boundary checker because it owns the MediaPlayer and must survive LyricsActivity destruction. The page is a client: it reads the controller and calls `setRepeatRange` / `clearRepeatRange`; it does not own playback. `RepeatRange` and identity/key logic are Android-free. `RepeatRangeStore` persists JSON in app-private SharedPreferences, keyed by an encoded serverId + relativePath; URLs are rejected as identities.

## Playback safety
Run a dedicated 25ms Handler callback while repeat is active and MediaPlayer is playing. Read `getCurrentPosition()` and, when position >= B, seek to A. Keep the checker separate from the existing one-second progressUpdater and do not notify progress listeners on loop seeks. Use one lifecycle-controlled runnable and ensure only one pending callback; a short seek guard prevents repeated seekTo calls while an asynchronous seek is still settling. `playFile`/track identity change and explicit `stop()` clear active selection before stopping/rebuilding; pause removes polling and resume restarts it. MediaPlayer remains in place, so queue, preload, audio focus, and track notifications are untouched. The boundary may have device/codec scheduling latency and is not sample-accurate.

## UI and persistence
LyricsActivity stays visually uncluttered: the header exposes one overflow button, whose menu offers “复读”. Selecting it opens a themed repeat-settings dialog; the A/B, save, saved interval selection/deletion, and start/stop controls live only in that dialog. The dialog can be dismissed without discarding the draft A/B points or saved intervals. The existing 80ms ticker refreshes repeat status only while the dialog is visible. Track changes refresh the open dialog, clear draft endpoints, and clear the active loop. Store entries as integer milliseconds only under identity `serverId + relativePath`, with no URL/credentials; the key is a URL-safe Base64 encoding of the pair.

## Bottom sheet presentation
底部弹窗使用 BOTTOM gravity、MATCH_PARENT 宽度与 WRAP_CONTENT 高度；关闭弹窗不停止播放。内容圆角半透明表面、透明窗口背景，不宣称真实背景模糊。配色细节见 [color-design.md](color-design.md)。

动态区间行保留左侧加权时间标签和右侧选择、× 删除按钮：选择按钮显式 endMargin 8dp，区间行 bottomMargin 8dp；顶部 A/B/保存通过 XML endMargin 8dp 分隔。不改变选择、删除和复读控制语义。全局硬性间距规范见 [UI design](../apple-music-visual-refresh/design.md#按钮间距全局硬性规范)。

## Test strategy
JUnit tests cover range validation, the inclusive loop boundary, identity fencing (including spaces in names and URL rejection), and controller lifecycle. A Robolectric widget test inflates the real screen and asserts the repeat controls/layout. CI is the only place Gradle/Robolectric tests run; local work is limited to static and host JVM checks per AGENTS.md.
## 状态模型与实际交互（v1.71 源码核对）

页面草稿 `repeatStartMs/repeatEndMs`、保存列表 `repeatRanges`、页面选择 `selectedRepeatRange` 与播放器激活区间是四份不同状态。设 A/B 只采当前位置；保存要求 `0 ≤ A < B ≤ duration` 且 duration>0，拒绝重复区间；成功后清空草稿、选择新保存项，但不自动开始。开始只用已保存且在当前时长内的区间，不直接激活未保存草稿。若当前位置在 [A,B) 外，激活先 seek A；暂停状态下保持暂停。

选择按钮只改页面选择、不立即换循环。当前实现的状态刷新在本曲复读激活时会重新把 selection 对齐 active；因此不能承诺「复读中先选择另一项就可无缝切换」；应先停止、再选择、开始。删激活项会先 clearRepeatRange，删其他项不改播放器，删选中项清空选择；空列表开始被拒绝。编辑与删除只写当前歌曲的保存列表，不改队列。

## 调用链、调度与恢复边界

`LyricsActivity` 更多菜单 → showRepeatDialog → A/B/save/toggle → `RepeatRange.create` → `RepeatRangeStore.save` 或 `MusicPlayer.setRepeatRange` → `RepeatController.select` → player-owned repeatChecker。Controller 的同步访问不等于全播放器任意线程安全；UI 与 Handler 按现有主线程约定访问，页面 80ms ticker 仅显示状态，25ms player checker 才负责边界。

位置达到 B（含等号）才 seek A；300ms elapsedRealtime guard 抑制异步 seek 未稳定时的重复 seek。没有发出循环专用 onProgress 通知；原有 1s 进度刷新仍存在。不是采样精确、不是 25ms 最坏延迟保证，也不保证所有短区间/codec 的无缝循环。一般 seek 不主动清除复读，越过 B 后由 checker 拉回；未知时长、prepare 中或本曲身份不匹配均不能激活。切曲、显式 stop、release 清激活；pause 移除轮询，resume 恢复；关闭歌词页或弹窗不停止播放器激活状态。

持久键为 UTF-8 的 `serverId + NUL + relativePath` 经 URL-safe Base64（无 padding），拒绝空身份和 URL 路径；值为 `ab_repeat` 私有 SharedPreferences 中的 JSON 数组 `[{"a":毫秒,"b":毫秒}]`，apply 异步写盘，不存 URL/密码。加载时非法对象/区间跳过，整体损坏返回空；加载只按整数最大时长验证，开始前必须按当前媒体时长再次验证。保存列表可跨重启，活动循环不持久化；草稿/选择也没有 savedInstanceState 恢复承诺。Activity 重建加载本曲保存列表并优先显示播放器当前激活项。异常 MediaPlayer 状态在 checker 内捕获，不将其包装成必然成功定位。

## 验证映射与非目标

`RepeatRangeTest` 覆盖合法区间、边界、trackKey/控制器生命周期；`LyricsRepeatWidgetTest` 覆盖真实弹窗、动态行、浅深色资源与间距/颜色契约。源码路径：`RepeatRange.java`、`RepeatController.java`、`RepeatRangeStore.java`、`MusicPlayer.java` 的 repeatChecker、`LyricsActivity.java` 的 repeat 方法族。原生 seek 时序、长时间后台调度及各厂商字号仍不是 JVM 测试可证明的范围。有道笔记、查词/单词收藏未完成，本次不变更其状态。

## 交付与验收证据（2026-12-13）

- 用户明确确认「下载全部歌曲、复读、快照/下载目录」三项已完成并验收；本次仅文档收尾，保持 v1.71，不改运行代码或版本。
- 验收 APK：`/home/ubuntu/files/DavMusic171_storage_verify.apk`；源码 `8fd3f39db443a081d8e35888f27f0757334dcc94`。
- 源码 CI：[GitHub Actions 49059179592](https://github.com/ByronChengChen/davmusic/actions/runs/49059179592)，父任务已核实 success、远程 main 指向上述 SHA。历史测试报告记录 190 项通过；该数量属于历史报告，不是本次本地重新执行的结果。
- 功能验收不等于所有机型/字号视觉审计、所有文档提供商兼容性或全故障注入通过。本文引用测试源码说明覆盖意图，未在本次运行本地 Gradle。
