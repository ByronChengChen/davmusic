# 设计

StorageIO 统一 File 和 DocumentsContract 文档流/列表/大小/删除/校验。SAF 新建 UUID 专用子目录；默认路径不变。LocalCacheManager monitor 串行化快照读写、搜索、清理和迁移；迁移开始增加 epoch。

快照 SAF 使用独立不可变文档和 SharedPreferences 指针索引实现逻辑原子发布（不假设提供商 rename 原子）。下载先写应用内部临时文件，校验完整后在工作线程复制到目标并发布映射。快照 localPath 是陈旧元数据，播放器/分享只读下载映射。

迁移日志与配置保存在同一个 davmusic_cache SharedPreferences：日志逐条记录 source/target，目标创建前记录预期文件名，commit 同时提交 root、下载映射/快照索引和 committed 日志。启动时未提交日志仅删除本事务目标；已提交日志仅删除源文件，失败保留日志和警告，拒绝覆盖日志。旧目录本身不递归删除。迁移取消在复制循环和提交前检查。

下载迁移先由 UI 主线程检查任务与播放器 ownership，迁移标记阻止后续播放和下载。所有工作线程访问同一缓存锁；UI 不持有锁做复制。恢复后才允许正常 I/O。

设备验收：SD 选择及只读/撤销/拔卡；进程被杀后的恢复；暂停/预加载迁移拒绝；大文件取消、默认恢复、离线搜索、分享及跨曲预加载。云提供商 seek/写入持久性无法由应用保证。
