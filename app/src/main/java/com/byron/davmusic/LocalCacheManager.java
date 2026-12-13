package com.byron.davmusic;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

public class LocalCacheManager {
    private static final String TAG = "LocalCacheManager";
    private static final String PREF_NAME = "davmusic_cache";
    private static final String KEY_DOWNLOAD_MAP = "download_map";
    private static final String SNAPSHOT_DIR = "snapshots";
    private static final String DOWNLOAD_DIR = "music";

    private static LocalCacheManager instance;
    private Context context;
    private StorageIO storage;
    private volatile boolean storageMigrating;
    public boolean isStorageMigrating() { return storageMigrating; }
    public synchronized boolean beginStorageMigration() {
        if(storageMigrating) return false; storageMigrating=true; return true;
    }
    public void endStorageMigration() { storageMigrating=false; }
    private SharedPreferences preferences;
    private Map<String, String> downloadMap; // remotePath -> localPath
    private final java.util.concurrent.CopyOnWriteArrayList<Runnable> downloadListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    public void addDownloadListener(Runnable listener) { downloadListeners.add(listener); }
    public void removeDownloadListener(Runnable listener) { downloadListeners.remove(listener); }
    private void downloadsChanged() {
        // Callbacks only enqueue UI work, including when invoked by a download worker.
        for (Runnable listener : downloadListeners) listener.run();
    }

    private LocalCacheManager(Context context) {
        this.context = context.getApplicationContext();
        this.preferences = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        storage = new StorageIO(this.context);
        recoverStorageMigration();
        loadDownloadMap();
        // 旧版本快照曾存放在 cacheDir 下，升级后搬到持久目录；
        // 旧目录一旦迁移干净即被删除，之后这里只是一次负向 exists() 检查
        if(!preferences.contains("snapshot_root"))migrateLegacySnapshotsIfNeeded();
    }

    public static synchronized LocalCacheManager getInstance(Context context) {
        if (instance == null) {
            instance = new LocalCacheManager(context);
        }
        return instance;
    }

