package com.auraasl.core;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 核心服务的控制台：安装 rootfs、查看状态、启停服务。
 *
 * 【线程纪律】
 * 这里所有 IAuraCore 调用都是跨进程 Binder，一律丢到 io 线程执行，结果再
 * post 回主线程。以前是在 onServiceConnected()/onResume() 里直接同步调用，
 * 只要服务端那条路径上有一点慢操作（早期是递归遍历 rootfs 算体积），
 * 主线程就被吊在 Binder 上，5 秒后系统弹「应用无响应」，界面永远停在
 * 「检查中…」—— 而且因为主线程死了，连按钮都点不动。
 */
public class MainActivity extends Activity {

    private static final int REQ_PICK = 0x101;
    private static final int REQ_STORAGE = 0x102;

    /** 等 Binder 返回的软超时；超过就告诉用户"在响应"，但不打断它 */
    private static final long HINT_MS = 1200;
    /** 硬超时：这么久还没回来，就认定服务端卡住/没起来，放开重试 */
    private static final long GIVE_UP_MS = 8000;
    /** 绑定服务迟迟不回调（:core 进程没拉起来） */
    private static final long BIND_TIMEOUT_MS = 3000;

    private TextView status;
    private TextView log;
    private ProgressBar progress;
    private Button install, importBtn, legacyBtn, repairBtn, shareBtn, start, stop;

    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "auraasl-ui-io");
        t.setDaemon(true);
        return t;
    });
    private final Handler ui = new Handler(Looper.getMainLooper());

    private volatile IAuraCore core;
    private volatile boolean refreshing;
    private volatile long refreshSeq;
    private boolean bound;
    /** 体积还在后台算的时候，自动重查的次数（防止无限刷新） */
    private int sizeRetry;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            core = IAuraCore.Stub.asInterface(service);
            ui.removeCallbacks(bindTimeout);
            status.setText("检查中…");
            setButtonsEnabled(true);
            refreshAsync();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            core = null;
            ui.removeCallbacks(bindTimeout);
            status.setText("○ 核心服务已断开\n\n点「启动核心服务」重新拉起。");
            setButtonsEnabled(false);
        }
    };

    private final Runnable bindTimeout = () -> {
        if (core != null) return;
        status.setText("○ 核心服务未连接\n\n"
                + ":core 进程可能没起来（被系统回收，或上次强制停止过）。\n"
                + "点「启动核心服务」重试。");
        setButtonsEnabled(false);
    };

    private final IPrepareCallback cb = new IPrepareCallback.Stub() {
        @Override
        public void onProgress(int percent, String message) {
            ui.post(() -> {
                progress.setVisibility(View.VISIBLE);
                progress.setProgress(percent);
                if (message != null) appendLog(message);
            });
        }

        @Override
        public void onDone(boolean ok, String message) {
            ui.post(() -> {
                progress.setVisibility(View.GONE);
                appendLog((ok ? "[OK] " : "[FAIL] ") + message);
                Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
                refreshAsync();
            });
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        // 允许截屏（本应用没有任何需要防截屏的内容）
        getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        /* 导入旧环境可能持续几分钟，别让屏幕自己灭掉（灭屏后系统可能冻结后台服务） */
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        status = findViewById(R.id.status);
        log = findViewById(R.id.log);
        progress = findViewById(R.id.progress);
        install = findViewById(R.id.btn_install);
        importBtn = findViewById(R.id.btn_import);
        legacyBtn = findViewById(R.id.btn_import_legacy);
        repairBtn = findViewById(R.id.btn_repair_legacy);
        shareBtn = findViewById(R.id.btn_share);
        start = findViewById(R.id.btn_start);
        stop = findViewById(R.id.btn_stop);

        install.setOnClickListener(v -> withCore(() -> {
            try {
                appendLog("开始安装 " + RootfsManager.DISTRO + " …");
                core.prepare(cb);
            } catch (Throwable e) {
                appendLog("调用失败: " + e);
            }
        }));

        importBtn.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_PICK);
        });

        legacyBtn.setOnClickListener(v -> new android.app.AlertDialog.Builder(this)
                .setTitle("从旧版 WSL1 导入旧环境")
                .setMessage("通过已安装的旧版「WSL1 核心」（com.wsl1.core）读取它里面装好的"
                        + " Ubuntu 环境（包括已装的软件、配置），导入到 AuraASL。\n\n"
                        + "· 会覆盖当前 AuraASL 的环境；\n"
                        + "· 旧版 WSL1 本身不会被修改，导入完成后可以自行卸载；\n"
                        + "· 旧环境越大耗时越长（走终端管道传输，几分钟），请保持屏幕常亮。")
                .setNegativeButton("取消", null)
                .setPositiveButton("开始导入", (d, w) -> withCore(() -> {
                    appendLog("开始从旧版 WSL1 导入旧环境（先打包再传输，请稍候）…");
                    try {
                        core.importLegacy(cb);
                    } catch (Throwable e) {
                        appendLog("调用失败: " + e);
                    }
                }))
                .show());

        repairBtn.setOnClickListener(v -> new android.app.AlertDialog.Builder(this)
                .setTitle("补回旧版缺少的文件")
                .setMessage("从仍安装着的旧版「WSL1 核心」只补拉回 /usr/local、/root 下的"
                        + " shell 配置、npm 全局包、nvm、/opt、/home 等，合并到当前 AuraASL 环境。\n\n"
                        + "· 不会删除当前环境里的其他文件，只覆盖同名文件；\n"
                        + "· 适合迁移后 npm 装的命令（如 codebuddy）找不到、PATH 配置丢失等情况；\n"
                        + "· 旧版 WSL1 核心还需要保留，补全完成后再决定是否卸载；\n"
                        + "· 传输量比整包导入小很多，通常一两分钟内完成。")
                .setNegativeButton("取消", null)
                .setPositiveButton("开始补全", (d, w) -> withCore(() -> {
                    appendLog("开始从旧版 WSL1 补全缺失文件（/usr/local、/root 配置等）…");
                    try {
                        core.repairLegacy(cb);
                    } catch (Throwable e) {
                        appendLog("调用失败: " + e);
                    }
                }))
                .show());

        shareBtn.setOnClickListener(v -> onShareClicked());

        start.setOnClickListener(v -> {
            appendLog("启动核心服务…");
            try {
                startService(new Intent(this, CoreService.class));
            } catch (Exception e) {
                appendLog("startService 失败: " + e);
            }
            /* 重新绑定一次：先解绑，避免拿到已经死掉的旧代理 */
            rebind();
        });

        stop.setOnClickListener(v -> {
            appendLog("停止核心服务…");
            /*
             * 必须先解绑再 stopService：服务还在被本 Activity 绑着的时候，
             * stopService 只是"不再接受 start"，进程和会话都还在跑，
             * 用户看到的是"点了停止但终端照样能开"。
             */
            ui.removeCallbacks(bindTimeout);
            if (bound) {
                try {
                    unbindService(conn);
                } catch (Exception ignored) {
                }
                bound = false;
            }
            core = null;
            try {
                stopService(new Intent(this, CoreService.class));
            } catch (Exception e) {
                appendLog("stopService 失败: " + e);
            }
            setButtonsEnabled(false);
            status.setText("○ 核心服务已停止\n\n点「启动核心服务」重新拉起。");
        });

        setButtonsEnabled(false);
        doBind();
        maybePromptShare();
    }

    // ------------------------------------------------------------------
    // 手机共享文件夹（像本地文件夹一样直接互传文件）
    // ------------------------------------------------------------------

    private void onShareClicked() {
        if (!SharedFolders.hasPermission(this)) {
            requestStoragePermission();
            return;
        }
        withCore(() -> {
            appendLog("共享文件夹：准备「内部存储/AuraASL」…");
            try {
                String msg = core.ensureShareFolder();
                appendLog(msg);
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
                refreshAsync();
            } catch (Throwable e) {
                appendLog("共享文件夹调用失败: " + e);
            }
        });
    }

    private void requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
        }
    }

    /** 首次打开核心时说明一次：为什么需要存储权限（不授权也不影响其他功能） */
    private void maybePromptShare() {
        if (SharedFolders.hasPermission(this)) return;
        SharedPreferences sp = getSharedPreferences("auraasl", MODE_PRIVATE);
        if (sp.getBoolean("share_prompted", false)) return;
        sp.edit().putBoolean("share_prompted", true).apply();
        new android.app.AlertDialog.Builder(this)
                .setTitle("把手机文件夹挂进 Linux")
                .setMessage("授予存储权限后，手机「内部存储/AuraASL」会直接变成 Linux 里的"
                        + " /mnt/phone，两边实时可见，不用来回导入：\n\n"
                        + "· 手机文件管理器 / USB / 微信里把文件放进 内部存储/AuraASL；\n"
                        + "· 在 AuraASL 终端里 ls /mnt/phone 就能看到；\n"
                        + "· Linux 里的 /sdcard 就是整个手机内部存储，可直接读写。\n\n"
                        + "不授权不影响其他功能，之后可点「授权手机共享文件夹」。")
                .setNegativeButton("暂不", null)
                .setPositiveButton("授权", (d, w) -> requestStoragePermission())
                .show();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_STORAGE) return;
        boolean ok = false;
        if (grantResults != null) {
            for (int i = 0; i < grantResults.length && i < permissions.length; i++) {
                if (Manifest.permission.WRITE_EXTERNAL_STORAGE.equals(permissions[i])
                        && grantResults[i] == PackageManager.PERMISSION_GRANTED) {
                    ok = true;
                }
            }
        }
        if (ok && SharedFolders.hasPermission(this)) {
            appendLog("已授权存储权限：手机 内部存储/AuraASL ↔ Linux /mnt/phone"
                    + "（/sdcard 为整个内部存储）");
            withCore(() -> {
                try {
                    appendLog(core.ensureShareFolder());
                    refreshAsync();
                } catch (Throwable e) {
                    appendLog("共享文件夹初始化失败: " + e);
                }
            });
        } else {
            appendLog("未授予存储权限：共享文件夹未启用，可点「授权手机共享文件夹」重试。");
        }
    }

    /** 只读文件时不要把状态栏「检查中」一直挂着 —— 它就是个占位文案 */
    private void setButtonsEnabled(boolean on) {
        install.setEnabled(on);
        importBtn.setEnabled(on);
        legacyBtn.setEnabled(on);
        repairBtn.setEnabled(on);
        shareBtn.setEnabled(on);
        start.setEnabled(true);
        stop.setEnabled(true);
    }

    private void doBind() {
        if (bound) return;
        try {
            bound = bindService(new Intent(this, CoreService.class), conn,
                    Context.BIND_AUTO_CREATE);
        } catch (Exception e) {
            bound = false;
            status.setText("绑定失败：" + e);
            return;
        }
        if (!bound) {
            status.setText("○ 无法绑定核心服务");
            return;
        }
        ui.postDelayed(bindTimeout, BIND_TIMEOUT_MS);
    }

    private void rebind() {
        if (bound) {
            try {
                unbindService(conn);
            } catch (Exception ignored) {
            }
            bound = false;
            core = null;
        }
        doBind();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (core != null) refreshAsync();
        else if (!bound) doBind();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        io.shutdownNow();
        if (bound) {
            try {
                unbindService(conn);
            } catch (Exception ignored) {
            }
            bound = false;
        }
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PICK && res == RESULT_OK && data != null && data.getData() != null) {
            withCore(() -> {
                try {
                    appendLog("导入本地 rootfs: " + data.getData());
                    core.prepareFromUri(data.getData().toString(), cb);
                } catch (Throwable e) {
                    appendLog("调用失败: " + e);
                }
            });
        }
    }

    private void withCore(Runnable r) {
        if (core == null) {
            Toast.makeText(this, "核心服务未连接，先点「启动核心服务」",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        r.run();
    }

    // ------------------------------------------------------------------
    // 状态读取：全部异步
    // ------------------------------------------------------------------

    private void refreshAsync() {
        final IAuraCore c = core;
        if (c == null) return;
        if (refreshing) return;              /* 上一次还卡着，别叠加 */
        refreshing = true;
        final long seq = ++refreshSeq;

        io.execute(() -> {
            String text;
            boolean sizePending = false;
            try {
                boolean ready = c.isReady();
                String json = c.statusJson();
                String ver = c.coreVersion();
                sizePending = json.contains("\"sizeMB\":-1");
                text = (ready ? "● 就绪  " : "○ 未安装  ") + "\n"
                        + pretty(json) + "\n\n" + ver;
            } catch (Throwable e) {
                text = "读取状态失败：" + e;
            }
            final String out = text;
            final boolean pending = sizePending;
            ui.post(() -> {
                if (seq != refreshSeq) return;
                refreshing = false;
                status.setText(out);
                setButtonsEnabled(true);
                /*
                 * 体积是后台补算的（老 rootfs 第一次进来还没有缓存），
                 * 显示"统计中…"时过几秒自己再问一次，最多四次。
                 * 不这么办的话用户得退出再进才看得到数字。
                 */
                if (pending && sizeRetry < 4) {
                    sizeRetry++;
                    ui.postDelayed(this::refreshAsync, 3000);
                }
            });
        });

        /* 慢的时候先给句话，别让「检查中…」像死机一样杵着 */
        ui.postDelayed(() -> {
            if (seq == refreshSeq && refreshing) {
                status.setText("检查中…\n（核心服务响应较慢，继续等待）");
            }
        }, HINT_MS);

        ui.postDelayed(() -> {
            if (seq != refreshSeq || !refreshing) return;
            refreshing = false;              /* 放开，允许用户重试 */
            status.setText("○ 核心服务无响应（超过 8 秒）\n\n"
                    + "点「启动核心服务」重新拉起，\n"
                    + "或从系统设置里强制停止本应用后重开。");
        }, GIVE_UP_MS);
    }

    /**
     * 把状态 JSON 拆成一行一条。
     *
     * 不用 JSONObject：这里只需要展示，而且 Android 的 org.json 遇到
     * 我们手工拼的字符串（比如设备名里带引号）会整个抛异常。
     */
    private static String pretty(String json) {
        StringBuilder sb = new StringBuilder();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"([^\"]+)\"\\s*:\\s*(\"([^\"]*)\"|[^,}]+)")
                .matcher(json);
        while (m.find()) {
            String k = m.group(1);
            String v = m.group(3) != null ? m.group(3) : m.group(2).trim();
            String label;
            switch (k) {
                case "ready":    label = "就绪";     v = "true".equals(v) ? "是" : "否"; break;
                case "distro":   label = "发行版";   break;
                case "rootfs":   label = "路径";     break;
                case "share":    label = "共享文件夹"; break;
                case "sizeMB":
                    label = "占用";
                    v = "-1".equals(v) ? "统计中…（稍后自动刷新）" : v + " MB";
                    break;
                case "freeMB":   label = "剩余空间"; v = v + " MB"; break;
                case "totalMB":  label = "总空间";   v = v + " MB"; break;
                case "abi":      label = "ABI";      break;
                case "device":   label = "设备";     break;
                case "android":  label = "Android";  break;
                default:         label = k;          break;
            }
            sb.append(label).append(": ").append(v).append('\n');
        }
        return sb.toString().trim();
    }

    private void appendLog(String s) {
        log.append(s + "\n");
    }
}
