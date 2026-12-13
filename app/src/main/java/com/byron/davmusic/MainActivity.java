package com.byron.davmusic;

import androidx.appcompat.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity implements 
        FileListAdapter.OnItemClickListener,
        MusicPlayer.OnPlaybackListener,
        SwipeRefreshLayout.OnRefreshListener {
    
    private static final String TAG = "MainActivity";
    
    private Toolbar toolbar;
    private TextView pathTextView;
    private TextView networkStatusTextView;
    private SwipeRefreshLayout swipeRefreshLayout;
    private RecyclerView recyclerView;
    private LinearLayout miniPlayerLayout;
    private TextView playerTitleTextView;
    private ImageButton playPauseButton;
    private ImageButton previousButton;
    private ImageButton nextButton;
    /** 播放模式按钮：点击循环切换（顺序 / 列表循环 / 单曲循环 / 随机） */
    private ImageButton playModeButton;
    private SeekBar playerProgressBar;
    /** 播放时间文本：当前进度 / 总时长 */
    private TextView playerCurrentTimeText;
    private TextView playerTotalTimeText;
    
    private FileListAdapter fileListAdapter;
    private ExecutorService executorService;
    private Handler mainHandler;
    private ProgressDialog progressDialog;
    
    private RemoteLogger rlog;
    private WebDAVClient webDAVClient;
    private LocalCacheManager cacheManager;
    private MusicPlayer musicPlayer;
    
    private List<String> pathStack = new ArrayList<>();
    private String currentPath = "/";
    /**
     * 当前正在浏览的服务器。
     *
     * null = 停留在「根目录」，也就是服务器列表本身。
     * 非 null = 已进入某个服务器的目录树，currentPath 是它在【该服务器内】
     * 的相对路径（不含服务器前缀）。
     *
     * 这是「服务器当根目录」的核心状态：服务器本身就是第一层目录，
     * 因此不需要「活动服务器」这种全局概念，也不会出现
     * 「切了服务器但界面还在用旧地址」的两套状态。
     */
    private ServerProfile currentServer;
    private boolean isOfflineMode = false;
    private android.os.Parcelable searchReturnState;
    private String pendingLocateRelativePath;
    private String pendingLocateServerId;
    private boolean returningFromSearch;
    private Bundle pendingScrollState;
    // Only active ancestors are retained: backing out consumes one entry, not a history cache.
    private final List<Bundle> parentScrollStates = new ArrayList<>();
    private Bundle serverRootScrollState;
    private boolean isSeeking = false;   // 用户正在拖动进度条时，暂停自动刷新

    /**
     * 右上角「新建文件夹」菜单项上一次的可见性状态。
     *
     * 用于在「进入/退出服务器」时只失效一次选项菜单 —— 选项菜单创建之后
     * 并不会每次显示都重新走 onPrepareOptionsMenu，不主动
     * invalidateOptionsMenu 的话，从服务器退回列表后「新建文件夹」会留在
     * 右上角，而那一层根本没有可新建的对象。
     */
    private boolean menuInServerState = false;

    /**
     * 目录加载请求序号。
     *
     * 解决的问题：目录列表有多个异步渲染路径（快照、网络、离线列举、
     * 失败回退），它们都通过 setFiles() 更新同一个适配器。若两个请求
     * 交叠（例如快速"进目录→返回"），后完成的会覆盖先完成的 ——
     * 表现为列表内容闪烁、条目时有时无。
     *
     * 用法：发起加载时 ++loadToken 并记下局部值，异步回调里先比对
     * 是否仍等于当前 loadToken，不等就说明已有更新的请求，直接丢弃。
     */
    private int loadToken = 0;

    // ---- 目录内存缓存 ----
    //
    // 目的：大幅减少对服务器的请求。
    // 用户"进目录 → 返回 → 再进另一个目录"是最高频的操作序列，
    // 其中"返回上级"所需的数据刚刚才请求过，完全没必要重新拉取。
    //
    // 策略（stale-while-revalidate 的内存版）：
    //   · 命中且未过期（TTL 内） → 直接渲染，一个请求都不发
    //   · 命中但已过期           → 先渲染，再后台静默刷新
    //   · 未命中                 → 走原有"磁盘快照优先 + 网络请求"流程
    //
    // 为什么需要 TTL 而不是永久缓存：长时间停留后云盘内容可能已变化
    // （尤其本应用支持上传/删除），超过 TTL 就静默校准一次。
    private static final long DIR_CACHE_TTL_MS = 5 * 60 * 1000L;   // 5 分钟

    /** 路径 → 该目录的文件列表 */
    private final Map<String, List<WebDAVFile>> dirCache = new HashMap<>();
    /** 路径 → 写入缓存的时间戳 */
    private final Map<String, Long> dirCacheTime = new HashMap<>();

    /**
     * 写入内存缓存。
     *
     * 空列表也要缓存 —— 「这个目录是空的」同样是一个有效事实，缓存它才能
     * 让重复进入不产生请求。早期实现把空列表当成「没有内容」直接跳过，
     * 导致空目录永远命中不了缓存，每次进入都重新 PROPFIND
     * （真机实测：某个大目录 21 次进入 = 21 次请求，0 次缓存写入）。
     *
     * 之所以现在能安全地缓存空列表：畸形响应已在
     * WebDAVClient.parsePropfindResponse 里被拦成 onError，
     * 所以能走到这里的空列表就是「目录确实为空」。
     */
    private void putDirCache(String path, List<WebDAVFile> files) {
        if (path == null || files == null) return;
        dirCache.put(path, new ArrayList<>(files));
        dirCacheTime.put(path, System.currentTimeMillis());
        if (rlog != null) rlog.i(TAG, "[内存缓存] 写入 " + path + " (" + files.size() + " 项)");
    }

    /**
     * 读取内存缓存；未命中返回 null。
     *
     * 注意：空列表是【有效命中】，不能当成未命中返回 null，
     * 否则空目录的缓存写了也读不到。
     */
    private List<WebDAVFile> getDirCache(String path) {
        List<WebDAVFile> cached = dirCache.get(path);
        if (cached == null) return null;
        return new ArrayList<>(cached);
    }

    /** 缓存是否仍然新鲜（TTL 内） */
    private boolean isDirCacheFresh(String path) {
        Long t = dirCacheTime.get(path);
        if (t == null) return false;
        return (System.currentTimeMillis() - t) < DIR_CACHE_TTL_MS;
    }

    /** 让某目录的缓存失效（上传/删除后调用） */
    private void invalidateDirCache(String path) {
        if (path == null) return;
        dirCache.remove(path);
        dirCacheTime.remove(path);
        if (rlog != null) rlog.i(TAG, "[内存缓存] 失效 " + path);
    }

    /** 判断异常是否代表服务端限流（429），用于给用户明确提示 */
    private boolean isRateLimitError(Exception e) {
        if (e == null) return false;
        String msg = e.getMessage();
        if (msg == null) return false;
        String s = msg.toLowerCase();
        return s.contains("429") || s.contains("too many") || s.contains("rate");
    }

    // ---- 上传相关 ----
    /** 系统文件选择器（SAF），可多选；无需存储权限 */
    private androidx.activity.result.ActivityResultLauncher<String[]> uploadPicker;
    /** Android 13+ 通知权限申请 */
    private androidx.activity.result.ActivityResultLauncher<String> notificationPermLauncher;
    /** 服务器管理页的回传：用户可能点了「进入某台服务器」 */
    private androidx.activity.result.ActivityResultLauncher<Intent> serverManageLauncher;
    /** 多选上传的队列，逐个串行上传 */
    private final java.util.Deque<Uri> uploadQueue = new java.util.ArrayDeque<>();
    private int uploadTotal = 0;
    private int uploadDone = 0;
    /** 上传进度对话框（带百分比，不可取消误触） */
    private AlertDialog uploadDialog;
    private TextView uploadProgressText;
    private android.widget.ProgressBar uploadProgressBar;
    
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // 注册系统文件选择器（必须在 onCreate 内、onStart 之前完成注册）。
        // 用 SAF（ACTION_OPEN_DOCUMENT）而不是 READ_EXTERNAL_STORAGE：
        // 系统代我们读取用户选中的文件，因此无需任何存储权限。
        uploadPicker = registerForActivityResult(
                new androidx.activity.result.contract.ActivityResultContracts
                        .OpenMultipleDocuments(),
                uris -> {
                    if (uris == null || uris.isEmpty()) {
                        return;   // 用户取消
                    }
                    startUpload(uris);
                });

        // Android 13+ 通知需要运行时授权。未授权时前台服务仍能运行
        // （保活有效），但通知不可见、锁屏控制缺失，因此主动申请一次。
        notificationPermLauncher = registerForActivityResult(
                new androidx.activity.result.contract.ActivityResultContracts
                        .RequestPermission(),
                granted -> {
                    if (rlog != null) {
                        rlog.i(TAG, "通知权限申请结果: " + granted);
                    }
                });
        requestNotificationPermissionIfNeeded();

        // 服务器管理页可能带回「进入某台服务器」的指令
        serverManageLauncher = registerForActivityResult(
                new androidx.activity.result.contract.ActivityResultContracts
                        .StartActivityForResult(),
                result -> {
                    Intent data = (result == null) ? null : result.getData();
                    String enterId = (data == null) ? null
                            : data.getStringExtra(ServerManageActivity.EXTRA_ENTER_SERVER_ID);
                    if (enterId != null) {
                        ServerProfile target = findServerById(enterId);
                        if (target != null) {
                            enterServer(target);
                            return;
                        }
                    }
                    // 没带「进入」指令：只刷新清单（可能新增/删除/改名了）
                    syncServerListState();
                });

        // 无需运行时权限：下载写入的是 App 私有目录（getExternalFilesDir），
        // 上传通过系统文件选择器（SAF）由系统代读，均不需要存储权限。
        initViews();
        initManagers();
        initPlayer();

        executorService = Executors.newSingleThreadExecutor();
        mainHandler = new Handler(Looper.getMainLooper());

        // 恢复上次的导航位置（Activity 被系统回收后重建时，
        // 若不恢复会退回根目录，表现为"切回前台回到首页"）
        boolean restored = restoreNavState(savedInstanceState);
        openHistoryDirectoryIntent();
        // Restore only when the directory's matching data arrives; empty listings do not consume it.
        fileListAdapter.registerAdapterDataObserver(new RecyclerView.AdapterDataObserver() {
            @Override public void onChanged() {
                restoreScrollPos(pendingScrollState);
                locatePendingSearchTrack();
            }
        });
        loadCurrentPath();

        // 若此前已在播放（服务仍在运行），确保前台服务处于活动状态。
        // 这样即便 Activity 被回收重建，保活链条也不会断。
        if (musicPlayer != null && musicPlayer.getCurrentTrack() != null) {
            MusicService.start(this);
            if (rlog != null) rlog.i(TAG, "检测到已有播放，重新确保前台服务运行");
        }

        if (rlog != null) {
            rlog.i(TAG, "onCreate 完成: restored=" + restored
                    + " path=" + currentPath);
        }
    }
    
    private void initViews() {
        // 初始化 Toolbar
        toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
        
        // 路径显示
        pathTextView = findViewById(R.id.pathTextView);
        networkStatusTextView = findViewById(R.id.networkStatusTextView);
        
        // 下拉刷新
        swipeRefreshLayout = findViewById(R.id.swipeRefreshLayout);
        swipeRefreshLayout.setOnRefreshListener(this);
        swipeRefreshLayout.setColorSchemeResources(
                android.R.color.holo_blue_bright,
                android.R.color.holo_green_light,
                android.R.color.holo_orange_light,
                android.R.color.holo_red_light
        );
        
        // RecyclerView
        recyclerView = findViewById(R.id.recyclerView);
        recyclerView.setLayoutManager(new LinearLayoutManager(this));
        
        fileListAdapter = new FileListAdapter(this);
        fileListAdapter.setOnItemClickListener(this);
        recyclerView.setAdapter(fileListAdapter);
        attachSwipeToDelete();
        
        // 迷你播放器
        miniPlayerLayout = findViewById(R.id.miniPlayerLayout);
        playerTitleTextView = findViewById(R.id.playerTitleTextView);
        playPauseButton = findViewById(R.id.playPauseButton);
        previousButton = findViewById(R.id.previousButton);
        nextButton = findViewById(R.id.nextButton);
        playModeButton = findViewById(R.id.playModeButton);
        playerProgressBar = findViewById(R.id.playerProgressBar);
        playerCurrentTimeText = findViewById(R.id.playerCurrentTimeText);
        playerTotalTimeText = findViewById(R.id.playerTotalTimeText);

        // 进度条可拖动：用户按住/拖动时暂停自动刷新，松手后 seekTo。
        // 若不做这个保护，播放进度每秒回调会把手柄"拽"回去，表现为拖不动。
        playerProgressBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                // 拖动时不需要额外处理，松手才真正 seek
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                isSeeking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                musicPlayer.seekTo(seekBar.getProgress());
                isSeeking = false;
            }
        });
        
        // 播放器按钮点击事件
        playPauseButton.setOnClickListener(v -> togglePlayPause());
        previousButton.setOnClickListener(v -> playPrevious());
        nextButton.setOnClickListener(v -> playNext());

        // 播放模式：点击循环切换。模式会被 MusicPlayer 记住（下次启动仍在），
        // 这里弹一条提示 —— 图标只有形状差别，不提示用户不知道切到哪个了。
        playModeButton.setOnClickListener(v -> {
            int mode = musicPlayer.cyclePlayMode();
            toast(getString(R.string.btn_play_mode) + "：" + playModeLabel(mode));
        });
        
        miniPlayerLayout.setOnClickListener(v -> {
            // 展开全屏歌词页。没有播放中的歌曲时入口不存在（迷你播放器本身是隐藏的），
            // 这里再挡一次，避免空状态进到一个空页面。
            if (musicPlayer == null || musicPlayer.getCurrentTrack() == null) {
                return;
            }
            LyricsActivity.start(this);
        });
        
        // 上传按钮
        findViewById(R.id.fabUpload).setOnClickListener(v -> showUploadDialog());
        
        // 返回按钮
        findViewById(R.id.backButton).setOnClickListener(v -> navigateUp());
    }
    
    private void initManagers() {
        // 【多服务器 / 服务器即根目录】不再需要「全局活动服务器」——
        // 每条曲目自带 serverId，取流时按它找服务器，所以这里
        // 不再把某一台服务器 configure 到全局单例上。
        rlog = RemoteLogger.getInstance(this);
        cacheManager = LocalCacheManager.getInstance(this);

        // 一台都没有 → 引导去添加
        List<ServerProfile> servers = ServerStore.list(this);
        if (servers.isEmpty()) {
            toast("请先添加 WebDAV 服务器", Toast.LENGTH_LONG);
            serverManageLauncher.launch(new Intent(this, ServerManageActivity.class));
            finish();
            return;
        }
        rlog.i(TAG, "MainActivity initManagers，共 " + servers.size() + " 台服务器");

        // 兼容旧代码：webDAVClient 保留指向「第一台」的实例，
        // 但所有按目录/按曲目的请求都走各自条目的服务器（见 clientFor）
        webDAVClient = WebDAVClient.forServer(servers.get(0));

        musicPlayer = MusicPlayer.getInstance(this);
        musicPlayer.addPlaybackListener(this);
    }

    /**
     * 构造缓存键：服务器 id + 目录相对路径。
     *
     * 目录的内存缓存与磁盘快照都用它做键，于是「两台服务器有同名目录」
     * 这件事天然不再冲突 —— 切换服务器不必再清空缓存（旧实现要清）。
     * 没有服务器（根目录）时退回纯路径。
     */
    private String cacheKeyOf(ServerProfile server, String path) {
        String p = (path == null || path.isEmpty()) ? "/" : path;
        if (server == null || server.getId() == null || server.getId().isEmpty()) {
            return p;
        }
        return server.getId() + ":" + p;
    }

    /** 取某台服务器的客户端（目录浏览、上传等按服务器发请求） */
    private WebDAVClient clientFor(ServerProfile profile) {
        // profile 为 null 时（例如旧快照里的条目没有服务器归属）
        // 退回已初始化的那台，避免 NPE；调用方不应依赖此时的正确性
        if (profile == null) {
            if (webDAVClient == null) {
                List<ServerProfile> all = ServerStore.list(this);
                webDAVClient = WebDAVClient.forServer(all.isEmpty() ? null : all.get(0));
            }
            return webDAVClient;
        }
        return WebDAVClient.forServer(profile);
    }

    /** 组装 Basic 认证头（WebDAVClient 与播放器流式请求都要用同一份） */
    private Map<String, String> buildAuthHeaders(String username, String password) {
        Map<String, String> authHeaders = new HashMap<>();
        String credentials = username + ":" + password;
        authHeaders.put("Authorization", "Basic " + android.util.Base64.encodeToString(
                credentials.getBytes(), android.util.Base64.NO_WRAP));
        return authHeaders;
    }
    
    private void initPlayer() {
        updatePlayerUI();
    }
    
    /** 进入某台服务器：清空导航状态，从它的根目录开始浏览 */
    private boolean openHistoryDirectoryIntent() {
        Intent intent = getIntent();
        String serverId = intent.getStringExtra("search_history_server_id");
        String relativePath = intent.getStringExtra("search_history_path");
        if (serverId == null || relativePath == null || relativePath.isEmpty()) return false;
        ServerProfile server = findServerById(serverId);
        if (server == null || !server.isComplete()) return false;
        String[] parts = relativePath.split("/");
        if (parts.length < 2) return false;
        String directory = "/";
        pathStack.clear();
        parentScrollStates.clear();
        for (int i = 0; i < parts.length - 1; i++) {
            if (parts[i].isEmpty() || parts[i].equals(".") || parts[i].equals("..")) return false;
            pathStack.add(directory);
            parentScrollStates.add(null);
            directory = directory.equals("/") ? "/" + parts[i] : directory + "/" + parts[i];
        }
        currentServer = server;
        currentPath = directory;
        if (intent.getBooleanExtra("search_history_locate", false)) {
            pendingLocateServerId = serverId;
            pendingLocateRelativePath = relativePath;
        }
        intent.removeExtra("search_history_locate");
        intent.removeExtra("search_history_server_id");
        intent.removeExtra("search_history_path");
        return true;
    }

    private void enterServer(ServerProfile profile) {
        if (profile == null) return;
        if (!profile.isComplete()) {
            toast(getString(R.string.msg_server_incomplete));
            return;
        }
        if (rlog != null) {
            rlog.i(TAG, "进入服务器: " + profile.getDisplayName() + " (" + profile.getUrl() + ")");
        }
        if (currentServer == null) serverRootScrollState = captureScrollState();
        resetPendingScroll();
        parentScrollStates.clear();
        currentServer = profile;
        // 换服务器时必须重置导航状态与请求序号，避免旧服务器的
        // 异步回调回来把列表覆盖成另一台的内容
        pathStack.clear();
        currentPath = "/";
        loadToken++;
        if (fileListAdapter != null) {
            fileListAdapter.setFiles(new ArrayList<>());
        }
        loadCurrentPath();
    }

    /** 回到根目录（服务器列表） */
    private void exitToServerRoot() {
        resetPendingScroll();
        parentScrollStates.clear();
        currentServer = null;
        pathStack.clear();
        currentPath = "/";
        pendingScrollState = serverRootScrollState;
        serverRootScrollState = null;
        loadToken++;        // 作废在途请求
        loadCurrentPath();
    }

    /**
     * 根目录：列出全部已保存的服务器（每台当做一个「文件夹」）。
     * 不发起任何网络请求，纯本地渲染。
     */
    private void showServerRoot() {
        updateNetworkStatus();
        List<ServerProfile> servers = ServerStore.list(this);

        List<WebDAVFile> rows = new ArrayList<>();
        for (ServerProfile p : servers) {
            WebDAVFile f = new WebDAVFile();
            // 用「服务器」这个虚拟容器承载，isCollection=true 让它
            // 复用文件列表的文件夹渲染与点击进入逻辑
            f.setDisplayName(p.getDisplayName());
            f.setCollection(true);
            f.setServerId(p.getId());
            f.setServerName(p.getDisplayName());
            f.setRelativePath("");
            rows.add(f);
        }

        fileListAdapter.setFiles(rows);
        fileListAdapter.setOfflineMode(false);
        updatePathDisplay();
        swipeRefreshLayout.setRefreshing(false);

        if (rlog != null) {
            rlog.i(TAG, "[根目录] 列出服务器 " + rows.size() + " 台");
        }
    }

    /**
     * 根目录下长按一个服务器条目 = 打开它的管理菜单（编辑/删除）。
     *
     * 为什么在览浏层也放管理入口：用户想改服务器往往正处在根目录，
     * 不该被迫跳进「服务器管理页」再返回。管理页仍然保留，
     * 作为集中管理（尤其是「新增」和首次配置）的地方。
     */
    private void showServerItemMenu(WebDAVFile row) {
        final ServerProfile profile = findServerById(row.getServerId());
        if (profile == null) {
            toast("该服务器已被删除");
            loadCurrentPath();
            return;
        }

        new AlertDialog.Builder(this)
                .setTitle(profile.getDisplayName())
                .setItems(new CharSequence[]{
                        getString(R.string.menu_edit_server),
                        getString(R.string.menu_delete_server),
                }, (d, which) -> {
                    if (which == 0) {
                        showServerEditDialog(profile);
                    } else {
                        confirmDeleteServer(profile);
                    }
                })
                .show();
    }

    /** 根目录内联编辑服务器（与服务器管理页共用同一套校验规则） */
    private void showServerEditDialog(final ServerProfile existing) {
        View view = getLayoutInflater().inflate(R.layout.dialog_server_edit, null);
        final EditText nameInput = view.findViewById(R.id.editServerName);
        final EditText urlInput = view.findViewById(R.id.editServerUrl);
        final EditText userInput = view.findViewById(R.id.editServerUsername);
        final EditText passInput = view.findViewById(R.id.editServerPassword);
        final Button testButton = view.findViewById(R.id.btnTestConnection);
        final TextView resultView = view.findViewById(R.id.testResultText);

        nameInput.setText(existing.getName());
        urlInput.setText(existing.getUrl());
        userInput.setText(existing.getUsername());
        passInput.setText(existing.getPassword());

        testButton.setOnClickListener(v -> {
            final String url = urlInput.getText().toString().trim();
            if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) {
                resultView.setVisibility(View.VISIBLE);
                resultView.setText(getString(R.string.error_invalid_url));
                resultView.setTextColor(androidx.core.content.ContextCompat.getColor(
                        this, R.color.error));
                return;
            }
            testButton.setEnabled(false);
            resultView.setVisibility(View.VISIBLE);
            resultView.setText(getString(R.string.msg_testing));
            resultView.setTextColor(androidx.core.content.ContextCompat.getColor(
                    this, R.color.text_secondary));

            WebDAVClient.testConnectionWith(url,
                    userInput.getText().toString().trim(),
                    passInput.getText().toString(),
                    new WebDAVClient.WebDAVCallback<Integer>() {
                        @Override
                        public void onSuccess(Integer code) {
                            runOnUiThread(() -> {
                                if (isFinishing() || isDestroyed()) return;
                                testButton.setEnabled(true);
                                boolean ok = code != null && code >= 200 && code < 300;
                                resultView.setText(ok
                                        ? getString(R.string.msg_connection_success) + "（HTTP " + code + "）"
                                        : getString(R.string.msg_connection_http_error,
                                                code == null ? -1 : code));
                                // 注意用 MainActivity.this：这里在匿名回调内部，
                                // 写 this 指的是 WebDAVCallback 而非 Activity
                                resultView.setTextColor(androidx.core.content.ContextCompat.getColor(
                                        MainActivity.this,
                                        ok ? R.color.network_online : R.color.error));
                            });
                        }

                        @Override
                        public void onError(Exception e) {
                            runOnUiThread(() -> {
                                if (isFinishing() || isDestroyed()) return;
                                testButton.setEnabled(true);
                                String detail = (e == null || e.getMessage() == null) ? "" : e.getMessage();
                                resultView.setText(getString(R.string.msg_connection_failed) + "：" + detail);
                                resultView.setTextColor(androidx.core.content.ContextCompat.getColor(
                                        MainActivity.this, R.color.error));
                            });
                        }
                    });
        });

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.title_edit_server)
                .setView(view)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.btn_save, null)
                .create();
        dialog.show();

        // 校验不过就保持对话框打开，避免用户重敲
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String name = nameInput.getText().toString().trim();
            String url = urlInput.getText().toString().trim();
            String user = userInput.getText().toString().trim();
            String pass = passInput.getText().toString();

            if (name.isEmpty()) {
                toast(getString(R.string.error_alias_required));
                return;
            }
            if (ServerStore.isAliasTaken(this, name, existing)) {
                toast(getString(R.string.error_alias_duplicate, name));
                return;
            }
            if (url.isEmpty()) {
                toast(getString(R.string.error_server_url_required));
                return;
            }
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                toast(getString(R.string.error_invalid_url));
                return;
            }
            if (user.isEmpty()) {
                toast(getString(R.string.error_username_required));
                return;
            }
            if (pass.isEmpty()) {
                toast(getString(R.string.error_password_required));
                return;
            }

            existing.setName(name);
            existing.setUrl(url);
            existing.setUsername(user);
            existing.setPassword(pass);
            ServerStore.update(this, existing);

            dialog.dismiss();
            toast(getString(R.string.msg_server_updated, existing.getDisplayName()));
            // 别名可能改了，根目录要重绘；若正在浏览的就是它，标题也要更新
            showServerRoot();
        });
    }

    /** 根目录内联删除服务器 */
    private void confirmDeleteServer(final ServerProfile profile) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.title_delete_server)
                .setMessage(getString(R.string.msg_confirm_delete_server, profile.getDisplayName()))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.menu_delete_server, (d, w) -> {
                    boolean wasCurrent = currentServer != null
                            && currentServer.getId().equals(profile.getId());
                    ServerStore.remove(this, profile.getId());
                    if (rlog != null) {
                        rlog.i(TAG, "已删除服务器: " + profile.getDisplayName()
                                + "（是否为当前浏览=" + wasCurrent + "）");
                    }
                    List<ServerProfile> remain = ServerStore.list(this);
                    if (remain.isEmpty()) {
                        toast(getString(R.string.msg_deleted_last_server));
                        showServerRoot();
                        return;
                    }
                    toast(getString(R.string.msg_server_deleted,
                            profile.getDisplayName()));
                    if (wasCurrent) {
                        exitToServerRoot();
                    } else {
                        showServerRoot();
                    }
                })
                .show();
    }

    /**
     * 加载当前目录。
     *
     * 策略：缓存优先 + 后台刷新（stale-while-revalidate）。
     *   1. 有本地快照 → 立即渲染，用户瞬间看到内容
     *   2. 同时发起网络请求
     *   3. 新数据回来后覆盖快照、刷新 UI
     *
     * 离线分支（关键修正）：不再使用"目录快照"，而是列出
     * 【实际已下载到本地的音频】，按当前路径过滤。原因：
     * 目录快照记录的是"上次联网时云端有什么"，其中大部分并未下载，
     * 离线时点开必然播放失败；且从未访问过的目录没有快照，
     * 表现为"同一文件夹不同时间进去内容还不一样"。
     */
    private void loadCurrentPath() {
        if (pendingScrollState != null
                && (!java.util.Objects.equals(pendingScrollState.getString(STATE_SERVER_ID, null),
                        currentServer == null ? null : currentServer.getId())
                    || !java.util.Objects.equals(pendingScrollState.getString(STATE_CURRENT_PATH, "/"), currentPath))) {
            pendingScrollState = null;
            searchReturnState = null;
        }
        // 【根目录 = 服务器列表】
        // 这是「服务器即根目录」的入口：根目录不请求任何 WebDAV，
        // 直接把已保存的服务器当作「文件夹」列出来，点进去才是那台
        // 服务器的目录树。因此这里不走缓存/快照/网络那套流程。
        if (currentServer == null) {
            showServerRoot();
            return;
        }

        if (!webDAVClient.isConfigured()) {
            // 如果未配置，跳转到配置界面
            serverManageLauncher.launch(new Intent(this, ServerManageActivity.class));
            finish();
            return;
        }

        // 网络恢复检测：isOfflineMode 之前是单向开关（只会被置 true），
        // 导致联网后仍卡在离线模式。这里在每次加载前先根据真实网络状态
        // 复位 —— 有网络且用户未手动锁定离线，就回到在线模式。
        refreshOfflineFlag();

        updateNetworkStatus();
        updatePathDisplay();

        // 本次加载的序号：所有异步回调都必须携带它回来比对，
        // 否则交叠的旧请求会覆盖新请求的结果（列表闪烁、条目时有时无）
        final int token = ++loadToken;
        final String requestPath = currentPath;
        // 缓存键 = 服务器 id + 目录相对路径：两台服务器同名目录互不干扰，
        // 因此切换服务器不再需要清空缓存
        final String cacheKey = cacheKeyOf(currentServer, requestPath);

        // 返回时先清空列表，避免把上一个目录的文件短暂显示成当前目录的内容。
        // 若下面命中快照会立刻重新填充。
        fileListAdapter.setFiles(new ArrayList<>());

        // New directories start at top; returning parents wait for matching adapter data.
        if (recyclerView != null && pendingScrollState == null) {
            recyclerView.scrollToPosition(0);
        }

        final boolean online = !isOfflineMode && NetworkUtils.isNetworkConnected(this);

        // 离线：显示完整目录（快照为主，本地文件兜底）
        if (!online) {
            showLocalDownloads(token, requestPath);
            swipeRefreshLayout.setRefreshing(false);
            return;
        }

        // 【内存缓存优先】这是减少请求的关键路径。
        // "返回上级"所需的数据刚刚才请求过，命中时一个请求都不发。
        List<WebDAVFile> mem = getDirCache(cacheKey);
        if (mem != null) {
            updateFileDownloadStates(mem);
            fileListAdapter.setFiles(mem);
            fileListAdapter.setOfflineMode(false);

            if (isDirCacheFresh(cacheKey)) {
                // 5 分钟内看过的目录：完全静默，不发任何请求
                if (rlog != null) {
                    rlog.i(TAG, "[内存缓存] 命中且新鲜，跳过网络请求: " + cacheKey
                            + " (" + mem.size() + " 项)");
                }
                swipeRefreshLayout.setRefreshing(false);
                return;
            }

            // 缓存已过期：先用旧数据渲染，再后台静默校准
            if (rlog != null) {
                rlog.i(TAG, "[内存缓存] 命中但过期，后台静默刷新: " + cacheKey);
            }
            loadFromServer(false, token, requestPath);
            return;
        }

        // 未命中内存缓存：走原有逻辑（磁盘快照先渲染 + 网络请求）
        boolean rendered = false;
        List<WebDAVFile> cached = cacheManager.loadSnapshot(cacheKey);
        // cached == null 表示「没有快照」；空列表表示「快照存在且目录为空」——
        // 两者必须区分：前者要弹 loading 去拉，后者是有效命中，直接静默刷新即可
        if (cached != null) {
            updateFileDownloadStates(cached);
            fileListAdapter.setFiles(cached);
            fileListAdapter.setOfflineMode(false);
            rendered = true;
            if (rlog != null) {
                rlog.i(TAG, "[在线] 命中磁盘快照 " + cached.size() + " 项: " + cacheKey);
            }
        } else if (rlog != null) {
            rlog.i(TAG, "[在线] 无快照: " + cacheKey);
        }

        loadFromServer(!rendered, token, requestPath);
    }

    /**
     * 根据真实网络状态复位 isOfflineMode。
     *
     * 原有缺陷：isOfflineMode 只在加载失败时被置 true，恢复网络后无人复位，
     * 于是永久停留在离线模式。这里每次加载都重新判断。
     */
    private void refreshOfflineFlag() {
        boolean connected = NetworkUtils.isNetworkConnected(this);
        if (connected && isOfflineMode) {
            isOfflineMode = false;
            if (rlog != null) rlog.i(TAG, "网络已恢复，退出离线模式");
        } else if (!connected && !isOfflineMode) {
            isOfflineMode = true;
            if (rlog != null) rlog.i(TAG, "网络已断开，进入离线模式");
        }
    }

    /**
     * 离线模式：显示【完整目录内容】（与在线时一致），并标注下载状态。
     *
     * 数据来源优先级：
     *   1. 该目录的云端快照 —— 记录完整的目录树与文件列表
     *   2. 快照缺失时，用本地已下载文件反推目录结构（兜底）
     *
     * 这样离线时仍能看到整张歌单：已下载的直接可播，未下载的点了会
     * 提示需要联网，而不是像之前那样"整个目录都看不到"或"只看到零星
     * 几个下载过的文件"。
     */
    private void showLocalDownloads(final int token, final String requestPath) {
        executorService.execute(() -> {
            if (rlog != null) rlog.i(TAG, "[离线] 开始列举: " + requestPath);

            // 主数据源：该目录的云端快照（完整列表，含未下载项）
            List<WebDAVFile> listed = cacheManager.loadSnapshot(requestPath);
            boolean fromSnapshot = listed != null && !listed.isEmpty();
            if (rlog != null) {
                rlog.i(TAG, "[离线] 快照" + (fromSnapshot ? "命中 " + listed.size() + " 项"
                        : "缺失") + ": " + requestPath);
            }

            List<WebDAVFile> items;
            if (fromSnapshot) {
                items = listed;
            } else {
                // 快照缺失（该目录从未联网浏览过，或缓存被清理）：
                // 退化为"本地已下载 + 由此推导的目录"
                items = cacheManager.listLocalTree(requestPath);
            }

            // 关键：与本地已下载内容做并集。
            // 快照可能早于某次下载（下载后没再进过该目录），
            // 只信快照会让"刚下载的歌"消失；只信本地则会让
            // "未下载的歌"消失。两者并集才能既完整又准确。
            items = mergeWithLocal(requestPath, items);

            if (!items.isEmpty()) {
                updateFileDownloadStates(items);
            }

            final boolean useSnapshot = fromSnapshot;
            final List<WebDAVFile> result = items;

            mainHandler.post(() -> {
                // 过期结果直接丢弃（快速"进目录→返回"时最关键的保护）
                if (token != loadToken || !requestPath.equals(currentPath)) {
                    Log.d(TAG, "丢弃过期的离线列表: " + requestPath);
                    return;
                }
                fileListAdapter.setOfflineMode(true);

                if (result.isEmpty()) {
                    fileListAdapter.setFiles(new ArrayList<>());
                    toast("该目录无离线数据\n（联网浏览过的目录会自动缓存列表）",
                            Toast.LENGTH_LONG);
                } else {
                    fileListAdapter.setFiles(result);
                    if (!useSnapshot) {
                        toast("离线模式（仅本地已下载内容）", Toast.LENGTH_SHORT);
                    } else {
                        toast("离线模式", Toast.LENGTH_SHORT);
                    }
                }
                updatePathDisplay();
                swipeRefreshLayout.setRefreshing(false);
            });
        });
    }

    /**
     * 从服务器加载。
     *
     * @param showLoading 是否显示加载指示。命中快照时传 false ——
     *                    已经有内容在显示，不该再盖一层 loading 遮罩。
     */
    /**
     * 从服务器加载。
     *
     * @param token       发起时的加载序号；回调中若已过期则整体丢弃
     * @param requestPath 发起时的路径；与 token 一起用于丢弃过期结果
     */
    private void loadFromServer(boolean showLoading, final int token, final String requestPath) {
        if (showLoading) {
            showLoading("正在加载...");
        }

        // 【多服务器】请求发往【当前浏览的服务器】，并把它捕获成 final，
        // 供回调里写快照/内存缓存时构造带服务器前缀的键。
        // 若在这里直接用 currentServer，用户在请求飞行途中切了服务器，
        // 回来时就会把 A 的内容写进 B 的缓存 —— 必须捕获当时的那个。
        final ServerProfile serverAtRequest = currentServer;
        final String cacheKey = cacheKeyOf(serverAtRequest, requestPath);
        final long snapshotEpoch = cacheManager.getSnapshotEpoch();

        executorService.execute(() -> {
            clientFor(serverAtRequest).listFolder(requestPath,
                    new WebDAVClient.WebDAVCallback<List<WebDAVFile>>() {
                @Override
                public void onSuccess(List<WebDAVFile> files) {
                    // 已有更新的加载请求 → 丢弃本次结果。
                    // 必须同时校验 token 与路径：仅有 token 不足以排除
                    // "同一 token 但路径已变"的情况。
                    if (token != loadToken || !requestPath.equals(currentPath)) {
                        Log.d(TAG, "丢弃过期的加载结果: " + requestPath);
                        return;
                    }
                    if (snapshotEpoch != cacheManager.getSnapshotEpoch()) return;
                    // 更新文件的下载状态
                    updateFileDownloadStates(files);

                    // 空列表也写快照 —— 「这个目录是空的」是有效事实，必须缓存，
                    // 否则每次进入都会重新 PROPFIND（真机实测：某个大目录 21 次
                    // 进入 = 21 次请求，0 次缓存写入）。
                    //
                    // 早期实现写的是 `!files.isEmpty()`，理由是「避免一次空响应
                    // 把之前缓存好的目录数据抹掉」。这个担心现在由
                    // WebDAVClient.parsePropfindResponse 承担：0 条 <response>
                    // 的畸形响应会抛异常走 onError，根本到不了这里。
                    // 所以此处的空列表只可能是「服务端明确回答目录为空」。
                    //
                    // 必须用 cacheKey 而非 currentPath：快照的 key 表示
                    // "这份数据属于哪个目录"。若用 currentPath，当用户已切到
                    // 别的目录、而这个旧请求恰好通过校验（边界情况）时，
                    // 会把 A 目录的内容写进 B 目录的快照，导致内容错乱与闪烁。
                    //
                    // cacheKey 里含服务器 id，两台服务器同名目录互不覆盖。
                    if (files != null) {
                        cacheManager.saveSnapshotIfCurrent(cacheKey, files, snapshotEpoch);
                        // Memory publication is fenced again on the UI thread below.
                    }

                    // 更新 UI
                    mainHandler.post(() -> {
                        if (token != loadToken || snapshotEpoch != cacheManager.getSnapshotEpoch()) return;
                        if (files != null) putDirCache(cacheKey, files);
                        dismissLoading();
                        fileListAdapter.setFiles(files);
                        fileListAdapter.setOfflineMode(false);
                        swipeRefreshLayout.setRefreshing(false);
                    });
                }

                @Override
                public void onError(Exception e) {
                    Log.e(TAG, "加载失败: " + e.getMessage(), e);

                    // 过期请求的失败不处理，否则会把新目录的界面搞乱
                    if (token != loadToken || !requestPath.equals(currentPath)) {
                        Log.d(TAG, "丢弃过期的错误回调: " + requestPath);
                        return;
                    }

                    // 服务端限流（429）时给明确提示。
                    // 不做退避/自动重试：本应用的关键防护是"同目录 5 分钟
                    // 内存缓存"，它已把请求量降到很低；而服务端的 429
                    // 实际由"认证失败次数"触发，密码正确时不会出现。
                    // 再加一层退避只会增加复杂度，还可能在误判时挡住正常请求。
                    if (isRateLimitError(e)) {
                        if (rlog != null) rlog.w(TAG, "服务端返回 429（限流）: " + requestPath);
                        toast("服务器繁忙，请稍后再试", Toast.LENGTH_SHORT);
                    }

                    mainHandler.post(() -> {
                        dismissLoading();
                        swipeRefreshLayout.setRefreshing(false);

                        // 已经有缓存内容在显示：静默失败即可，不打断浏览
                        if (fileListAdapter.getItemCount() > 0) {
                            toast("刷新失败，显示的是缓存数据", Toast.LENGTH_SHORT);
                            return;
                        }

                        // 没有内容可显示：退回离线模式，列出本地已下载歌曲
                        // （不再使用云端目录快照 —— 那些文件多数并未下载，
                        //   离线点开必然播放失败）
                        int localCount = cacheManager.getOfflineFileCount();
                        if (localCount > 0) {
                            toast("网络连接失败，切换到离线模式（本地已存 "
                                            + localCount + " 首）",
                                    Toast.LENGTH_SHORT);
                            isOfflineMode = true;
                            updateNetworkStatus();
                            showLocalDownloads(token, requestPath);
                        } else {
                            toast("加载失败: " + e.getMessage(), Toast.LENGTH_LONG);
                        }
                    });
                }
            });
        });
    }
    
    private void updateFileDownloadStates(List<WebDAVFile> files) {
        for (WebDAVFile file : files) {
            if (!file.isCollection()) {
                if (cacheManager.isDownloaded(file.getCacheKey())) {
                    file.setDownloadState(WebDAVFile.DownloadState.DOWNLOADED);
                    file.setLocalPath(cacheManager.getLocalLocation(file.getCacheKey()));
                } else {
                    boolean active = downloadTask != null && downloadTask.current != null
                            && downloadTask.current.getCacheKey().equals(file.getCacheKey());
                    file.setDownloadState(active ? WebDAVFile.DownloadState.DOWNLOADING : WebDAVFile.DownloadState.NOT_DOWNLOADED);
                    file.setLocalPath(null);
                }
            }
        }
    }
    
    private void updateNetworkStatus() {
        boolean isConnected = NetworkUtils.isNetworkConnected(this);
        isOfflineMode = !isConnected || isOfflineMode;
        
        if (isOfflineMode) {
            networkStatusTextView.setText("离线");
            networkStatusTextView.setTextColor(ContextCompat.getColor(this, R.color.network_offline));
        } else {
            networkStatusTextView.setText(NetworkUtils.getNetworkStatusString(this));
            networkStatusTextView.setTextColor(ContextCompat.getColor(this, R.color.network_online));
        }
    }
    
    private void updatePathDisplay() {
        // 根目录显示「服务器」，进去后显示「别名: /路径」，让用户随时知道
        // 自己正处在哪台服务器上（多服务器下这个信息很关键）
        if (currentServer == null) {
            pathTextView.setText(getString(R.string.label_server_root));
        } else {
            pathTextView.setText(currentServer.getDisplayName() + ": " + currentPath);
        }

        // 更新返回按钮状态：根目录时隐藏
        View backButton = findViewById(R.id.backButton);
        backButton.setVisibility(currentServer == null ? View.GONE : View.VISIBLE);

        // 「新建文件夹」菜单项跟着「是否已进入某台服务器」显隐。
        // updatePathDisplay 是所有导航状态的必经之路（进服务器、进/退目录、
        // 退回服务器列表都会走到这里），因此把菜单的失效判定放在这里，
        // 不必在 enterServer / exitToServerRoot 里各写一遍。
        boolean inServer = currentServer != null;
        if (inServer != menuInServerState) {
            menuInServerState = inServer;
            invalidateOptionsMenu();
        }
    }

    /** 按 id 找服务器配置 */
    private ServerProfile findServerById(String serverId) {
        if (serverId == null) return null;
        for (ServerProfile p : ServerStore.list(this)) {
            if (serverId.equals(p.getId())) return p;
        }
        return null;
    }
    
    @Override
    public void onRefresh() {
        // 下拉刷新：用户主动要求最新数据。
        // 不走 loadCurrentPath() 的"清空 + 快照渲染"流程，
        // 否则会把已有列表清掉再填回来，出现明显闪烁。
        // 保持当前列表显示，直接后台拉取。
        if (isOfflineMode) {
            // 离线模式下，尝试重新连接
            isOfflineMode = false;
            updateNetworkStatus();
        }

        if (!NetworkUtils.isNetworkConnected(this)) {
            swipeRefreshLayout.setRefreshing(false);
            toast("网络未连接", Toast.LENGTH_SHORT);
            return;
        }

        boolean hasContent = fileListAdapter.getItemCount() > 0;
        // 【根目录 = 服务器列表】根目录没有远端内容可刷，只是重新读一遍
        // 本地服务器清单（可能刚在管理页加/删/改过）
        if (currentServer == null) {
            showServerRoot();
            toast("已刷新服务器列表", Toast.LENGTH_SHORT);
            return;
        }
        // 刷新也走新的 token：如果用户在刷新过程中切换了目录，
        // 刷新的结果不应覆盖新目录的内容
        final int token = ++loadToken;
        loadFromServer(!hasContent, token, currentPath);
    }
    
    @Override
    public void onItemClick(WebDAVFile file) {
        if (file.isCollection()) {
            // 进入文件夹
            navigateToFolder(file);
        } else if (file.isAudio()) {
            // 离线模式下，未下载的歌曲无法播放 —— 提前给明确提示，
            // 而不是让 MediaPlayer 抛一个含糊的错误
            if (isOfflineMode && !cacheManager.isDownloaded(file.getCacheKey())) {
                toast("离线模式：该歌曲未下载，无法播放\n联网后可播放或先下载",
                        Toast.LENGTH_LONG);
                return;
            }
            // 播放音频文件
            playAudioFile(file);
        } else {
            toast("暂不支持预览此类文件: " + file.getDisplayName(), Toast.LENGTH_SHORT);
        }
    }
    
    @Override
    public void onItemLongClick(WebDAVFile file, View view) {
        // 【服务器即根目录】根目录里的条目是「服务器」而不是文件，
        // 长按应该打开服务器管理菜单（编辑/删除），不能走文件菜单
        // （那个菜单是「下载/删除本地/查看详情」，对服务器毫无意义）。
        if (currentServer == null) {
            showServerItemMenu(file);
            return;
        }
        showFileContextMenu(file, view);
    }
    
    @Override
    public void onDownloadClick(WebDAVFile file) {
        downloadFile(file);
    }
    
    @Override
    public void onDeleteClick(WebDAVFile file) {
        deleteLocalFile(file);
    }
    
    private void navigateToFolder(WebDAVFile folder) {
        // 【服务器即根目录】在根目录点一个「文件夹」，就是进入那台服务器
        if (currentServer == null) {
            ServerProfile target = findServerById(folder.getServerId());
            if (target == null) {
                toast("该服务器已被删除，请先在服务器管理里重新添加");
                loadCurrentPath();
                return;
            }
            enterServer(target);
            return;
        }

        // 保存当前路径到栈，供返回时恢复
        parentScrollStates.add(captureScrollState());
        resetPendingScroll();
        pathStack.add(currentPath);

        // 直接使用解析阶段得到的相对路径（已剥离 baseUrl 前缀并 URL 解码），
        // 避免用 displayName 拼接导致路径重复、中文编码错误等问题。
        String rel = folder.getRelativePath();
        if (rel != null && !rel.isEmpty()) {
            currentPath = "/" + rel;
        } else {
            // 兜底：relativePath 缺失时用 displayName 拼接
            String name = folder.getDisplayName();
            if (name == null) name = "";
            currentPath = currentPath.equals("/") ? "/" + name : currentPath + "/" + name;
        }

        if (rlog != null) {
            rlog.i(TAG, "进入目录: " + folder.getDisplayName()
                    + " | relativePath=" + rel
                    + " | href=" + folder.getHref()
                    + " | isCollection=" + folder.isCollection()
                    + " | → currentPath=" + currentPath
                    + " | stack=" + pathStack);
        }

        // 加载新路径
        loadCurrentPath();
    }
    
    private void navigateUp() {
        if (rlog != null) {
            rlog.i(TAG, "返回上级: 当前服务器=" + (currentServer == null ? "根目录" : currentServer.getDisplayName())
                    + " 当前路径=" + currentPath + " stack=" + pathStack);
        }

        // 【服务器即根目录】已在服务器根目录时，返回上级 = 回到服务器列表
        if (currentServer != null && pathStack.isEmpty()) {
            exitToServerRoot();
            return;
        }

        if (pathStack.isEmpty()) {
            if (!currentPath.equals("/")) {
                // 回到根目录
                currentPath = "/";
                loadCurrentPath();
            }
        } else {
            // 从栈中取出上一个路径
            currentPath = pathStack.remove(pathStack.size() - 1);
            restoreParentScroll();
            if (rlog != null) rlog.i(TAG, "返回后 currentPath=" + currentPath);
            loadCurrentPath();
        }
    }
    
    private void playAudioFile(WebDAVFile file) {
        // 获取当前文件夹的所有音频文件
        List<WebDAVFile> audioFiles = new ArrayList<>();
        List<WebDAVFile> allFiles = fileListAdapter.getFiles();
        
        for (WebDAVFile f : allFiles) {
            if (f.isAudio()) {
                audioFiles.add(f);
            }
        }
        
        // 设置播放列表
        int startIndex = -1;
        for (int i = 0; i < audioFiles.size(); i++) {
            if (audioFiles.get(i).getHref().equals(file.getHref())) {
                startIndex = i;
                break;
            }
        }
        
        if (startIndex != -1) {
            musicPlayer.setPlaylist(audioFiles, startIndex);
            musicPlayer.playFile(file);

            // 开始播放即启动前台服务：进入前台后进程优先级提升，
            // 锁屏/切后台不会被系统回收，从而保证播放连续、
            // Activity 也不会被销毁（避免"切回前台回到首页"）。
            MusicService.start(this);

            // 显示播放器
            miniPlayerLayout.setVisibility(View.VISIBLE);
        }
    }
    
    private DirectoryDownloadTask downloadTask;
    private DownloadTaskDialog downloadDialog;

    private void downloadFile(WebDAVFile file) {
        startDownloads(java.util.Collections.singletonList(file));
    }

    private void downloadCurrentDirectory() {
        if (downloadTask != null && !downloadTask.finished) {
            showDownloadTask();
            return;
        }
        if (currentServer == null) { toast("请先进入服务器目录"); return; }
        startDownloads(new ArrayList<>(fileListAdapter.getFiles()));
    }

    private void startDownloads(List<WebDAVFile> files) {
        if (downloadTask != null && !downloadTask.finished) {
            showDownloadTask();
            return;
        }
        if (!NetworkUtils.isNetworkConnected(this)) { toast("网络不可用，无法下载"); return; }
        CachedTrackDownloader backend = new CachedTrackDownloader(getApplicationContext());
        downloadTask = new DirectoryDownloadTask(files, backend);
        backend.progress = downloadTask::progress;
        downloadTask.listener = new Runnable() {
            int previousDone = -1;
            String previousCurrent;
            public void run() {
                if (downloadDialog != null) downloadDialog.render();
                int done = downloadTask.succeeded + downloadTask.skipped + downloadTask.failed;
                String current = downloadTask.current == null ? null : downloadTask.current.getCacheKey();
                if (previousDone == done && java.util.Objects.equals(previousCurrent, current)) return;
                previousDone = done; previousCurrent = current;
                // Never inject the old directory's snapshot or touch playback; no per-percent row animation.
                updateFileDownloadStates(fileListAdapter.getFiles());
                fileListAdapter.notifyDataSetChanged();
            }
        };
        showDownloadTask();
        downloadTask.start();
    }

    private void showDownloadTask() {
        if (downloadDialog != null) downloadDialog.dialog.dismiss();
        downloadDialog = new DownloadTaskDialog(this, downloadTask);
        downloadDialog.show();
    }

    
    private void deleteLocalFile(WebDAVFile file) {
        new AlertDialog.Builder(this)
                .setTitle("删除本地文件")
                .setMessage("确定要删除本地文件吗？")
                .setPositiveButton("删除", (dialog, which) -> {
                    cacheManager.removeDownloadedFile(file.getCacheKey());
                    file.setDownloadState(WebDAVFile.DownloadState.NOT_DOWNLOADED);
                    file.setLocalPath(null);
                    fileListAdapter.updateFile(file);
                    
                    toast("已删除本地文件: " + file.getDisplayName(), Toast.LENGTH_SHORT);
                })
                .setNegativeButton("取消", null)
                .show();
    }
    
    private boolean directoryDeletionBlocked() {
        return (downloadTask != null && !downloadTask.finished) || CachedTrackDownloader.hasActiveDownloads();
    }

    private void deleteCurrentDirectoryDownloads() {
        if (currentServer == null) { toast("请先进入服务器目录"); return; }
        if (directoryDeletionBlocked()) { toast("仍有下载任务，请等待当前下载完成后再删除"); return; }
        final String directory = currentPath;
        final List<String> keys = cacheManager.downloadedKeysInDirectory(currentServer.getId(), directory);
        if (keys.isEmpty()) { toast("当前目录没有已下载歌曲"); return; }
        showLocalDeletionDialog("删除当前目录已下载歌曲（仅本地）",
                "目录：" + directory + "\n共 " + keys.size() + " 首本地记录。仅删除本层，不含子目录；不会删除远端文件。"
                        + "\n播放中、暂停中及预加载歌曲将跳过；缺失文件仅清理本地记录。", "删除本地下载", () -> {
                    if (directoryDeletionBlocked()) { toast("仍有下载任务，本次未删除任何歌曲"); return; }
                    DirectoryDeletion.Result result = CachedTrackDownloader.deleteIfIdle(keys,
                            musicPlayer.localDeletionProtectedKeys(), cacheManager);
                    if (result == null) { toast("仍有下载任务，本次未删除任何歌曲"); return; }
                    updateFileDownloadStates(fileListAdapter.getFiles());
                    fileListAdapter.notifyDataSetChanged();
                    showLocalDeletionDialog("本地下载清理结果", result.summary(), "知道了", null, false);
                }, true);
    }

    private void showLocalDeletionDialog(String title, String message, String action, Runnable confirmed, boolean cancellable) {
        android.widget.LinearLayout content = new android.widget.LinearLayout(this);
        content.setOrientation(android.widget.LinearLayout.VERTICAL);
        int gap = Math.round(8 * getResources().getDisplayMetrics().density);
        content.setPadding(gap * 3, gap * 2, gap * 3, gap * 2);
        android.widget.TextView text = new android.widget.TextView(this);
        text.setText(message); content.addView(text);
        android.widget.LinearLayout buttons = new android.widget.LinearLayout(this);
        android.widget.LinearLayout.LayoutParams row = new android.widget.LinearLayout.LayoutParams(-1, -2);
        row.topMargin = gap; content.addView(buttons, row);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(title).setView(content).create();
        if (cancellable) {
            android.widget.Button cancel = new android.widget.Button(this);
            cancel.setId(android.R.id.button2); cancel.setText("取消");
            android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(0, -2, 1);
            lp.setMarginEnd(gap); buttons.addView(cancel, lp);
            cancel.setOnClickListener(v -> dialog.dismiss());
        }
        android.widget.Button accept = new android.widget.Button(this);
        accept.setId(android.R.id.button1); accept.setText(action);
        buttons.addView(accept, new android.widget.LinearLayout.LayoutParams(0, -2, 1));
        accept.setOnClickListener(v -> { dialog.dismiss(); if (confirmed != null) confirmed.run(); });
        dialog.show();
    }

    // ---- 左滑删除（远端） ----

    /**
     * 挂上「左滑删除」手势。
     *
     * 为什么用左滑而不是给每个条目再加一个删除按钮：条目行已经承载了
     * 下载状态与进度条，再塞按钮会让误触变多；删除是破坏性操作，
     * 用「滑出屏幕 + 二次确认」两道门槛更稳妥。
     *
     * 删除作用于【远端】：目标服务器取自条目自带的 serverId，
     * 而不是「当前浏览的是哪台」—— 与「服务器即根目录」一致。
     */
    private void attachSwipeToDelete() {
        final float density = getResources().getDisplayMetrics().density;
        final float labelPadding = 16 * density;

        // 画笔只建一次：onChildDraw 每帧都会被调用，逐帧 new Paint 是浪费
        final Paint backPaint = new Paint();
        backPaint.setColor(ContextCompat.getColor(this, R.color.destructive_background));
        final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setColor(android.graphics.Color.WHITE);
        textPaint.setTextSize(16 * density);
        textPaint.setTextAlign(Paint.Align.RIGHT);

        ItemTouchHelper.SimpleCallback callback = new ItemTouchHelper.SimpleCallback(
                0, ItemTouchHelper.LEFT) {
            @Override
            public int getMovementFlags(@NonNull RecyclerView recyclerView,
                                        @NonNull RecyclerView.ViewHolder viewHolder) {
                // 根目录里的条目是「服务器」而不是文件：不给滑动，
                // 免得一滑就把服务器配置删了（那是服务器管理页的职责）
                if (currentServer == null) return 0;
                return super.getMovementFlags(recyclerView, viewHolder);
            }

            @Override
            public boolean onMove(@NonNull RecyclerView recyclerView,
                                  @NonNull RecyclerView.ViewHolder viewHolder,
                                  @NonNull RecyclerView.ViewHolder target) {
                return false;   // 只支持左滑，不支持拖动排序
            }

            @Override
            public void onSwiped(@NonNull RecyclerView.ViewHolder viewHolder, int direction) {
                int position = viewHolder.getBindingAdapterPosition();
                List<WebDAVFile> files = fileListAdapter.getFiles();
                if (position == RecyclerView.NO_POSITION || position >= files.size()) {
                    // 位置已失效（列表刚被刷新过）：把滑走的行放回去
                    fileListAdapter.notifyDataSetChanged();
                    return;
                }
                confirmDeleteRemote(files.get(position), position);
            }

            /** 滑动时在条目背后画红底 + 「删除」，给用户明确预期 */
            @Override
            public void onChildDraw(@NonNull Canvas c, @NonNull RecyclerView recyclerView,
                                    @NonNull RecyclerView.ViewHolder viewHolder,
                                    float dX, float dY, int actionState, boolean isCurrentlyActive) {
                View item = viewHolder.itemView;
                if (actionState == ItemTouchHelper.ACTION_STATE_SWIPE && dX < 0) {
                    c.drawRect(item.getLeft() + dX, item.getTop(),
                            item.getRight(), item.getBottom(), backPaint);

                    Paint.FontMetrics fm = textPaint.getFontMetrics();
                    float centerY = (item.getTop() + item.getBottom()) / 2f;
                    // 垂直居中用 ascent/descent 的中点，用 top/bottom 会偏上
                    float baseline = centerY - (fm.ascent + fm.descent) / 2f;
                    c.drawText("删除", item.getRight() - labelPadding, baseline, textPaint);
                }
                super.onChildDraw(c, recyclerView, viewHolder, dX, dY, actionState, isCurrentlyActive);
            }
        };
        new ItemTouchHelper(callback).attachToRecyclerView(recyclerView);
    }

    /**
     * 左滑后的二次确认。
     *
     * 取消时一定要 notifyItemChanged 把滑走的行放回原位 ——
     * 条目在数据层从未被移除，只有视图被滑到了屏幕外，
     * 不刷新就会在列表里留下一个空位。
     */
    private void confirmDeleteRemote(final WebDAVFile file, final int position) {
        if (isOfflineMode || !NetworkUtils.isNetworkConnected(this)) {
            toast("网络不可用，无法删除", Toast.LENGTH_SHORT);
            fileListAdapter.notifyItemChanged(position);
            return;
        }

        final boolean isDir = file.isCollection();
        StringBuilder message = new StringBuilder();
        message.append("确定要删除")
                .append(isDir ? "文件夹" : "文件")
                .append("「").append(file.getDisplayName()).append("」吗？\n\n");
        if (isDir) {
            message.append("文件夹里的所有内容会一并删除。\n");
        }
        message.append("此操作直接作用于服务器，不可恢复。");

        new AlertDialog.Builder(this)
                .setTitle(isDir ? "删除文件夹" : "删除文件")
                .setMessage(message.toString())
                .setPositiveButton("删除", (dialog, which) -> performRemoteDelete(file, position))
                .setNegativeButton("取消", (dialog, which) -> fileListAdapter.notifyItemChanged(position))
                .setOnCancelListener(dialog -> fileListAdapter.notifyItemChanged(position))
                .show();
    }

    /**
     * 发起远端删除（WebDAV DELETE）。
     *
     * 发起时的服务器与所在目录先捕获成 final：删除是异步的，期间用户
     * 完全可能已经切到别的目录甚至别的服务器，缓存失效与列表增删必须
     * 按「当初那一份」来做，否则会动到新目录的数据。
     */
    private void performRemoteDelete(final WebDAVFile file, final int position) {
        final ServerProfile serverAtRequest = findServerById(file.getServerId());
        final String pathAtRequest = file.getRelativePath();
        final String dirAtRequest = currentPath;

        // 条目缺少归属/路径信息时宁可不动：删除请求必须发往确定的服务器与路径，
        // 猜一个（例如退回「第一台服务器」）可能删掉完全无关的文件。
        if (serverAtRequest == null) {
            toast("无法确定该条目属于哪台服务器，请刷新后重试", Toast.LENGTH_SHORT);
            fileListAdapter.notifyItemChanged(position);
            return;
        }
        if (pathAtRequest == null || pathAtRequest.trim().isEmpty()) {
            toast("该条目缺少路径信息，无法删除", Toast.LENGTH_SHORT);
            fileListAdapter.notifyItemChanged(position);
            return;
        }

        if (rlog != null) {
            rlog.i(TAG, "删除远端: " + file.getDisplayName()
                    + " | server=" + serverAtRequest.getDisplayName()
                    + " | path=" + pathAtRequest);
        }
        showLoading("正在删除...");

        clientFor(serverAtRequest).deleteRemote(pathAtRequest, file.isCollection(),
                new WebDAVClient.WebDAVCallback<Integer>() {
            @Override
            public void onSuccess(Integer code) {
                mainHandler.post(() -> {
                    dismissLoading();
                    onRemoteDeleted(file, serverAtRequest, dirAtRequest, code);
                });
            }

            @Override
            public void onError(Exception e) {
                if (rlog != null) {
                    rlog.w(TAG, "删除失败: " + pathAtRequest + " | "
                            + (e == null ? "null" : e.getMessage()));
                }

                mainHandler.post(() -> {
                    dismissLoading();
                    // 删除失败：把条目放回列表，并把服务端的真实原因告诉用户
                    fileListAdapter.notifyItemChanged(position);
                    toast(deleteFailureMessage(e), Toast.LENGTH_LONG);
                });
            }
        });
    }

    /**
     * 把删除失败的原因翻译成人话。
     *
     * 401 / 403 / 429 在自建服务端上是三种完全不同的病因：凭据错、
     * 删除权限没开、以及限流或登录锁 —— 只丢一句 "HTTP 4xx"
     * 用户没法排障（这三条在 AGENTS.md 的排障表里都记着）。
     */
    private String deleteFailureMessage(Exception e) {
        String msg = (e == null || e.getMessage() == null) ? "未知错误" : e.getMessage();
        if (isRateLimitError(e)) return "服务器繁忙（429），请稍后再试";
        if (msg.contains("401")) return "认证失败（401）：请检查服务器的用户名/密码";
        if (msg.contains("403")) return "无权限（403）：服务端需要 WebDAV 删除/管理权限";
        if (msg.contains("404")) return "服务器上已不存在该条目，可下拉刷新列表";
        if (msg.contains("423")) return "条目被占用或锁定（423），请稍后重试";
        if (msg.contains("409")) return "服务端拒绝删除（409）：可能存在冲突";
        return "删除失败: " + msg;
    }

    /** 远端删除成功后的收尾：失效缓存、清理本地副本、更新列表 */
    private void onRemoteDeleted(WebDAVFile file, ServerProfile server,
                                 String dirAtRequest, int httpCode) {
        if (rlog != null) {
            rlog.i(TAG, "删除成功: " + file.getDisplayName()
                    + " | HTTP " + httpCode + " | dir=" + dirAtRequest);
        }

        // 1) 目录缓存必须失效，否则 5 分钟内再进这个目录，命中的还是
        //    「删除之前」的那份数据，已删条目会重新出现。
        //    内存缓存与磁盘快照同键（服务器 id + 目录路径），两个都要清。
        String cacheKey = cacheKeyOf(server, dirAtRequest);
        invalidateDirCache(cacheKey);
        cacheManager.deleteSnapshot(cacheKey);

        // 2) 本地已下载的副本一起清掉：远端都没了，留着副本只会让
        //    离线列表里出现一个永远播不了、也删不掉的条目
        try {
            cacheManager.removeDownloadedFile(file.getCacheKey());
        } catch (Exception e) {
            Log.w(TAG, "清理本地副本失败: " + e.getMessage());
        }

        // 3) 只有用户仍停留在「发起删除时所在的服务器与目录」，才动这个列表；
        //    已经切走的话交给下一次加载去刷新，避免动到新目录的数据。
        //    移除按条目身份（cacheKey）而不是下标 —— 期间可能刚好完成过一次
        //    静默刷新，列表顺序已经变了，按下标会误删别的条目。
        boolean sameServer = currentServer != null
                && currentServer.getId() != null
                && currentServer.getId().equals(server.getId());
        if (sameServer && dirAtRequest != null && dirAtRequest.equals(currentPath)) {
            fileListAdapter.removeFile(file);
        }

        toast("已删除: " + file.getDisplayName(), Toast.LENGTH_SHORT);
    }

    // ---- 新建文件夹（远端 MKCOL） ----

    /**
     * 「新建文件夹」入口（右上角菜单项，仅在已进入某台服务器时可见）。
     *
     * 前置条件先查清楚：这条路径会真的在服务器上建目录（MKCOL），
     * 离线、凭据不全时发出去只是白跑一趟，不如直接告诉用户原因。
     * 目标目录固定是【当前所在目录】，所以对话框里把完整位置显示出来，
     * 避免用户在子目录里误以为会建到服务器根目录。
     */
    private void showNewFolderDialog() {
        if (currentServer == null) {
            toast("请先进入某个服务器再新建文件夹", Toast.LENGTH_SHORT);
            return;
        }
        if (isOfflineMode || !NetworkUtils.isNetworkConnected(this)) {
            toast("离线模式下无法新建文件夹，请先连接网络", Toast.LENGTH_SHORT);
            return;
        }
        if (!currentServer.isComplete()) {
            toast("当前服务器配置不完整，请先在服务器管理里补全", Toast.LENGTH_SHORT);
            return;
        }

        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setHint(getString(R.string.hint_folder_name));
        input.setSingleLine(true);
        input.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        int pad = (int) (getResources().getDisplayMetrics().density * 20);
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setPadding(pad, pad / 2, pad, 0);
        wrapper.addView(input);

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.title_new_folder)
                .setMessage("将建在 " + currentServer.getDisplayName() + ": " + currentPath)
                .setView(wrapper)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("新建", null)
                .create();
        dialog.show();

        // 校验不过就保持对话框打开，让用户直接改名字，而不是重敲一遍
        // （与服务器编辑对话框同一个套路）
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String name = input.getText().toString().trim();
            String error = validateFolderName(name);
            if (error != null) {
                toast(error, Toast.LENGTH_SHORT);
                return;
            }
            // 本地已知列表里已有同名条目：直接提示，省一次注定被拒的 MKCOL
            if (folderNameExists(name)) {
                toast(getString(R.string.msg_folder_exists, name), Toast.LENGTH_SHORT);
                return;
            }
            dialog.dismiss();
            createRemoteFolder(name);
        });

        input.requestFocus();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        }
    }

    /**
     * 校验文件夹名。
     *
     * 只挡「不挡就一定是错的」那几类：不同云盘对非法字符的规则并不一致，
     * 客户端自造一套规则只会把合法名字一起挡掉，剩下的交给服务端裁决。
     * 唯独路径分隔符必须在这里挡住 —— 名字里的 "/" 会被当成多级路径，
     * 实际变成"创建子目录"，与界面上承诺的"在当前目录新建一个文件夹"不符。
     *
     * @return 错误提示；名字合法时返回 null
     */
    private String validateFolderName(String name) {
        if (name == null || name.isEmpty()) {
            return getString(R.string.error_folder_name_required);
        }
        if (name.contains("/") || name.contains("\\")) {
            return getString(R.string.error_folder_name_separator);
        }
        if (".".equals(name) || "..".equals(name)) {
            return getString(R.string.error_folder_name_invalid);
        }
        if (name.length() > 100) {
            return getString(R.string.error_folder_name_too_long);
        }
        return null;
    }

    /** 当前列表里是否已有同名条目（不再发请求，纯本地判断） */
    private boolean folderNameExists(String name) {
        List<WebDAVFile> files = (fileListAdapter == null) ? null : fileListAdapter.getFiles();
        if (files == null) return false;
        for (WebDAVFile f : files) {
            if (f == null || f.getDisplayName() == null) continue;
            if (f.getDisplayName().equals(name)) return true;
        }
        return false;
    }

    /**
     * 发起远端新建（WebDAV MKCOL）。
     *
     * 与删除同一套原则：发起时的服务器与目录先捕获成 final。创建是异步的，
     * 期间用户完全可能已经切到别的目录甚至别的服务器 —— 缓存失效与列表刷新
     * 必须按「当初那一份」来做，否则会动到新目录的数据。
     */
    private void createRemoteFolder(final String folderName) {
        final ServerProfile serverAtRequest = currentServer;
        final String dirAtRequest = currentPath;
        final String remotePath = joinPath(dirAtRequest, folderName);

        if (rlog != null) {
            rlog.i(TAG, "新建文件夹: " + folderName
                    + " | server=" + (serverAtRequest == null ? "null" : serverAtRequest.getDisplayName())
                    + " | path=" + remotePath);
        }
        showLoading("正在新建文件夹...");

        clientFor(serverAtRequest).createFolder(remotePath,
                new WebDAVClient.WebDAVCallback<Integer>() {
            @Override
            public void onSuccess(Integer code) {
                mainHandler.post(() -> {
                    dismissLoading();
                    onRemoteFolderCreated(folderName, serverAtRequest, dirAtRequest, code);
                });
            }

            @Override
            public void onError(Exception e) {
                if (rlog != null) {
                    rlog.w(TAG, "新建文件夹失败: " + remotePath + " | "
                            + (e == null ? "null" : e.getMessage()));
                }
                mainHandler.post(() -> {
                    dismissLoading();
                    toast(createFolderFailureMessage(e), Toast.LENGTH_LONG);
                });
            }
        });
    }

    /**
     * 新建成功后的收尾。
     *
     * 目录缓存（内存 + 磁盘快照）必须失效，否则 5 分钟内再进这个目录，
     * 命中的是「新建之前」的那份数据，刚建好的文件夹反而不见了 ——
     * 与删除后必须失效是同一个原因。
     */
    private void onRemoteFolderCreated(String folderName, ServerProfile server,
                                       String dirAtRequest, int httpCode) {
        if (rlog != null) {
            rlog.i(TAG, "新建文件夹成功: " + folderName
                    + " | HTTP " + httpCode + " | dir=" + dirAtRequest);
        }

        String cacheKey = cacheKeyOf(server, dirAtRequest);
        invalidateDirCache(cacheKey);
        cacheManager.deleteSnapshot(cacheKey);

        // 只有用户仍停在同一台服务器的同一目录才立刻重载；
        // 已经切走的话交给下一次进入该目录时加载，避免把别的目录刷成当前目录
        boolean sameServer = currentServer != null
                && server != null
                && currentServer.getId() != null
                && currentServer.getId().equals(server.getId());
        if (sameServer && dirAtRequest != null && dirAtRequest.equals(currentPath)) {
            loadCurrentPath();
        }

        toast(getString(R.string.msg_folder_created, folderName), Toast.LENGTH_SHORT);
    }

    /**
     * 把新建失败的原因翻译成人话。
     *
     * 401 / 403 / 429 与删除是同一组病因；405 / 409 / 415 则是 MKCOL 特有的：
     * 目标已存在（或服务端不支持该方法）、父目录不存在、请求体不被接受 ——
     * 只丢一句 "HTTP 4xx" 用户没法排障。
     */
    private String createFolderFailureMessage(Exception e) {
        String msg = (e == null || e.getMessage() == null) ? "未知错误" : e.getMessage();
        if (isRateLimitError(e)) return "服务器繁忙（429），请稍后再试";
        if (msg.contains("401")) return "认证失败（401）：请检查服务器的用户名/密码";
        if (msg.contains("403")) return "无权限（403）：服务端需要 WebDAV 写入/管理权限";
        if (msg.contains("405")) return "服务端拒绝创建（405）：同名条目已存在，或该服务端不支持新建文件夹";
        if (msg.contains("409")) return "服务端拒绝创建（409）：上级目录不存在";
        if (msg.contains("415")) return "服务端拒绝创建（415）：不接受 MKCOL 请求体";
        if (msg.contains("507")) return "空间不足（507）：云盘已满";
        return "新建文件夹失败: " + msg;
    }

    private void showFileContextMenu(WebDAVFile file, View view) {
        new AlertDialog.Builder(this)
                .setTitle(file.getDisplayName())
                .setItems(new String[]{"详细信息", "重命名", "分享", "取消"}, (dialog, which) -> {
                    switch (which) {
                        case 0: // 详细信息
                            showFileDetails(file);
                            break;
                        case 1: // 重命名
                            showRenameDialog(file);
                            break;
                        case 2: // 分享
                            shareFile(file);
                            break;
                    }
                })
                .show();
    }
    
    private void showFileDetails(WebDAVFile file) {
        String details = "文件名: " + file.getDisplayName() + "\n"
                + "大小: " + FileUtils.formatFileSize(file.getContentLength()) + "\n"
                + "类型: " + (file.isCollection() ? "文件夹" : file.getContentType()) + "\n"
                + "下载状态: " + file.getDownloadState() + "\n"
                + "路径: " + file.getHref();
        
        new AlertDialog.Builder(this)
                .setTitle("文件详细信息")
                .setMessage(details)
                .setPositiveButton("确定", null)
                .show();
    }
    
    private void showRenameDialog(WebDAVFile file) {
        toast("重命名功能待实现", Toast.LENGTH_SHORT);
    }
    
    private void shareFile(WebDAVFile file) {
        if(!cacheManager.isDownloaded(file.getCacheKey())){toast("本地文件不可用，请检查存储与授权",Toast.LENGTH_LONG);return;}
        Uri uri=cacheManager.getLocalUri(file.getCacheKey());
        if("file".equals(uri.getScheme()))uri=androidx.core.content.FileProvider.getUriForFile(this,getPackageName()+".fileprovider",new File(uri.getPath()));
        Intent share=new Intent(Intent.ACTION_SEND).setType(file.getContentType());
        share.putExtra(Intent.EXTRA_STREAM,uri);share.setClipData(android.content.ClipData.newRawUri("audio",uri));
        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try{startActivity(Intent.createChooser(share,"分享文件"));}catch(Exception e){toast("分享失败："+e.getMessage(),Toast.LENGTH_LONG);}
    }

    /**
     * 上传入口：弹出选择菜单，然后拉起系统文件选择器。
     *
     * 之所以要有这个菜单，是因为 SAF 选择器没法限制"只选音频"，
     * 而用户从微信/QQ 收到的音乐常常落在 Download 目录里。
     */
    private void showUploadDialog() {
        if (isOfflineMode) {
            toast("离线模式下无法上传，请先连接网络", Toast.LENGTH_SHORT);
            return;
        }
        if (currentServer == null) {
            toast("请先进入某个服务器再上传", Toast.LENGTH_SHORT);
            return;
        }
        if (!currentServer.isComplete()) {
            toast("当前服务器配置不完整，请先在服务器管理里补全", Toast.LENGTH_SHORT);
            return;
        }

        new AlertDialog.Builder(this)
                .setTitle("上传到 " + currentPath)
                .setItems(new CharSequence[]{
                        "选择文件（可多选）",
                        "选择音频文件",
                }, (d, which) -> {
                    // OpenMultipleDocuments 的 mimeTypes 决定过滤条件
                    if (which == 0) {
                        uploadPicker.launch(new String[]{"*/*"});
                    } else {
                        uploadPicker.launch(new String[]{"audio/*"});
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 开始批量上传（串行，一次一个，避免云盘限流） */
    private void startUpload(List<Uri> uris) {
        uploadQueue.clear();
        uploadQueue.addAll(uris);
        uploadTotal = uris.size();
        uploadDone = 0;

        showUploadProgressDialog();
        uploadNext();
    }

    /** 取队列中的下一个上传；队列空则收尾 */
    private void uploadNext() {
        Uri uri = uploadQueue.poll();
        if (uri == null) {
            finishUpload();
            return;
        }

        String displayName = queryDisplayName(uri);
        updateUploadProgress(uploadDone, uploadTotal, displayName);

        executorService.execute(() -> {
            File tmp = null;
            try {
                // 1) 把 content:// 拷到应用私有缓存，OkHttp 需要一个真实文件
                tmp = copyUriToCache(uri, displayName);
                if (tmp == null || !tmp.exists() || tmp.length() == 0) {
                    throw new java.io.IOException("读取所选文件失败");
                }

                // 2) 目标远端路径（当前目录 + 文件名）
                String remotePath = joinPath(currentPath, displayName);

                // 3) 上传（回调已在主线程）
                final File toUpload = tmp;
                final java.util.concurrent.CountDownLatch latch =
                        new java.util.concurrent.CountDownLatch(1);
                final Exception[] err = new Exception[1];

                // 【多服务器】上传发往当前浏览的服务器
                final WebDAVClient upClient = clientFor(currentServer);
                upClient.upload(toUpload, remotePath,
                        new WebDAVClient.ProgressCallback() {
                            @Override
                            public void onProgress(int progress) {
                                updateUploadPercent(progress, displayName);
                            }

                            @Override
                            public void onSuccess(Object result) {
                                err[0] = null;
                                latch.countDown();
                            }

                            @Override
                            public void onError(Exception e) {
                                err[0] = e;
                                latch.countDown();
                            }
                        });

                // 等本次上传结束再处理下一个（串行，避免占用过多云盘配额）
                latch.await(10, java.util.concurrent.TimeUnit.MINUTES);

                if (err[0] != null) {
                    throw err[0];
                }

                mainHandler.post(() -> {
                    uploadDone++;
                    updateUploadProgress(uploadDone, uploadTotal, displayName);
                });

            } catch (Exception e) {
                Log.e(TAG, "上传失败: " + displayName, e);
                final String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                mainHandler.post(() -> toast("上传失败: " + displayName + "\n" + msg,
                        Toast.LENGTH_LONG));
            } finally {
                if (tmp != null) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
                mainHandler.post(this::uploadNext);
            }
        });
    }

    private void finishUpload() {
        dismissUploadProgressDialog();
        toast("上传完成（" + uploadDone + "/" + uploadTotal + "）",
                Toast.LENGTH_SHORT);
        // 新文件已写入，当前目录的内存缓存必须失效，否则会继续显示旧列表
        invalidateDirCache(currentPath);
        // 刷新列表，让新文件立刻出现
        loadCurrentPath();
    }

    // ---- 上传进度对话框 ----

    private void showUploadProgressDialog() {
        View v = getLayoutInflater().inflate(R.layout.dialog_upload_progress, null);
        uploadProgressText = v.findViewById(R.id.uploadProgressText);
        uploadProgressBar = v.findViewById(R.id.uploadProgressBar);

        uploadDialog = new AlertDialog.Builder(this)
                .setTitle("正在上传")
                .setView(v)
                .setCancelable(false)
                .setNegativeButton("取消", (d, w) -> {
                    uploadQueue.clear();
                    dismissUploadProgressDialog();
                    toast("已取消剩余上传", Toast.LENGTH_SHORT);
                })
                .create();
        uploadDialog.show();
    }

    private void updateUploadProgress(int done, int total, String currentName) {
        if (uploadProgressText == null) return;
        uploadProgressText.setText(String.format(
                java.util.Locale.getDefault(),
                "%d / %d\n%s", done + 1, total, currentName));
        if (uploadProgressBar != null) {
            uploadProgressBar.setMax(total);
            uploadProgressBar.setProgress(done);
        }
    }

    private void updateUploadPercent(int percent, String name) {
        if (uploadProgressText == null) return;
        uploadProgressText.setText(String.format(
                java.util.Locale.getDefault(),
                "%d / %d  (%d%%)\n%s",
                uploadDone + 1, uploadTotal, percent, name));
    }

    private void dismissUploadProgressDialog() {
        if (uploadDialog != null && uploadDialog.isShowing()) {
            uploadDialog.dismiss();
        }
        uploadDialog = null;
        uploadProgressText = null;
        uploadProgressBar = null;
    }

    // ---- SAF 辅助 ----

    /** 从 content:// URI 取显示名（含扩展名）；失败时回退为时间戳 */
    private String queryDisplayName(Uri uri) {
        String name = null;
        try (android.database.Cursor c = getContentResolver().query(
                uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    name = c.getString(idx);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "查询文件名失败: " + e.getMessage());
        }
        if (name == null || name.trim().isEmpty()) {
            name = "upload_" + System.currentTimeMillis();
        }
        // 去掉路径分隔符，避免构造出越界的远端路径
        return name.replace("/", "_").replace("\\", "_").trim();
    }

    /** 把 content:// 内容复制到应用私有缓存目录，返回临时文件 */
    private File copyUriToCache(Uri uri, String displayName) {
        File dir = new File(getCacheDir(), "upload");
        if (!dir.exists() && !dir.mkdirs()) {
            return null;
        }
        File out = new File(dir, displayName);
        try (java.io.InputStream in = getContentResolver().openInputStream(uri);
             java.io.OutputStream os = new java.io.FileOutputStream(out)) {
            if (in == null) return null;
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                os.write(buf, 0, n);
            }
            return out;
        } catch (Exception e) {
            Log.e(TAG, "复制所选文件失败: " + e.getMessage(), e);
            return null;
        }
    }

    /** 拼接远端路径，保证单个分隔符且规范化 */
    private String joinPath(String dir, String name) {
        String d = dir == null || dir.isEmpty() ? "/" : dir;
        if (!d.startsWith("/")) d = "/" + d;
        if (!d.endsWith("/")) d = d + "/";
        return d + name;
    }
    
    private void togglePlayPause() {
        // 委托给 MusicPlayer：它内部会判断缓冲状态，
        // 缓冲期间忽略点击，避免 MediaPlayer 抛 IllegalStateException（what=-38）
        musicPlayer.togglePlayPause();
    }
    
    private void playPrevious() {
        musicPlayer.playPrevious();
    }
    
    private void playNext() {
        musicPlayer.playNext();
    }

    /** 播放模式的界面文案（与图标一一对应） */
    private String playModeLabel(int mode) {
        switch (mode) {
            case MusicPlayer.MODE_SEQUENTIAL: return getString(R.string.play_mode_sequential);
            case MusicPlayer.MODE_SINGLE_LOOP: return getString(R.string.play_mode_single_loop);
            case MusicPlayer.MODE_SHUFFLE: return getString(R.string.play_mode_shuffle);
            case MusicPlayer.MODE_LIST_LOOP:
            default: return getString(R.string.play_mode_list_loop);
        }
    }

    /**
     * 按当前模式刷新播放模式按钮。
     *
     * 图标随模式变化；同时把模式名写进 contentDescription ——
     * 四个图标形状相近，读屏用户（以及长按查看提示的场景）需要文字。
     */
    private void refreshPlayModeButton(int mode) {
        if (playModeButton == null) return;
        int icon;
        switch (mode) {
            case MusicPlayer.MODE_SEQUENTIAL: icon = R.drawable.ic_sequential; break;
            case MusicPlayer.MODE_SINGLE_LOOP: icon = R.drawable.ic_repeat_one; break;
            case MusicPlayer.MODE_SHUFFLE: icon = R.drawable.ic_shuffle; break;
            case MusicPlayer.MODE_LIST_LOOP:
            default: icon = R.drawable.ic_repeat; break;
        }
        playModeButton.setImageResource(icon);
        playModeButton.setContentDescription(
                getString(R.string.btn_play_mode) + "：" + playModeLabel(mode));
    }
    
    private void updatePlayerUI() {
        WebDAVFile currentTrack = musicPlayer.getCurrentTrack();
        
        if (currentTrack != null) {
            playerTitleTextView.setText(currentTrack.getDisplayName());
            int dur = musicPlayer.getDuration();
            int cur = musicPlayer.getCurrentPosition();
            playerProgressBar.setMax(dur);
            if (!isSeeking) {
                playerProgressBar.setProgress(cur);
            }
            updateTimeTexts(cur, dur);
            
            if (musicPlayer.isPlaying()) {
                playPauseButton.setImageResource(R.drawable.ic_pause);
            } else {
                playPauseButton.setImageResource(R.drawable.ic_play);
            }
            
            // 更新播放列表按钮状态
            previousButton.setEnabled(musicPlayer.getPlaylist().size() > 1);
            nextButton.setEnabled(musicPlayer.getPlaylist().size() > 1);

            // 播放模式按钮：始终可用（列表只有一首时，单曲循环仍然有意义），
            // 图标按 MusicPlayer 里持久化的模式显示
            playModeButton.setEnabled(true);
            refreshPlayModeButton(musicPlayer.getPlayMode());
            
            // 显示播放器
            miniPlayerLayout.setVisibility(View.VISIBLE);
        } else {
            // 隐藏播放器
            miniPlayerLayout.setVisibility(View.GONE);
        }
    }
    
    // MusicPlayer.OnPlaybackListener 实现
    @Override
    public void onTrackChanged(WebDAVFile track) {
        mainHandler.post(() -> {
            // track 可能为 null —— 切换服务器时 clearForServerSwitch() 会发一次
            // 「当前曲目为空」的通知，用来把迷你播放器/标题清干净。
            if (track == null) {
                if (playerTitleTextView != null) {
                    playerTitleTextView.setText("");
                }
                if (fileListAdapter != null) {
                    fileListAdapter.setPlayingHref(null);
                }
                return;
            }
            playerTitleTextView.setText(track.getDisplayName());
            // 高亮列表中正在播放的条目
            if (fileListAdapter != null) {
                fileListAdapter.setPlayingHref(track.getHref());
            }
        });
    }
    
    @Override
    public void onPlayStateChanged(boolean isPlaying) {
        mainHandler.post(() -> {
            if (isPlaying) {
                playPauseButton.setImageResource(R.drawable.ic_pause);
            } else {
                playPauseButton.setImageResource(R.drawable.ic_play);
            }
        });
    }
    
    @Override
    public void onPlayModeChanged(int mode) {
        mainHandler.post(() -> refreshPlayModeButton(mode));
    }

    @Override
    public void onProgress(int position, int duration) {
        mainHandler.post(() -> {
            playerProgressBar.setMax(duration);
            // 用户正在拖动时不覆盖进度，否则手柄会被每秒回调拽回原位
            if (!isSeeking) {
                playerProgressBar.setProgress(position);
            }
            updateTimeTexts(position, duration);
        });
    }

    /**
     * 刷新"当前时间 / 总时长"文本。
     *
     * @param positionMs 当前播放位置（毫秒）；<=0 或时长未知时显示 00:00
     * @param durationMs 总时长（毫秒）
     */
    private void updateTimeTexts(int positionMs, int durationMs) {
        try {
            if (playerCurrentTimeText != null) {
                playerCurrentTimeText.setText(formatDuration(
                        isSeeking ? playerProgressBar.getProgress() : positionMs));
            }
            if (playerTotalTimeText != null) {
                playerTotalTimeText.setText(formatDuration(durationMs));
            }
        } catch (Exception ignored) {
        }
    }

    /** 毫秒 → mm:ss（超过 1 小时用 h:mm:ss） */
    private String formatDuration(int ms) {
        if (ms <= 0) return "00:00";
        int totalSec = ms / 1000;
        int h = totalSec / 3600;
        int m = (totalSec % 3600) / 60;
        int s = totalSec % 60;
        if (h > 0) {
            return String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s);
        }
        return String.format(java.util.Locale.US, "%02d:%02d", m, s);
    }
    
    @Override
    public void onError(String error) {
        mainHandler.post(() -> {
            // MusicPlayer 传来的 error 已含"播放错误: "前缀，这里不再重复拼接
            toast(error, Toast.LENGTH_LONG);
        });
    }
    
    // 菜单
    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.main_menu, menu);
        return true;
    }

    /**
     * 每次准备选项菜单时对齐「新建文件夹」的可见性。
     *
     * 判定依据只有一个：是否已进入某台服务器（currentServer != null）。
     * 根目录那一层列的是服务器本身，不是任何一台服务器的目录树 ——
     * 在那里新建文件夹没有落点（与上传按钮的前置条件同一个道理）。
     */
    @Override
    public boolean onPrepareOptionsMenu(Menu menu) {
        MenuItem newFolder = menu.findItem(R.id.menu_new_folder);
        if (newFolder != null) {
            boolean inServer = currentServer != null;
            newFolder.setVisible(inServer);
            menuInServerState = inServer;
        }
        MenuItem download = menu.findItem(R.id.menu_download_directory);
        if (download != null) download.setVisible(currentServer != null || (downloadTask != null && !downloadTask.finished));
        MenuItem deleteDownloads = menu.findItem(R.id.menu_delete_directory_downloads);
        if (deleteDownloads != null) deleteDownloads.setVisible(currentServer != null);
        MenuItem sort = menu.findItem(R.id.menu_sort);
        if (sort != null) {
            // 根目录列的是服务器本身，没有文件时间可排
            sort.setVisible(currentServer != null);
        }
        return super.onPrepareOptionsMenu(menu);
    }
    
    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        int id = item.getItemId();
        
        if (id == R.id.menu_search) {
            searchReturnState = recyclerView.getLayoutManager().onSaveInstanceState();
            returningFromSearch = true;
            startActivity(new Intent(this, SearchActivity.class));
            return true;
        } else if (id == R.id.menu_download_directory) {
            downloadCurrentDirectory();
            return true;
        } else if (id == R.id.menu_delete_directory_downloads) {
            deleteCurrentDirectoryDownloads();
            return true;
        } else if (id == R.id.menu_new_folder) {
            // 新建文件夹：在当前服务器的当前目录下发 MKCOL（直接落到服务器上）
            showNewFolderDialog();
            return true;
        } else if (id == R.id.menu_sort) {
            // 排序方式：只影响当前列表与播放队列，不重新请求目录。
            // 服务器根目录（列的是服务器本身）没有"文件时间"可排，给个提示。
            if (currentServer == null) {
                toast("请先进入某个服务器再排序", Toast.LENGTH_SHORT);
                return true;
            }
            showSortDialog();
            return true;
        } else if (id == R.id.menu_locate_current) {
            // 定位到当前正在播放的歌曲。
            // 停留在服务器根目录时该功能无意义（那里列的是服务器不是曲目），
            // 直接给出提示而不是静默什么都不做。
            if (currentServer == null) {
                toast("请先进入某个服务器再定位", Toast.LENGTH_SHORT);
                return true;
            }
            locateCurrentTrack();
            return true;
        } else if (id == R.id.menu_manage_servers) {
            // 「WebDAV 服务器管理」：新增/删除/编辑服务器（别名唯一）
            serverManageLauncher.launch(new Intent(this, ServerManageActivity.class));
            return true;
        } else if (id == R.id.menu_settings) {
            showStorageSettings();
            return true;
        } else if (id == R.id.menu_refresh) {
            onRefresh();
            return true;
        } else if (id == R.id.menu_clear_cache) {
            clearCache();
            return true;
        } else if (id == R.id.menu_about) {
            showAboutDialog();
            return true;
        } else if (id == R.id.menu_upload_log) {
            uploadLogManually();
            return true;
        } else if (id == R.id.menu_log_token) {
            showLogTokenDialog();
            return true;
        } else if (id == R.id.menu_log_endpoint) {
            showLogEndpointDialog();
            return true;
        }
        
        return super.onOptionsItemSelected(item);
    }
    
    private boolean pickingSnapshots;
    private final androidx.activity.result.ActivityResultLauncher<Intent> storagePicker=registerForActivityResult(
            new androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),result->{
        if(result.getResultCode()!=RESULT_OK||result.getData()==null||result.getData().getData()==null)return;
        Uri tree=result.getData().getData();
        int flags=result.getData().getFlags()&(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try {
            if(flags!=(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION))throw new SecurityException("需要读写授权");
            getContentResolver().takePersistableUriPermission(tree,flags);
            startStorageMigration(getPreferences(MODE_PRIVATE).getBoolean("storage_picker_snapshots",pickingSnapshots),tree);
        }catch(Exception e){toast("目录授权失败："+e.getMessage(),Toast.LENGTH_LONG);}
    });
    private void showStorageSettings() {
        new AlertDialog.Builder(this).setTitle("设置 / 存储目录")
            .setItems(new String[]{"WebDAV 服务器管理","快照目录","下载目录","停止播放（迁移前释放文件）"},(d,which)->{
                if(which==0)serverManageLauncher.launch(new Intent(this,ServerManageActivity.class));
                else if(which==3)musicPlayer.stop();
                else showStorageChoice(which==1);
            }).setNegativeButton("关闭",null).show();
    }
    private void showStorageChoice(boolean snapshots) {
        if(cacheManager.isStorageMigrating()){toast("存储迁移中",Toast.LENGTH_LONG);return;}
        String description=cacheManager.storageDescription(snapshots);
        new AlertDialog.Builder(this).setTitle(snapshots?"快照目录":"下载目录")
            .setMessage(description+"\n\n更改或恢复默认会复制并校验全部现有数据。请选择 SD 卡等存储的子目录；Android 可能限制根目录、Download、Android/data/obb。仅管理应用创建的独立子目录。\n"+
                    (cacheManager.migrationWarning()==null?"":cacheManager.migrationWarning()))
            .setPositiveButton("选择目录",(d,w)->{
                pickingSnapshots=snapshots;
                getPreferences(MODE_PRIVATE).edit().putBoolean("storage_picker_snapshots",snapshots).apply();
                Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION|Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                storagePicker.launch(intent);
            }).setNeutralButton("恢复默认",(d,w)->startStorageMigration(snapshots,null))
            .setNegativeButton("取消",null).show();
    }
    private void startStorageMigration(boolean snapshots,Uri tree) {
        if(!snapshots&&(directoryDeletionBlocked()||musicPlayer.storageMigrationBlocked())) {
            toast("请完成下载并停止播放（包括暂停及预加载）后再迁移下载目录",Toast.LENGTH_LONG);return;
        }
        if(!cacheManager.beginStorageMigration()){toast("存储迁移中",Toast.LENGTH_LONG);return;}
        java.util.concurrent.atomic.AtomicBoolean cancelled=new java.util.concurrent.atomic.AtomicBoolean();
        android.app.ProgressDialog dialog=new android.app.ProgressDialog(this);
        dialog.setTitle("迁移存储");dialog.setMessage("检查目录读写权限…");dialog.setCancelable(false);
        dialog.setButton(android.content.DialogInterface.BUTTON_NEGATIVE,"取消",(d,w)->{});dialog.show();
        dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).setOnClickListener(v->{cancelled.set(true);dialog.setMessage("正在取消并保留原目录，请稍候…");dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).setEnabled(false);});
        new Thread(()->{
            String message;
            try {message=cacheManager.migrateStorage(snapshots,tree,cancelled::get,status->runOnUiThread(()->{if(!isFinishing()&&!isDestroyed())dialog.setMessage(status);}));}
            catch(Exception e){message="迁移未完成，未切换配置："+e.getMessage();}
            finally{cacheManager.endStorageMigration();}
            String result=message;
            runOnUiThread(()->{if(isFinishing()||isDestroyed())return;dialog.dismiss();toast(result,Toast.LENGTH_LONG);});
        },"storage-migration").start();
    }

    private void clearCache() {
        if(cacheManager.isStorageMigrating()){toast("存储迁移中",Toast.LENGTH_LONG);return;}
        new AlertDialog.Builder(this)
                .setTitle("清空缓存")
                .setMessage("确定要清空所有缓存数据吗？本地目录快照及歌曲搜索结果也将清除。")
                .setPositiveButton("清空", (dialog, which) -> {
                    loadToken++;
                    clearDirCache();
                    cacheManager.clearAllCache();
                    fileListAdapter.setFiles(new ArrayList<>());
                    toast("缓存已清空", Toast.LENGTH_SHORT);
                })
                .setNegativeButton("取消", null)
                .show();
    }
    
    private void showAboutDialog() {
        String version = getAppVersionName();
        String msg = "DavMusic v" + version
                + "\n\nWebDAV 音乐播放器"
                + "\n\n功能："
                + "\n· 浏览 WebDAV 上的音乐目录"
                + "\n· 在线播放 / 下载后离线播放"
                + "\n· 后台与锁屏连续播放（前台服务）"
                + "\n· 上传文件到当前目录"
                + "\n\n构建信息："
                + "\n· 版本号 " + version
                + "（versionCode " + getAppVersionCode() + "）"
                + "\n· 提交 " + BuildConfig.GIT_COMMIT;
        new AlertDialog.Builder(this)
                .setTitle("关于 DavMusic")
                .setMessage(msg)
                .setPositiveButton("确定", null)
                .show();
    }

    /** 读取 APK 中声明的版本名，避免手写版本号与实际安装包不一致 */
    private String getAppVersionName() {
        try {
            return getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "unknown";
        }
    }

    /** 读取 APK 中声明的 versionCode */
    private long getAppVersionCode() {
        try {
            android.content.pm.PackageInfo pi = getPackageManager()
                    .getPackageInfo(getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return pi.getLongVersionCode();
            }
            //noinspection deprecation
            return pi.versionCode;
        } catch (Exception e) {
            return -1;
        }
    }
    
    private void showLoading(String message) {
        mainHandler.post(() -> {
            if (progressDialog == null) {
                progressDialog = new ProgressDialog(this);
                progressDialog.setCancelable(false);
            }
            progressDialog.setMessage(message);
            progressDialog.show();
        });
    }
    
    private void dismissLoading() {
        mainHandler.post(() -> {
            if (progressDialog != null && progressDialog.isShowing()) {
                progressDialog.dismiss();
            }
        });
    }
    
    @Override
    public void onBackPressed() {
        // 【服务器即根目录】返回键的层级：子目录 → 服务器根目录 → 服务器列表 → 退出。
        //
        // 原来的判断只看了 pathStack，在「已进入服务器、停在它的根目录」时
        // pathStack 恰好是空的（没有上级目录），于是直接走了 super.onBackPressed()
        // 退出 App —— 等于跳过了「服务器列表」这一层。这里补上 currentServer 判断，
        // 与 navigateUp() 的分支保持一致。
        if (pathStack != null && !pathStack.isEmpty()) {
            // 在子目录里：退到上一级目录
            navigateUp();
        } else if (currentServer != null) {
            // 在某个服务器的根目录：退回服务器列表（而不是退出 App）
            exitToServerRoot();
        } else {
            // 已在服务器列表：正常退出
            super.onBackPressed();
        }
    }
    
    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (rlog != null) rlog.i(TAG, "<<< onDestroy");
        if (downloadTask != null) {
            downloadTask.listener = null;
            downloadTask.cancelRemaining();
        }
        if (downloadDialog != null) downloadDialog.dialog.dismiss();


        if (executorService != null && !executorService.isShutdown()) {
            executorService.shutdown();
        }
        
        if (musicPlayer != null) {
            musicPlayer.removePlaybackListener(this);
        }
    }

    /**
     * 手动上报日志（菜单触发）。
     *
     * 用回调把结果告知用户 —— 旧实现无论成功失败都只弹一句「正在上报…」，
     * 令牌失效或设备时钟偏移时会表现成「以为传了其实没传」，正是本次改造
     * 要消灭的静默失败。
     */
    private void uploadLogManually() {
        if (rlog == null) {
            toast("日志组件未初始化", Toast.LENGTH_SHORT);
            return;
        }
        if (!rlog.hasEndpoint()) {
            toast("未配置上报端点\n请先「设置上报端点」", Toast.LENGTH_LONG);
            return;
        }
        if (!rlog.hasToken()) {
            toast("未配置上报令牌\n请先「设置上报令牌」", Toast.LENGTH_LONG);
            return;
        }
        rlog.i(TAG, "用户手动触发日志上报");
        toast("正在上报日志…", Toast.LENGTH_SHORT);
        rlog.upload("用户手动上报", (ok, message) ->
                runOnUiThread(() -> toast(
                        ok ? "日志已上报成功" : ("上报失败：" + message),
                        ok ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG)));
    }

    /**
     * 「设置上报令牌」对话框。
     *
     * 令牌只存在应用私有目录，不进源码、不进仓库、不进 APK ——
     * 这是它相对旧方案（明文口令提交进公开仓库）的全部安全价值所在。
     * 对话框里以掩码显示已有令牌，便于确认「配的是哪一个」而不暴露它。
     */
    private void showLogTokenDialog() {
        if (rlog == null) {
            toast("日志组件未初始化", Toast.LENGTH_SHORT);
            return;
        }

        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setHint("粘贴上报令牌");
        input.setText(rlog.getToken());
        input.setSelection(input.getText().length());

        int pad = (int) (getResources().getDisplayMetrics().density * 20);
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setPadding(pad, pad / 2, pad, 0);
        wrapper.addView(input);
        input.setSingleLine(false);
        input.setMaxLines(3);

        new AlertDialog.Builder(this)
                .setTitle("设置上报令牌")
                .setMessage("当前：" + rlog.getMaskedToken()
                        + "\n\n令牌保存在本机应用私有目录，不会写入源码或上传。\n"
                        + "留空保存即清除。")
                .setView(wrapper)
                .setPositiveButton("保存", (d, w) -> {
                    rlog.setToken(input.getText().toString());
                    toast(rlog.hasToken()
                            ? ("已保存：" + rlog.getMaskedToken())
                            : "已清除上报令牌", Toast.LENGTH_SHORT);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 「设置上报端点」对话框。
     *
     * 端点（主机:端口）与令牌一样不进源码：硬编码在代码里等于把自建
     * 日志收集端的位置一起公开（本仓库曾经就是硬编码的）。这里让用户
     * 自己填，存在应用私有目录，留空即清除 —— 清除后日志上报直接跳过，
     * 不会去连任何默认地址。
     */
    private void showLogEndpointDialog() {
        if (rlog == null) {
            toast("日志组件未初始化", Toast.LENGTH_SHORT);
            return;
        }

        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI);
        input.setHint("http://主机:端口");
        input.setText(rlog.getEndpoint());
        input.setSelection(input.getText().length());

        int pad = (int) (getResources().getDisplayMetrics().density * 20);
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setPadding(pad, pad / 2, pad, 0);
        wrapper.addView(input);
        input.setSingleLine(true);

        new AlertDialog.Builder(this)
                .setTitle("设置上报端点")
                .setMessage("当前：" + rlog.getEndpointLabel()
                        + "\n\n填日志收集端的根地址，不要带路径（日志会 PUT 到 "
                        + "/davmusic-logs/ 下）。\n"
                        + "只保存在本机，不会写入源码或上传。留空保存即清除。")
                .setView(wrapper)
                .setPositiveButton("保存", (d, w) -> {
                    rlog.setEndpoint(input.getText().toString());
                    toast(rlog.hasEndpoint()
                            ? ("已保存：" + rlog.getEndpointLabel())
                            : "已清除上报端点", Toast.LENGTH_SHORT);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** Android 13(T) 及以上申请通知权限；低版本无需申请 */
    private void requestNotificationPermissionIfNeeded() {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    if (rlog != null) rlog.i(TAG, "申请通知权限（Android 13+）");
                    notificationPermLauncher.launch(
                            android.Manifest.permission.POST_NOTIFICATIONS);
                }
            }
        } catch (Exception e) {
            if (rlog != null) rlog.w(TAG, "通知权限申请失败: " + e.getMessage());
        }
    }

    // ---- Activity 状态保存与恢复 ----
    //
    // 必要性：MainActivity 在后台可能被系统回收（日志实测：onStop 后 1-2 秒
    // 就重建，且没有 onDestroy）。进程存活但 Activity 重建时，
    // currentPath 会退回 "/"，用户看到的就是"切回前台回到首页"。
    // 把导航状态存进 savedInstanceState 即可原位恢复。

    private Bundle captureScrollState() {
        // Preserve a restore that has not reached layout yet, including its pixel offset.
        if (pendingScrollState != null) return pendingScrollState;
        Bundle state = new Bundle();
        state.putString(STATE_SERVER_ID, currentServer == null ? null : currentServer.getId());
        state.putString(STATE_CURRENT_PATH, currentPath);
        if (recyclerView != null && recyclerView.getLayoutManager() != null) {
            state.putParcelable(STATE_LAYOUT, searchReturnState != null ? searchReturnState
                    : recyclerView.getLayoutManager().onSaveInstanceState());
            state.putInt(STATE_SCROLL, ((LinearLayoutManager) recyclerView.getLayoutManager())
                    .findFirstVisibleItemPosition());
        }
        return state;
    }

    private void resetPendingScroll() {
        pendingScrollState = null; // Also invalidates callbacks already posted to RecyclerView.
        searchReturnState = null;
        returningFromSearch = false;
    }

    private void restoreParentScroll() {
        resetPendingScroll();
        if (!parentScrollStates.isEmpty()) {
            pendingScrollState = parentScrollStates.remove(parentScrollStates.size() - 1);
        }
    }

    private static final String STATE_PARENT_SCROLLS = "state_parent_scrolls";
    private static final String STATE_SERVER_ROOT_SCROLL = "state_server_root_scroll";
    private static final String STATE_CURRENT_PATH = "state_current_path";
    private static final String STATE_PATH_STACK = "state_path_stack";
    private static final String STATE_OFFLINE = "state_offline_mode";
    private static final String STATE_SCROLL = "state_scroll_pos";
    private static final String STATE_SERVER_ID = "state_server_id";
    private static final String STATE_SEARCH_RETURN = "state_search_return";
    private static final String STATE_LAYOUT = "state_layout";

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        if (rlog != null) rlog.i(TAG, "onSaveInstanceState: path=" + currentPath);
        outState.putString(STATE_CURRENT_PATH, currentPath);
        outState.putStringArrayList(STATE_PATH_STACK, new ArrayList<>(pathStack));
        outState.putParcelableArrayList(STATE_PARENT_SCROLLS, new ArrayList<>(parentScrollStates));
        outState.putParcelable(STATE_SERVER_ROOT_SCROLL, serverRootScrollState);
        outState.putBoolean(STATE_OFFLINE, isOfflineMode);
        outState.putString(STATE_SERVER_ID, currentServer == null ? null : currentServer.getId());
        outState.putBoolean(STATE_SEARCH_RETURN, returningFromSearch);
        // 数据未返回时再次重建，也不能用空列表的状态覆盖待恢复的状态。
        if (pendingScrollState != null) {
            outState.putParcelable(STATE_LAYOUT, pendingScrollState.getParcelable(STATE_LAYOUT));
            outState.putInt(STATE_SCROLL, pendingScrollState.getInt(STATE_SCROLL, -1));
        } else if (recyclerView != null && recyclerView.getLayoutManager() != null) {
            outState.putParcelable(STATE_LAYOUT, searchReturnState != null ? searchReturnState
                    : recyclerView.getLayoutManager().onSaveInstanceState());
            outState.putInt(STATE_SCROLL, ((LinearLayoutManager) recyclerView.getLayoutManager())
                    .findFirstVisibleItemPosition());
        }
    }

    /** 从 savedInstanceState 恢复导航状态；返回是否恢复了非根路径 */
    private boolean restoreNavState(Bundle savedInstanceState) {
        if (savedInstanceState == null) return false;

        String serverId = savedInstanceState.getString(STATE_SERVER_ID, null);
        currentServer = serverId == null ? null : findServerById(serverId);
        pathStack.clear();
        currentPath = "/";
        returningFromSearch = false;
        searchReturnState = null;
        pendingScrollState = null;
        parentScrollStates.clear();
        serverRootScrollState = null;
        // 删除的服务器不可借用另一台服务器的相同路径或滚动位置。
        if (serverId != null && currentServer == null) return false;

        String savedPath = savedInstanceState.getString(STATE_CURRENT_PATH, "/");
        if (currentServer != null) {
            if (savedPath != null && !savedPath.isEmpty()) currentPath = savedPath;
            ArrayList<String> savedStack = savedInstanceState.getStringArrayList(STATE_PATH_STACK);
            if (savedStack != null) pathStack.addAll(savedStack);
            ArrayList<Bundle> savedScrolls = savedInstanceState.getParcelableArrayList(STATE_PARENT_SCROLLS);
            // Ignore inconsistent/legacy histories rather than restoring another ancestor's offset.
            if (savedScrolls != null && savedScrolls.size() == pathStack.size()) {
                parentScrollStates.addAll(savedScrolls);
            } else {
                for (int i = 0; i < pathStack.size(); i++) parentScrollStates.add(null);
            }
            serverRootScrollState = savedInstanceState.getParcelable(STATE_SERVER_ROOT_SCROLL);
        }
        isOfflineMode = savedInstanceState.getBoolean(STATE_OFFLINE, false);
        returningFromSearch = savedInstanceState.getBoolean(STATE_SEARCH_RETURN, false);
        pendingScrollState = savedInstanceState;
        if (returningFromSearch) searchReturnState = savedInstanceState.getParcelable(STATE_LAYOUT);
        return currentServer != null;
    }

    /**
     * 把"本地已下载内容"并入给定列表。
     *
     * 为什么需要并集：快照与本地下载是两个独立演进的集合，各有一部分
     * 对方没有的数据 ——
     *   · 快照有"未下载的歌"（离线时只能展示、不能播）
     *   · 本地有"下载后没再进过该目录的歌"（快照里可能还没有）
     * 只取其一都会丢内容：只信快照→刚下载的歌消失；
     * 只信本地→未下载的歌消失。两者并集才完整。
     *
     * 合并规则：按 href 去重，已存在的保留（快照版本信息更全）。
     */
    private List<WebDAVFile> mergeWithLocal(String dirPath, List<WebDAVFile> fromSnapshot) {
        List<WebDAVFile> result = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();

        if (fromSnapshot != null) {
            for (WebDAVFile f : fromSnapshot) {
                if (f == null) continue;
                String key = f.getHref() == null ? f.getRelativePath() : f.getHref();
                if (key == null) continue;
                if (seen.add(key)) result.add(f);
            }
        }

        // 并入本地已下载（含由此推导的子目录）
        List<WebDAVFile> local = cacheManager.listLocalTree(dirPath);
        for (WebDAVFile f : local) {
            if (f == null) continue;
            String key = f.getHref() == null ? f.getRelativePath() : f.getHref();
            if (key == null) continue;
            if (seen.add(key)) {
                result.add(f);
            }
        }

        return result;
    }

    /**
     * 把内容滚动到上次位置。
     *
     * 用于两种场景：Activity 被系统回收后重建；以及从子目录返回到父目录。
     * 新建目录（进入下一层、进入服务器）仍然从顶部开始。
     *
     * 关键约束：必须在【数据已经灌入适配器之后】才能 scrollToPosition。
     * 原实现放在 onCreate 里，此时列表还是空的 —— 滚动请求落空，
     * 等异步数据到达后 RecyclerView 行为不确定（可能保留偏移、
     * 也可能跳回顶部），表现为"条目时有时无"。
     */
    private void restoreScrollPos(Bundle savedInstanceState) {
        if (savedInstanceState == null || pendingScrollState != savedInstanceState
                || recyclerView == null) return;
        final String serverId = savedInstanceState.getString(STATE_SERVER_ID, null);
        final String path = savedInstanceState.getString(STATE_CURRENT_PATH, "/");
        if (!java.util.Objects.equals(serverId, currentServer == null ? null : currentServer.getId())
                || !java.util.Objects.equals(path, currentPath)) {
            pendingScrollState = null;
            searchReturnState = null;
            return;
        }
        final int pos = savedInstanceState.getInt(STATE_SCROLL, -1);
        if (fileListAdapter == null || fileListAdapter.getItemCount() <= Math.max(0, pos)) return;
        recyclerView.post(() -> {
            if (pendingScrollState != savedInstanceState) return;
            if (!java.util.Objects.equals(serverId, currentServer == null ? null : currentServer.getId())
                    || !java.util.Objects.equals(path, currentPath)) {
                pendingScrollState = null;
                searchReturnState = null;
                return;
            }
            if (fileListAdapter.getItemCount() <= Math.max(0, pos)) return;
            android.os.Parcelable layout = savedInstanceState.getParcelable(STATE_LAYOUT);
            if (layout != null) recyclerView.getLayoutManager().onRestoreInstanceState(layout);
            else if (pos >= 0) recyclerView.scrollToPosition(pos); // 兼容旧保存状态
            pendingScrollState = null;
            searchReturnState = null;
        });
    }

    private void locatePendingSearchTrack() {
        if (pendingLocateServerId == null || pendingLocateRelativePath == null
                || !pendingLocateServerId.equals(currentServer == null ? null : currentServer.getId())) return;
        List<WebDAVFile> files = fileListAdapter == null ? null : fileListAdapter.getFiles();
        if (files == null || files.isEmpty()) return;
        for (int i = 0; i < files.size(); i++) {
            WebDAVFile file = files.get(i);
            if (pendingLocateServerId.equals(file.getServerId())
                    && pendingLocateRelativePath.equals(file.getRelativePath())) {
                final int target = i;
                recyclerView.post(() -> {
                    if (pendingLocateServerId == null || target >= fileListAdapter.getItemCount()) return;
                    WebDAVFile row = fileListAdapter.getFiles().get(target);
                    if (pendingLocateServerId.equals(row.getServerId())
                            && pendingLocateRelativePath.equals(row.getRelativePath())) {
                        recyclerView.scrollToPosition(target);
                        toast(getString(R.string.msg_located_track, row.getDisplayName()));
                        pendingLocateServerId = null;
                        pendingLocateRelativePath = null;
                    }
                });
                return;
            }
        }
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (openHistoryDirectoryIntent()) {
            returningFromSearch = false;
            pendingScrollState = null;
            searchReturnState = null;
            loadCurrentPath();
            return;
        }
        // singleTask 模式下复用实例时会走这里，而不是重新 onCreate。
        // 此时导航状态与播放状态都是现成的，只需重新对齐一次 UI。
        if (rlog != null) rlog.i(TAG, "onNewIntent（复用已有实例）");
        syncUiWithPlayer();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (rlog != null) rlog.i(TAG, ">>> onResume（回到前台）");

        // 【多服务器 / 服务器即根目录】不再需要「回来检测活动服务器是否变了」：
        // 每台服务器就是根目录里的一个条目，进入哪台看 currentServer，
        // 缓存键也带服务器 id，所以不存在「切了服务器界面还在用旧地址」。
        // 此处只需处理：当前浏览的服务器被删掉了 / 列表被改过。
        boolean restoreSearch = returningFromSearch;
        returningFromSearch = false;
        if (currentServer != null && findServerById(currentServer.getId()) == null) {
            restoreSearch = false;
            pendingScrollState = null;
            searchReturnState = null;
        }
        if (!restoreSearch) syncServerListState();

        // 回到前台时检查网络是否已恢复。
        // 之前 isOfflineMode 是单向开关，联网后没人复位，导致永远停在
        // 离线模式；这里在每次回到前台时补一次判断并自动切回在线。
        boolean wasOffline = isOfflineMode;
        refreshOfflineFlag();
        if (!restoreSearch && wasOffline && !isOfflineMode) {
            if (rlog != null) rlog.i(TAG, "回到前台检测到网络恢复，重新加载在线数据");
            toast("网络已恢复", Toast.LENGTH_SHORT);
            loadCurrentPath();
        }

        // 与 MusicPlayer 单例同步播放状态。
        // Activity 被系统回收重建后（进程仍存活），播放可能一直在进行 ——
        // 此时必须把迷你播放器的标题、按钮、进度条重新对齐到真实状态，
        // 否则会出现"音乐在响但界面显示未播放"。
        syncUiWithPlayer();
        if (pendingScrollState != null) {
            restoreScrollPos(pendingScrollState);
        } else if (restoreSearch && searchReturnState != null) {
            recyclerView.getLayoutManager().onRestoreInstanceState(searchReturnState);
            searchReturnState = null;
        }
    }

    // ==================== 新功能①：排序方式 ====================

    /**
     * 选择排序方式的对话框。
     *
     * 只有两种：按修改时间（默认，最新在前）/ 按名称。
     * 选择立即生效，不发起任何网络请求 —— 目录内容不变，只是重排。
     */
    private void showSortDialog() {
        final int current = TrackSorter.getMode(this);
        final String[] items = {
                getString(R.string.sort_by_time),
                getString(R.string.sort_by_name)
        };
        final int checked = (current == TrackSorter.MODE_TIME) ? 0 : 1;

        new AlertDialog.Builder(this)
                .setTitle(R.string.menu_sort)
                .setSingleChoiceItems(items, checked, (dialog, which) -> {
                    dialog.dismiss();
                    applySortMode(which == 0 ? TrackSorter.MODE_TIME : TrackSorter.MODE_NAME);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 应用排序方式：列表 + 播放队列一起改，正在播的歌不受影响。
     *
     * 顺序很重要：
     *   ① 先持久化并重排可见列表（纯本地）
     *   ② 再重排播放队列（MusicPlayer 内部只改下标，不碰 MediaPlayer）
     *   ③ 最后把正在播的那首滚进可见区域
     *
     * 播放队列不能用「当前可见列表」重建 —— 队列里可能有别的目录的条目，
     * 见 MusicPlayer.reorderPlaylist() 的注释。
     */
    private void applySortMode(int mode) {
        TrackSorter.setMode(this, mode);

        if (fileListAdapter != null) {
            fileListAdapter.setSortMode(mode);
        }
        if (musicPlayer != null) {
            musicPlayer.reorderPlaylist(TrackSorter.comparator(mode));
        }

        if (rlog != null) {
            rlog.i(TAG, "排序方式切换: " + (mode == TrackSorter.MODE_TIME ? "修改时间" : "名称")
                    + " currentPath=" + currentPath);
        }

        scrollToPlayingTrack();

        toast(mode == TrackSorter.MODE_TIME
                ? getString(R.string.msg_sort_time)
                : getString(R.string.msg_sort_name), Toast.LENGTH_SHORT);
    }

    /**
     * 把正在播放的曲目滚到当前列表的可见区域。
     *
     * 与「定位到当前歌曲」的区别：这里不弹 toast（排序后自动发生，
     * 每次都提示会很吵），且找不到时回到列表顶部而不是提示路径。
     *
     * 必须 post 到下一帧：setSortMode() 刚触发过 notifyDataSetChanged，
     * 此时 RecyclerView 的布局还没算完，立刻滚动会落到旧位置。
     * 用 scrollToPositionWithOffset 而不是 smoothScrollToPosition：
     * 几百项的列表平滑滚动又慢又常常停不准，需求是「可见」不是「动画」。
     */
    private void scrollToPlayingTrack() {
        if (recyclerView == null) return;

        WebDAVFile current = (musicPlayer != null) ? musicPlayer.getCurrentTrack() : null;
        List<WebDAVFile> files = (fileListAdapter != null) ? fileListAdapter.getFiles() : null;

        int index = -1;
        if (current != null && files != null) {
            for (int i = 0; i < files.size(); i++) {
                if (MusicPlayer.isSameTrack(files.get(i), current)) {
                    index = i;
                    break;
                }
            }
        }

        final int target = index;
        recyclerView.post(() -> {
            try {
                if (target >= 0) {
                    RecyclerView.LayoutManager lm = recyclerView.getLayoutManager();
                    if (lm instanceof LinearLayoutManager) {
                        // 留出上方 1/3 的空间，让用户能看到它前后的条目
                        ((LinearLayoutManager) lm)
                                .scrollToPositionWithOffset(target, recyclerView.getHeight() / 3);
                    } else {
                        recyclerView.scrollToPosition(target);
                    }
                } else {
                    // 当前曲目不在本目录（用户翻到了别处）：新顺序从头看
                    recyclerView.scrollToPosition(0);
                }
            } catch (Exception e) {
                if (rlog != null) rlog.w(TAG, "排序后滚动失败: " + e.getMessage());
            }
        });
    }

    // ==================== 新功能②：定位到当前歌曲 ====================

    /**
     * 「更多」菜单 → 定位到当前歌曲。
     *
     * 两种结果：
     *   · 当前目录里有正在播放的这首 → 列表滑动到它
     *   · 当前目录里没有（用户翻到别的目录了）→ toast 告知它在哪个目录
     */
    private void locateCurrentTrack() {
        WebDAVFile current = (musicPlayer != null) ? musicPlayer.getCurrentTrack() : null;
        if (current == null) {
            toast(getString(R.string.msg_no_track_playing));
            return;
        }

        List<WebDAVFile> files = (fileListAdapter != null) ? fileListAdapter.getFiles() : null;
        if (files == null || files.isEmpty()) {
            // 列表还没加载出来（刚进目录/正在请求）：给出明确原因，
            // 而不是静默什么都不做
            toast(getString(R.string.msg_list_not_ready));
            return;
        }

        int index = -1;
        for (int i = 0; i < files.size(); i++) {
            if (MusicPlayer.isSameTrack(files.get(i), current)) {
                index = i;
                break;
            }
        }

        if (index >= 0) {
            // 命中：滑动到该条目。
            // 用平滑滚动而不是 scrollToPosition —— 需求是「滑动到」，
            // 而且目录列表通常不长，动画能让用户看清它是从哪儿滑过去的。
            if (recyclerView != null) {
                recyclerView.smoothScrollToPosition(index);
            }
            if (rlog != null) {
                rlog.i(TAG, "定位到当前歌曲: " + current.getDisplayName()
                        + " @ " + currentPath + " index=" + index);
            }
            toast(getString(R.string.msg_located_track, current.getDisplayName()));
        } else {
            // 未命中：提示它所在的完整路径（含文件名 + 服务器别名）
            String full = trackFullPath(current);
            if (rlog != null) {
                rlog.i(TAG, "当前歌曲不在本目录(" + currentPath + ")，完整路径=" + full);
            }
            toast(getString(R.string.msg_track_in_other_dir, full), Toast.LENGTH_LONG);
        }
    }

    /**
     * 反查正在播放歌曲所在的「完整路径」——目录 + 文件名。
     *
     * 为什么要带文件名：同一目录下常有多首，只报目录用户还得自己找；
     * 直接给出「/music/语种/性别/分类/歌手-0932.m4a」可以一眼定位。
     * 多服务器下再带上服务器别名，免得两台服务器路径相同时分不清。
     */
    private String trackFullPath(WebDAVFile track) {
        String dir = trackDirectoryOf(track);
        String name = track.getDisplayName();
        String path;
        if (name == null || name.isEmpty()) {
            path = dir;
        } else if (dir.endsWith("/")) {
            path = dir + name;
        } else {
            path = dir + "/" + name;
        }
        String serverName = track.getServerName();
        if (serverName != null && !serverName.isEmpty()) {
            return serverName + ": " + path;
        }
        return path;
    }

    /**
     * 反查正在播放歌曲所在的「显示目录」。
     *
     * relativePath 是去掉服务器根路径后的相对路径（例：music/语种/性别/分类/x.m4a），
     * 取父级再补前导 / 就与 currentPath 的表示法一致（见 navigateToFolder）。
     */
    private String trackDirectoryOf(WebDAVFile track) {
        String rel = track.getRelativePath();
        if (rel != null && !rel.isEmpty()) {
            String cleaned = rel;
            while (cleaned.startsWith("/")) {
                cleaned = cleaned.substring(1);
            }
            int slash = cleaned.lastIndexOf('/');
            if (slash > 0) {
                return "/" + cleaned.substring(0, slash);
            }
        }
        // 兜底：直接用 href 的父级
        String href = track.getHref();
        if (href != null) {
            int slash = href.lastIndexOf('/');
            if (slash > 0) {
                return href.substring(0, slash);
            }
        }
        return "/";
    }

    // ==================== 新功能②：多服务器（服务器即根目录） ====================

    /**
     * 从「服务器管理」页回来后，把主界面对齐到最新的服务器清单。
     *
     * 在「服务器即根目录」的模型下，这里【只需要处理两种情况】——
     * 旧实现在这里要重建数据源、换认证头、清空播放状态、清目录缓存、
     * 清快照，那五项在服务器成为根目录第一层之后全都不需要了：
     *   · 请求按条目自带的 serverId 发往对应服务器 → 无需「换数据源」
     *   · 播放队列里的条目自带服务器归属 → 无需清空播放状态
     *   · 缓存键含服务器 id → 两台服务器同名目录不会串，无需清缓存
     */
    private void syncServerListState() {
        if (musicPlayer == null || cacheManager == null) return;

        List<ServerProfile> servers = ServerStore.list(this);

        // 情况一：服务器被删光了 → 回管理页添加
        if (servers.isEmpty()) {
            if (rlog != null) rlog.w(TAG, "服务器已全部删除，回管理页");
            currentServer = null;
            showServerRoot();
            toast("服务器已全部删除，请重新添加", Toast.LENGTH_LONG);
            serverManageLauncher.launch(new Intent(this, ServerManageActivity.class));
            return;
        }

        // 情况二：正在浏览的那台被删掉了 → 退回根目录
        if (currentServer != null) {
            ServerProfile still = findServerById(currentServer.getId());
            if (still == null) {
                if (rlog != null) {
                    rlog.w(TAG, "正在浏览的服务器已被删除，退回根目录: " + currentServer.getDisplayName());
                }
                toast("正在浏览的服务器已被删除，已回到服务器列表", Toast.LENGTH_LONG);
                exitToServerRoot();
                return;
            }
        }

        // 情况三：在根目录 → 刷新列表（可能有新增/删除/改名）
        if (currentServer == null) {
            showServerRoot();
        }
    }

    /** 清空「目录内存缓存」（路径 → 文件列表）。仅在「清空缓存」时用 */
    private void clearDirCache() {
        try {
            dirCache.clear();
            dirCacheTime.clear();
            if (rlog != null) rlog.i(TAG, "已清空目录内存缓存");
        } catch (Exception e) {
            Log.w(TAG, "清空目录缓存失败: " + e.getMessage());
        }
    }

    /** 把 UI 状态对齐到 MusicPlayer 单例的真实状态 */
    private void syncUiWithPlayer() {
        try {
            if (musicPlayer == null) return;
            WebDAVFile current = musicPlayer.getCurrentTrack();
            if (current != null) {
                miniPlayerLayout.setVisibility(View.VISIBLE);
                if (playerTitleTextView != null) {
                    playerTitleTextView.setText(current.getDisplayName());
                }
                if (fileListAdapter != null) {
                    fileListAdapter.setPlayingHref(current.getHref());
                }
            } else {
                if (miniPlayerLayout != null) {
                    miniPlayerLayout.setVisibility(View.GONE);
                }
                if (fileListAdapter != null) {
                    fileListAdapter.setPlayingHref(null);
                }
            }
            updatePlayerUI();
        } catch (Exception e) {
            if (rlog != null) rlog.w(TAG, "同步播放状态失败: " + e.getMessage());
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (rlog != null) rlog.i(TAG, "<<< onPause（离开前台）");
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (rlog != null) {
            rlog.i(TAG, "<<< onStop（不可见，锁屏/切后台）");
            // 到后台时立刻上报一次，确保即便随后被系统杀死也能拿到现场日志
            rlog.upload("onStop 自动上报");
        }
    }


    // ---- Toast 单例（新提示覆盖旧提示） ----
    //
    // 默认的 Toast.makeText().show() 会把提示排入队列，连续触发时
    // 会依次弹完 —— 用户看到的是"过期的提示还在弹"，尤其切歌报错这类
    // 场景会堆出好几条。这里维护一个单例 Toast，新提示直接替换旧提示，
    // 永远只显示最新的一条。
    private Toast currentToast;

    private void toast(String message) {
        toast(message, Toast.LENGTH_SHORT);
    }

    private void toast(String message, int duration) {
        try {
            if (currentToast != null) {
                currentToast.cancel();   // 取消上一条，避免排队
            }
            currentToast = Toast.makeText(this, message, duration);
            currentToast.show();
        } catch (Exception e) {
            Log.w(TAG, "显示提示失败: " + e.getMessage());
        }
    }

}