    // 下载文件存储管理
    public synchronized String getLocalLocation(String key) { return downloadMap.get(key); }
    public synchronized android.net.Uri getLocalUri(String key) {
        String path=downloadMap.get(key); if(path==null) return null;
        return StorageIO.content(path)?android.net.Uri.parse(path):android.net.Uri.fromFile(new File(path));
    }
    public synchronized File getLocalFile(String key) {
        String path=downloadMap.get(key); return path==null||StorageIO.content(path)?null:new File(path);
    }
    public synchronized boolean hasDownloadMapping(String key) { return downloadMap.containsKey(key); }
    public boolean isDownloaded(String key) {
        if(storageMigrating)return false;
        synchronized(this){return storage.exists(downloadMap.get(key));}
    }
    public File getDownloadDestination(String key) {
        File dir=getDownloadDirectory();if(!dir.exists()&&!dir.mkdirs())throw new IllegalStateException("无法创建下载目录");
        return new File(dir,downloadName(key));
    }
    private String downloadName(String key) { return getHashFromPath(key)+getFileExtension(key); }
    public synchronized void markFileDownloaded(String key,File file) {
        downloadMap.put(key,file.getAbsolutePath()); saveDownloadMap(); downloadsChanged();
    }
    /** Called on download worker, after transfer size verification. Publish only complete bytes. */
    public synchronized String publishDownload(String key,File partial) throws IOException {
        if(storageMigrating) throw new IOException("存储迁移中");
        String root=storageRoot(false);
        String target;
        if(!StorageIO.content(root)) {
            target=new File(root,downloadName(key)).getAbsolutePath();
            File dir=new File(root);if(!dir.exists()&&!dir.mkdirs())throw new IOException("无法创建下载目录");
            File staging=File.createTempFile("download-",".part",dir);
            try {
                storage.copyVerified(partial.getAbsolutePath(),staging.getAbsolutePath(),()->false);
                java.nio.file.Files.move(staging.toPath(),new File(target).toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }finally{staging.delete();}
        } else {
            target=storage.create(root,downloadName(key)+"-"+java.util.UUID.randomUUID());
            try {storage.copyVerified(partial.getAbsolutePath(),target,()->false);}
            catch(IOException e){try{storage.delete(target);}catch(IOException ignored){}throw e;}
        }
        Map<String,String> next=new HashMap<>(downloadMap);next.put(key,target);
        if(!preferences.edit().putString(KEY_DOWNLOAD_MAP,new JSONObject(next).toString()).commit())throw new IOException("无法提交下载映射");
        String old=downloadMap.put(key,target);
        partial.delete(); downloadsChanged();
        if(old!=null&&!old.equals(target))try{storage.delete(old);}catch(IOException e){Log.w(TAG,"旧下载清理失败",e);}
        return target;
    }

    // ---- 离线可用文件索引 ----
    //
    // 背景：downloadMap 只记录 remotePath → localPath，缺少"这个文件属于哪个
    // 目录"的显式信息。离线时需要按目录树浏览已下载歌曲，因此额外维护一份
    // 元数据索引：每首已下载歌曲的名称、所属目录、大小。
    // 仅靠 remotePath 也能推导目录，但补上 size/name 后离线列表能直接渲染，
    // 无需再访问网络。

    private static final String KEY_OFFLINE_INDEX = "offline_index";

    /**
     * 记录一条离线可用条目。
     *
     * @param remotePath 远端路径（如 /music/某歌手/某专辑/xxx.mp3）
     * @param displayName 显示名
     * @param size 文件字节数
     */
    public void indexOfflineFile(String remotePath, String displayName, long size) {
        try {
            JSONObject idx = loadOfflineIndex();
            JSONObject entry = new JSONObject();
            entry.put("name", displayName == null ? "" : displayName);
            entry.put("size", size);
            entry.put("ts", System.currentTimeMillis());
            idx.put(remotePath, entry);
            preferences.edit()
                    .putString(KEY_OFFLINE_INDEX, idx.toString())
                    .apply();
        } catch (Exception e) {
            Log.e(TAG, "写入离线索引失败: " + remotePath, e);
        }
    }

    /** 移除一条离线索引 */
    public void removeOfflineIndex(String remotePath) {
        try {
            JSONObject idx = loadOfflineIndex();
            idx.remove(remotePath);
            preferences.edit()
                    .putString(KEY_OFFLINE_INDEX, idx.toString())
                    .apply();
        } catch (Exception ignored) {
        }
    }

    private JSONObject loadOfflineIndex() {
        try {
            String s = preferences.getString(KEY_OFFLINE_INDEX, null);
            if (s == null || s.isEmpty()) return new JSONObject();
            return new JSONObject(s);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /**
     * 列出某目录下【已下载到本地】的音频，并推导出子目录。
     *
     * 返回的列表已按"文件夹在前、同名按名称排序"排好，可直接交给适配器。
     * 子目录是根据已下载文件的路径**推导**出来的 —— 因此离线时只能看到
     * 那些"至少下载过一首歌"的目录层级，这是符合预期的：
     * 完全没下载内容的目录，离线时本来也没有可播的东西。
     *
     * @param currentPath 当前目录（形如 "/music/某歌手"），"/" 表示根
     */
    public List<WebDAVFile> listLocalTree(String currentPath) {
        List<WebDAVFile> result = new ArrayList<>();
        String base = normalizePath(currentPath);

        try {
            JSONObject idx = loadOfflineIndex();
            java.util.Set<String> subDirs = new java.util.LinkedHashSet<>();

            java.util.Iterator<String> keys = idx.keys();
            while (keys.hasNext()) {
                String remotePath = keys.next();
                JSONObject entry = idx.optJSONObject(remotePath);
                if (entry == null) continue;

                String local = getLocalLocation(remotePath);
                if (local == null || !storage.exists(local) || storage.size(local) == 0) {
                    continue;   // 本地文件已被清理，跳过
                }

                String parent = parentDir(remotePath);
                if (parent == null) continue;

                if (parent.equals(base)) {
                    // 直接子项：一首歌
                    String name = entry.optString("name", lastSegment(remotePath));
                    result.add(makeLocalFile(remotePath, name,
                            entry.optLong("size", storage.size(local)), false));
                } else if (parent.startsWith(base + "/") || "/".equals(base)) {
                    // 深层条目：把中间层级作为子目录呈现
                    String rest = "/".equals(base)
                            ? parent.substring(1)
                            : parent.substring(base.length() + 1);
                    if (rest.isEmpty()) continue;
                    String firstDir = rest.split("/")[0];
                    if (!firstDir.isEmpty()) {
                        String dirPath = "/".equals(base)
                                ? "/" + firstDir
                                : base + "/" + firstDir;
                        subDirs.add(dirPath);
                    }
                }
            }

            // 子目录放在前面
            List<WebDAVFile> dirs = new ArrayList<>();
            for (String d : subDirs) {
                dirs.add(makeLocalFile(d, lastSegment(d), 0, true));
            }
            result.addAll(0, dirs);

        } catch (Exception e) {
            Log.e(TAG, "列举离线文件失败: " + e.getMessage(), e);
        }
        return result;
    }

    /** 归一化路径：去尾部斜杠、补前导斜杠 */
    private String normalizePath(String p) {
        if (p == null || p.isEmpty()) return "/";
        String s = p.trim();
        if (!s.startsWith("/")) s = "/" + s;
        while (s.length() > 1 && s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /** 取父目录；无父目录返回 null */
    private String parentDir(String path) {
        if (path == null) return null;
        String p = normalizePath(path);
        int i = p.lastIndexOf('/');
        if (i < 0) return null;
        return i == 0 ? "/" : p.substring(0, i);
    }

    private String lastSegment(String path) {
        if (path == null) return "";
        String p = normalizePath(path);
        int i = p.lastIndexOf('/');
        return i < 0 ? p : p.substring(i + 1);
    }

    /** 构造一个本地文件对象（供离线列表渲染与点击播放） */
    private WebDAVFile makeLocalFile(String remotePath, String name,
                                     long size, boolean isDir) {
        WebDAVFile f = new WebDAVFile();
        f.setHref(remotePath);
        f.setRelativePath(remotePath.startsWith("/")
                ? remotePath.substring(1) : remotePath);
        f.setDisplayName(name);
        f.setContentLength(size);
        f.setCollection(isDir);
        // 让 UI 层能把它识别为音频（扩展名优先的判定在 WebDAVFile.isAudio）
        f.setContentType(isDir ? "httpd/unix-directory" : guessAudioMime(name));
        return f;
    }

    private String guessAudioMime(String name) {
        if (name == null) return "application/octet-stream";
        String n = name.toLowerCase();
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".m4a")) return "audio/mp4";
        if (n.endsWith(".flac")) return "audio/flac";
        if (n.endsWith(".wav")) return "audio/wav";
        if (n.endsWith(".aac")) return "audio/aac";
        if (n.endsWith(".ogg")) return "audio/ogg";
        if (n.endsWith(".wma")) return "audio/x-ms-wma";
        if (n.endsWith(".ape")) return "audio/x-ape";
        return "application/octet-stream";
    }

    /** 已下载文件总数（离线模式提示用） */
    public int getOfflineFileCount() {
        int n = 0;
        try {
            JSONObject idx = loadOfflineIndex();
            java.util.Iterator<String> keys = idx.keys();
            while (keys.hasNext()) {
                String p = keys.next();
                String f = getLocalLocation(p);
                if (f != null && storage.exists(f) && storage.size(f) > 0) n++;
            }
        } catch (Exception ignored) {
        }
        return n;
    }

    public synchronized List<String> downloadedKeysInDirectory(String serverId, String directory) {
        return DirectoryDeletion.select(downloadMap.keySet(), serverId, directory);
    }

    /** Delete bytes first; failed/unexpected targets retain both persistent records. */
    synchronized DirectoryDeletion.Outcome deleteDownloadedCopy(String key) {
        String path=downloadMap.get(key);boolean existed=false;
        if(path!=null)try {
            if(!ownedDownload(key,path))return DirectoryDeletion.Outcome.FAILED;
            for(Map.Entry<String,String> entry:downloadMap.entrySet())if(!entry.getKey().equals(key)&&entry.getValue().equals(path))return DirectoryDeletion.Outcome.FAILED;
            existed=storage.exists(path);
            // A revoked grant or unmounted volume is not evidence of deletion.
            storage.list(storageRoot(false));
            storage.delete(path);
        }catch(IOException e){return DirectoryDeletion.Outcome.FAILED;}
        downloadMap.remove(key);removeOfflineIndex(key);saveDownloadMap();downloadsChanged();
        return existed?DirectoryDeletion.Outcome.DELETED:DirectoryDeletion.Outcome.MISSING;
    }
    private boolean ownedDownload(String key,String path) throws IOException {
        String root=storageRoot(false);
        if(StorageIO.content(root))return storage.list(root).contains(path);
        if(StorageIO.content(path))return false;
        File target=new File(path).getCanonicalFile();File parent=new File(root).getCanonicalFile();
        return target.getParentFile().equals(parent) && (target.getName().equals(downloadName(key)) || target.getName().startsWith(downloadName(key)+"-"));
    }
    public synchronized void removeDownloadedFile(String key) { deleteDownloadedCopy(key); }

    private volatile long snapshotRevision;
    private volatile long snapshotEpoch;
    private final java.util.concurrent.CopyOnWriteArrayList<Runnable> snapshotListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    public long getSnapshotRevision() { return snapshotRevision; }
    public long getSnapshotEpoch() { return snapshotEpoch; }
    public void addSnapshotListener(Runnable listener) { snapshotListeners.add(listener); }
    public void removeSnapshotListener(Runnable listener) { snapshotListeners.remove(listener); }
    private void snapshotsChanged() {
        snapshotRevision++;
        // Listeners only schedule work; never read ServerStore while holding this monitor.
        for (Runnable listener : snapshotListeners) listener.run();
    }

    private String storageRoot(boolean snapshots) throws IOException {
        String configured=preferences.getString(snapshots?"snapshot_root":"download_root",null);
        return configured==null?storage.defaultRoot(snapshots):configured;
    }
    public synchronized String storageDescription(boolean snapshots) {
        try {return storageRoot(snapshots);} catch(IOException e){return e.getMessage();}
    }
    private JSONObject snapshotPointers() throws JSONException { return new JSONObject(preferences.getString("snapshot_pointers","{}")); }
    private String snapshotLocation(String key) throws IOException,JSONException {
        String root=storageRoot(true);
        if(!StorageIO.content(root))return storage.find(root,getHashFromPath(key)+".json");
        return snapshotPointers().optString(getHashFromPath(key)+".json",null);
    }
    private Map<String,String> snapshotEntries() throws IOException,JSONException {
        Map<String,String> entries=new java.util.TreeMap<>();String root=storageRoot(true);
        if(StorageIO.content(root)) {
            JSONObject pointers=snapshotPointers();Iterator<String> names=pointers.keys();
            while(names.hasNext()){String name=names.next();entries.put(name,pointers.getString(name));}
        } else for(String path:storage.list(root)) {String name=storage.name(path);if(name.matches("[0-9a-f]{16}\\.json"))entries.put(name,path);}
        return entries;
    }
    public synchronized List<WebDAVFile> loadSearchSnapshots() {
        List<WebDAVFile> result=new ArrayList<>();
        try {for(String path:snapshotEntries().values())try {
            JSONArray files=new JSONObject(new String(storage.bytes(path),java.nio.charset.StandardCharsets.UTF_8)).getJSONArray("files");
            for(int i=0;i<files.length();i++)result.add(jsonToFile(files.getJSONObject(i)));
        }catch(IOException|JSONException e){Log.w(TAG,"跳过不可读快照",e);}}
        catch(IOException|JSONException e){Log.w(TAG,"快照存储不可用",e);}
        return result;
    }
    public synchronized void saveSnapshotIfCurrent(String path,List<WebDAVFile> files,long epoch) {
        if(snapshotEpoch==epoch)saveSnapshot(path,files);
    }
    public synchronized void saveSnapshot(String folderPath,List<WebDAVFile> files) {
        try {
            JSONObject snapshot=new JSONObject();snapshot.put("path",folderPath);snapshot.put("timestamp",System.currentTimeMillis());
            JSONArray array=new JSONArray();for(WebDAVFile file:files)array.put(fileToJson(file));snapshot.put("files",array);
            String root=storageRoot(true),name=getHashFromPath(folderPath)+".json";
            if(!StorageIO.content(root)){storage.list(root);AtomicSnapshotWriter.write(new File(root,name),snapshot.toString());}
            else {
                String target=storage.create(root,name+"-"+java.util.UUID.randomUUID());
                try(OutputStream out=storage.write(target)){out.write(snapshot.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));}
                // Read before publishing: a failed write leaves previous pointer intact.
                new JSONObject(new String(storage.bytes(target),java.nio.charset.StandardCharsets.UTF_8));
                JSONObject pointers=snapshotPointers();String old=pointers.optString(name,null);pointers.put(name,target);
                if(!preferences.edit().putString("snapshot_pointers",pointers.toString()).commit())throw new IOException("快照提交失败");
                if(old!=null)try{storage.delete(old);}catch(IOException e){Log.w(TAG,"旧快照清理失败",e);}
            }
            snapshotsChanged();
        }catch(IOException|JSONException e){Log.e(TAG,"快照保存失败",e);}
    }
    public synchronized List<WebDAVFile> loadSnapshot(String folderPath) {
        try {
            String path=snapshotLocation(folderPath);if(path==null)return null;
            JSONArray array=new JSONObject(new String(storage.bytes(path),java.nio.charset.StandardCharsets.UTF_8)).getJSONArray("files");
            List<WebDAVFile> files=new ArrayList<>();for(int i=0;i<array.length();i++)files.add(jsonToFile(array.getJSONObject(i)));return files;
        }catch(IOException|JSONException e){Log.e(TAG,"快照读取失败",e);return null;}
    }
    public synchronized void deleteSnapshot(String folderPath) {
        try {String path=snapshotLocation(folderPath);if(path!=null)storage.delete(path);
            JSONObject pointers=snapshotPointers();pointers.remove(getHashFromPath(folderPath)+".json");
            preferences.edit().putString("snapshot_pointers",pointers.toString()).commit();snapshotsChanged();
        }catch(IOException|JSONException e){Log.w(TAG,"快照删除失败",e);}
    }
    public synchronized boolean hasSnapshot(String folderPath) {
        try{return storage.exists(snapshotLocation(folderPath));}catch(IOException|JSONException e){return false;}
    }

    // ---- 服务器归属隔离（多服务器 v1.29）----
    //
    // 设计：本地文件的索引键统一用 WebDAVFile.getCacheKey() = "serverId:相对路径"。
    // 两台服务器即使路径完全同名，键也不同，从根上不会互相命中。
    //
    // 为什么不再需要「当前服务器」这个概念：服务器已经成为根目录的第一层，
    // 每个条目自带 serverId，判定归属只需看条目本身，不必再维护全局状态。

    /** 清空所有目录快照（仅在「清空缓存」时用；切换服务器不再需要调用） */
    public synchronized void clearSnapshots() {
        snapshotEpoch++;snapshotsChanged();
        try {
            JSONObject retained=new JSONObject();
            for(Map.Entry<String,String> entry:snapshotEntries().entrySet())try{storage.delete(entry.getValue());}
                catch(IOException e){retained.put(entry.getKey(),entry.getValue());Log.w(TAG,"快照清理失败",e);}
            preferences.edit().putString("snapshot_pointers",retained.toString()).commit();
        }catch(IOException|JSONException e){Log.w(TAG,"快照存储不可用",e);}
    }
    public synchronized void clearAllCache() {
        for(String key:new ArrayList<>(downloadMap.keySet()))deleteDownloadedCopy(key);
        clearSnapshots();
        File lyrics=new File(context.getFilesDir(),"lyrics");File[] files=lyrics.listFiles();
        if(files!=null)for(File file:files)if(file.isFile())file.delete();
    }
    public synchronized long getCacheSize() {
        long total=0;
        for(String path:downloadMap.values())try{total+=storage.size(path);}catch(IOException ignored){}
        try{for(String path:snapshotEntries().values())try{total+=storage.size(path);}catch(IOException ignored){}}
        catch(IOException|JSONException ignored){}
        return total;
    }

    // 私有辅助方法
    private void loadDownloadMap() {
        String mapJson = preferences.getString(KEY_DOWNLOAD_MAP, "{}");
        try {
            JSONObject json = new JSONObject(mapJson);
            downloadMap = new HashMap<>();
            
            Iterator<String> keys = json.keys();
            while (keys.hasNext()) {
                String remotePath = keys.next();
                String localPath = json.getString(remotePath);
                downloadMap.put(remotePath, localPath);
            }
        } catch (JSONException e) {
            downloadMap = new HashMap<>();
            Log.e(TAG, "Failed to parse download map", e);
        }
    }

    private void saveDownloadMap() {
        try {
            JSONObject json = new JSONObject();
            for (Map.Entry<String, String> entry : downloadMap.entrySet()) {
                json.put(entry.getKey(), entry.getValue());
            }
            preferences.edit().putString(KEY_DOWNLOAD_MAP, json.toString()).apply();
        } catch (JSONException e) {
            Log.e(TAG, "Failed to save download map", e);
        }
    }

    private File getDownloadDirectory() {
        try {String root=storageRoot(false);if(StorageIO.content(root))throw new IllegalStateException("SAF 不是 File");return new File(root);}
        catch(IOException e){throw new IllegalStateException(e);}
    }

    /**
     * 快照存储目录：应用私有持久目录 filesDir/snapshots。
     *
     * 早期版本放在 getCacheDir() 下，但 cacheDir 是系统可随时清理的目录
     * （存储紧张时 Android 会自行删除，且不通知应用），导致用户离线时
     * 曾经浏览过的目录快照无声消失、离线列表变空。
     *
     * 快照是本应用离线能力的唯一数据来源，且体积很小（每个目录一份 JSON
     * 元数据，不含音频本体），因此移到 filesDir 长期保留。
     *
     * 注：备份规则只 include sharedpref 域，files/ 不参与云备份与设备迁移，
     * 所以迁移不会把快照带进备份包。
     */
    private File getSnapshotDirectory() {
        return new File(context.getFilesDir(), SNAPSHOT_DIR);
    }

    /** 迁移前的旧快照目录（cacheDir/snapshots），仅用于一次性数据迁移 */
    private File getLegacySnapshotDirectory() {
        return new File(context.getCacheDir(), SNAPSHOT_DIR);
    }

    /**
     * 把旧版本遗留在 cacheDir 下的快照迁移到持久目录。
     *
     * 不设「已迁移」标志位：旧目录迁移干净后会被整体删除，之后的启动只是
     * 一次负向 exists() 检查，成本可忽略；这样也不存在标志位与实际文件
     * 状态不一致的可能（标志位说迁移过了、文件却没搬成）。
     */
    private void migrateLegacySnapshotsIfNeeded() {
        try {
            File legacy = getLegacySnapshotDirectory();
            if (!legacy.exists() || !legacy.isDirectory()) return;

            File[] files = legacy.listFiles();
            if (files == null || files.length == 0) {
                legacy.delete();
                return;
            }

            File target = getSnapshotDirectory();
            if (!target.exists() && !target.mkdirs()) {
                Log.w(TAG, "快照迁移失败：无法创建目标目录 " + target.getAbsolutePath());
                return;
            }

            int moved = 0;
            int failed = 0;
            for (File src : files) {
                if (src == null || !src.isFile()) continue;

                File dest = new File(target, src.getName());
                if (dest.exists() && dest.isFile()) {
                    // 目标已有同名快照，说明升级后已重新写入过，以新的为准。
                    // 必须是普通文件：若该名字被目录占用，走下面分支计为失败，
                    // 保留源文件下次重试，绝不在这里删源
                    if (src.delete()) moved++; else failed++;
                    continue;
                }
                if (src.renameTo(dest)) {
                    moved++;
                } else if (copyFile(src, dest)) {
                    if (src.delete()) moved++; else failed++;
                } else {
                    failed++;
                }
            }

            // 仅当全部迁移成功才移除旧目录：有残留就保留，下次启动重试，
            // 避免残留文件随后被系统清理时无声丢失
            if (failed == 0) {
                legacy.delete();
            }
            Log.d(TAG, "快照迁移：成功 " + moved + " 个，失败 " + failed + " 个");
        } catch (Exception e) {
            Log.e(TAG, "快照迁移异常", e);
        }
    }

    /** renameTo 失败时的兜底：复制字节流（失败则清掉半成品，不留损坏文件） */
    private boolean copyFile(File src, File dest) {
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            out.flush();
            return true;
        } catch (IOException e) {
            Log.e(TAG, "复制快照失败: " + src.getName(), e);
            // 只清理本次可能写出的半成品文件；若该路径是目录，绝不能删
            if (dest.isFile()) dest.delete();
            return false;
        }
    }

    /**
     * 快照文件路径。
     *
     * 键里带上服务器 id（folderPath 由调用方传入「服务器 id + 相对路径」的
     * cacheKey），这样两台服务器相同路径的目录快照各自独立 ——
     * 不需要在切服务器时清空全部快照了。
     */
    private File getSnapshotFile(String folderPath) {
        String hash = getHashFromPath(folderPath);
        File snapshotDir = getSnapshotDirectory();
        if (!snapshotDir.exists()) {
            snapshotDir.mkdirs();
        }
        return new File(snapshotDir, hash + ".json");
    }

    private String getHashFromPath(String path) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = md.digest(path.getBytes());
            
            StringBuilder hexString = new StringBuilder();
            for (byte b : hashBytes) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) hexString.append('0');
                hexString.append(hex);
            }
            return hexString.toString().substring(0, 16); // 取前16位
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(path.hashCode());
        }
    }

    private String getFileExtension(String path) {
        int dotIndex = path.lastIndexOf('.');
        if (dotIndex != -1 && dotIndex < path.length() - 1) {
            return path.substring(dotIndex);
        }
        return "";
    }

    private static final String MIGRATION="storage_migration";
    private String migrationWarning;
    public synchronized String migrationWarning() { return migrationWarning; }
    /** Recovery runs before map loading; the single durable preferences commit is the decision. */
    private void recoverStorageMigration() {
        String raw=preferences.getString(MIGRATION,null);if(raw==null)return;
        try {
            JSONObject journal=new JSONObject(raw);boolean committed=journal.optBoolean("committed");
            JSONArray entries=journal.getJSONArray("entries");boolean failed=false;
            for(int i=0;i<entries.length();i++) {
                JSONObject entry=entries.getJSONObject(i);
                String path=committed?entry.getString("source"):entry.optString("target",null);
                if(path==null)path=storage.find(journal.getString("targetRoot"),entry.getString("name"));
                if(path==null)continue;
                try {
                    String cleanupRoot=journal.getString(committed?"sourceRoot":"targetRoot");
                    if(storage.list(cleanupRoot).contains(path))storage.delete(path);
                }catch(IOException e){failed=true;Log.w(TAG,"迁移清理失败",e);}
            }
            if(!failed) {
                if(!preferences.edit().remove(MIGRATION).commit())throw new IOException("恢复日志提交失败");
                migrationWarning=null;
            }else migrationWarning=committed?"已切换目录，但旧文件清理失败；原文件仍保留，请恢复介质/授权后重启":"迁移未提交，原配置保留；目标残留清理失败，请恢复介质/授权后重启";
        }catch(IOException|JSONException e){migrationWarning="迁移恢复失败，原数据保留："+e.getMessage();Log.e(TAG,migrationWarning,e);}
    }
    public synchronized String migrateStorage(boolean snapshots,android.net.Uri selectedTree,
            java.util.function.BooleanSupplier cancelled,java.util.function.Consumer<String> progress) throws IOException {
        if(!storageMigrating)throw new IOException("未取得迁移锁");
        if(preferences.contains(MIGRATION)) {recoverStorageMigration();if(preferences.contains(MIGRATION))throw new IOException(migrationWarning);}
        snapshotEpoch++; // Reject every network request started before this boundary.
        String oldRoot=storageRoot(snapshots);
        String root=selectedTree==null?storage.defaultRoot(snapshots):storage.dedicated(selectedTree,snapshots);
        if(root.equals(oldRoot))return "已经使用默认目录";
        storage.probe(oldRoot);storage.probe(root);
        try {
            Map<String,String> sources=snapshots?snapshotEntries():new java.util.TreeMap<>(downloadMap);
            if(!snapshots)for(Map.Entry<String,String> source:sources.entrySet())if(!ownedDownload(source.getKey(),source.getValue()))throw new IOException("下载映射指向未拥有的文件，已停止迁移");
            // Include every app-managed file, including interrupted temp/orphan writes, not just new data.
            Map<String,String> extra=new java.util.TreeMap<>();
            for(String source:storage.list(oldRoot)) {
                String name=storage.name(source);
                if((StorageIO.content(oldRoot)||name.matches("[0-9a-f]{16}.*")||name.endsWith(".part")||name.startsWith(".snapshot-"))&&!sources.containsValue(source))extra.put("orphan:"+name,source);
            }
            sources.putAll(extra);
            JSONObject journal=new JSONObject();journal.put("committed",false);journal.put("targetRoot",root);journal.put("sourceRoot",oldRoot);
            JSONArray entries=new JSONArray();journal.put("entries",entries);
            if(!preferences.edit().putString(MIGRATION,journal.toString()).commit())throw new IOException("无法写入迁移日志");
            Map<String,String> next=new HashMap<>();int done=0;
            for(Map.Entry<String,String> source:sources.entrySet()) {
                if(cancelled.getAsBoolean())throw new IOException("已取消，原目录保留");
                String name;
                if(snapshots&&!source.getKey().startsWith("orphan:"))name=source.getKey();
                else if(!snapshots&&!source.getKey().startsWith("orphan:"))name=downloadName(source.getKey());
                else name=storage.name(source.getValue());
                // Unique staged names avoid replacing any destination bytes before commit.
                if(!snapshots||StorageIO.content(root)||source.getKey().startsWith("orphan:"))name+="-"+java.util.UUID.randomUUID();
                if(storage.find(root,name)!=null)throw new IOException("目标已有同名文件；为保护数据，未切换目录");
                JSONObject entry=new JSONObject();entry.put("source",source.getValue());entry.put("name",name);entries.put(entry);
                if(!preferences.edit().putString(MIGRATION,journal.toString()).commit())throw new IOException("无法保存迁移日志");
                String target=storage.create(root,name);entry.put("target",target);
                if(!preferences.edit().putString(MIGRATION,journal.toString()).commit())throw new IOException("无法保存迁移日志");
                storage.copyVerified(source.getValue(),target,cancelled);
                if(!source.getKey().startsWith("orphan:"))next.put(source.getKey(),target);
                progress.accept("复制并校验 "+(++done)+" / "+sources.size());
            }
            if(cancelled.getAsBoolean())throw new IOException("已取消，原目录保留");
            String rootKey=snapshots?"snapshot_root":"download_root";
            String mapKey=snapshots?"snapshot_pointers":KEY_DOWNLOAD_MAP;
            String previousRoot=preferences.getString(rootKey,null),previousMap=preferences.getString(mapKey,null);
            journal.put("committed",true);
            SharedPreferences.Editor editor=preferences.edit().putString(snapshots?"snapshot_root":"download_root",root)
                    .putString(snapshots?"snapshot_pointers":KEY_DOWNLOAD_MAP,new JSONObject(next).toString()).putString(MIGRATION,journal.toString());
            if(!editor.commit()) {
                // SharedPreferences updates memory even when disk commit fails. Restore its view
                // before recovery so an unsuccessful decision can never delete source bytes.
                journal.put("committed",false);
                SharedPreferences.Editor rollback=preferences.edit().putString(MIGRATION,journal.toString());
                if(previousRoot==null)rollback.remove(rootKey);else rollback.putString(rootKey,previousRoot);
                if(previousMap==null)rollback.remove(mapKey);else rollback.putString(mapKey,previousMap);
                rollback.commit();
                throw new IOException("配置提交失败，原目录保留");
            }
            if(!snapshots){downloadMap=new HashMap<>(next);downloadsChanged();}else snapshotsChanged();
            recoverStorageMigration();
            return migrationWarning==null?"迁移完成，全部文件已校验":"迁移完成。"+migrationWarning;
        }catch(JSONException e){recoverStorageMigration();throw new IOException("迁移日志错误",e);}
        catch(IOException|RuntimeException e){recoverStorageMigration();throw new IOException(e.getMessage(),e);}
    }

    private JSONObject fileToJson(WebDAVFile file) throws JSONException {
        JSONObject json = new JSONObject();
        json.put("href", file.getHref());
        // relativePath 必须持久化：导航、下载地址构造都依赖它，
        // 快照恢复后若缺失会退化成用 displayName 拼路径 —— 中文与
        // 特殊字符场景下会拼错路径，进而出现 404 或列表错乱
        json.put("relativePath", file.getRelativePath());
        json.put("displayName", file.getDisplayName());
        json.put("contentLength", file.getContentLength());
        json.put("contentType", file.getContentType());
        json.put("lastModified", file.getLastModified());
        json.put("etag", file.getEtag());
        json.put("isCollection", file.isCollection());
        json.put("downloadState", file.getDownloadState().name());
        json.put("localPath", file.getLocalPath());
        // 服务器归属必须持久化：快照恢复后条目要仍知道自己的来源，
        // 否则取流会退化成「用当前服务器地址取旧路径」
        json.put("serverId", file.getServerId());
        json.put("serverName", file.getServerName());
        return json;
    }

    private WebDAVFile jsonToFile(JSONObject json) throws JSONException {
        WebDAVFile file = new WebDAVFile();
        file.setHref(json.optString("href"));
        // 兼容旧版快照：此前未保存 relativePath，缺失时从 href 推导
        String rel = json.optString("relativePath", "");
        if (rel.isEmpty()) {
            String href = file.getHref();
            if (href != null && !href.isEmpty()) {
                rel = href.startsWith("/") ? href.substring(1) : href;
            }
        }
        file.setRelativePath(rel);
        file.setDisplayName(json.optString("displayName"));
        file.setContentLength(json.optLong("contentLength"));
        file.setContentType(json.optString("contentType"));
        file.setLastModified(json.optLong("lastModified"));
        file.setEtag(json.optString("etag"));
        file.setCollection(json.optBoolean("isCollection"));
        
        String downloadStateStr = json.optString("downloadState");
        if (!downloadStateStr.isEmpty()) {
            try {
                file.setDownloadState(WebDAVFile.DownloadState.valueOf(downloadStateStr));
            } catch (IllegalArgumentException e) {
                file.setDownloadState(WebDAVFile.DownloadState.NOT_DOWNLOADED);
            }
        }
        
        // Download map, not stale snapshot metadata, owns the location.
        file.setLocalPath(null);
        file.setServerId(json.optString("serverId"));
        file.setServerName(json.optString("serverName"));
        return file;
    }
}
