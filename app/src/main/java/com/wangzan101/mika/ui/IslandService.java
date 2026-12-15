package com.wangzan101.mika.ui;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.TextView;

import android.util.Log;

import java.util.function.Consumer;

import com.wangzan101.mika.R;
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 悬浮岛服务。导出面（评审修复 Chunk B-10）：Manifest exported=true +
 * DUMP 权限门。调用方只有守护进程（shell 身份经 IActivityManager/am 直发）
 * 与自家通知 PendingIntent；DUMP 为 signature|privileged|development，
 * shell 持有、自家同 uid 放行、第三方应用拿不到（用户 adb pm grant 除外，
 * 那已是 adb 信任域）。已知敞口与缓解：伪造 SHOW 只能改岛文案（sanitize
 * 限短句）、TOGGLE_MODE 会翻虚拟/真屏模式——两者现均被 AMS 权限门挡在
 * 第三方之外；shell/root 本就可操控全机，不在本门防护范围。服务内拿不到
 * 原始调用方 uid（onStartCommand 的 Binder 调用方是系统），故不用服务内
 * uid 校验；每安装令牌方案需守护进程配合带令牌，守护进程不在本 Chunk
 * 改动范围，待其可改时再叠加。
 */
public class IslandService extends Service {
    public static final String ACTION_SHOW = "com.an.tartop.island.SHOW";
    public static final String ACTION_HIDE = "com.an.tartop.island.HIDE";
    public static final String ACTION_TOGGLE_FLOAT = "com.an.tartop.island.TOGGLE_FLOAT";
    public static final String ACTION_TOGGLE_MODE = "com.an.tartop.island.TOGGLE_MODE";
    public static final String ACTION_TOGGLE_GLOW = "com.an.tartop.island.TOGGLE_GLOW";
    // 光圈开关状态持久化:按钮手动切换的结果存这里,服务重启后恢复;
    // 守护进程自动上岛不带 glow extra → 不改此值,仍按「默认不开光圈」的原规矩
    private static final String PREFS = "island_state";
    private static final String KEY_GLOW = "glow_enabled";
    // 光圈样式（阶段五第 2 步）：classic=经典光圈（默认，行为不变）/ edge=沿边跑光。
    // 设置页单选写此偏好；本服务在光圈窗可见期间轮询（与暂停状态同轮询），
    // 变更即时生效，不新增导出动作面。
    private static final String KEY_GLOW_STYLE = "glow_style";
    private static final String STYLE_EDGE = "edge";
    // 操作会话状态落盘（2026-12-15 岛消失修复）：服务被更新/系统重启后，
    // 岛本体（通知+超级岛芯片）须按上次会话自动恢复，不等下一次 SHOW。
    // 光圈窗仍守会话制（重启不自动亮窗），只恢复岛本体。
    private static final String KEY_WORKING = "island_working";
    private static final String KEY_TEXT = "island_text";
    private static final int NOTIF_ID = 9202;
    // 单通知(2026-12-12 回退定版):2026-12-11 的双通知实验(9202 芯片+
    // 9203 玻璃卡)已撤,小柠檬定版就用 v0.1.55 的单通知形态。双通知
    // 在锁屏会被 HyperOS 渲染成两张同文案卡片、芯片卡无按钮,实证
    // 不可用(2026-12-12 锁屏截图)。9203 只保留作旧版残留清理用:
    // 发岛与收岛时一并 cancel,保证升级后不留孤儿卡。
    private static final int NOTIF_ID_GLASS = 9203;
    private static final String CHANNEL = "island_op";
    private static final String CHANNEL_CHIP = "island_chip";
    private static final String MODE_FILE = "mode.txt";
    private static final String MODE_VIRTUAL = "virtual";
    private static final String MODE_REAL = "real";

    private String lastText = "小兔挞操作中";
    // 实时动作状态(守护进程每个动作自动报):只进大岛 content 行与 baseInfo,
    // 与语义步骤 lastText 分开存,互不冲掉;null = 还没有动作,content 退回「小兔挞操作中」
    private String lastStatus = null;

    // 小岛孔右唯一文字位的分时复用(2026-12-10 用户定版「动作顶替语义」):
    // 平时显示语义 lastText;守护进程动作发生时以短标 lastShort(如「识屏中」
    // 「滑动」,launch/tap 还带内容如「打开小米社区」「点击签到」,拼装与
    // 宽度自截在守护进程 MikaCtl 的 fitShort 一侧)临时顶替。守护进程在动作开始/结束各发一次 short 脉冲:
    // 开始脉冲点亮短标,执行期间靠 30 秒安全窗常驻(动作真正结束才收尾);
    // 结束脉冲(带 shortfinal)起进入安静期,约 2.5 秒无新动作才切回语义,
    // 且每个短标总可见时长不短于约 1.2 秒(见下方 SHORT_* 常量);连续动作
    // 逐次顺延。大岛标题恒用语义,不受顶替影响。
    private String lastShort = null;
    private long shortUntil = 0L;
    // 当前短标首次点亮时刻(算最低可读时长的锚点);换新短标时重置
    private long shortSince = 0L;
    // 短标时长参数(集中在此一处,别散落):安静期=最后一个动作结束后多久
    // 切回语义;最低可读=每个短标总可见时长下限;安全窗=开始脉冲点亮后
    // 结束脉冲迟迟不来时的兜底回切(执行期常驻靠它,正常由结束脉冲收尾)
    private static final long SHORT_QUIET_MS = 2500L;
    private static final long SHORT_MIN_MS = 1200L;
    private static final long SHORT_SAFETY_MS = 30000L;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable shortRevert = new Runnable() {
        @Override public void run() {
            long remain = shortUntil - SystemClock.uptimeMillis();
            if (remain > 0) { mainHandler.postDelayed(this, remain); return; }
            lastShort = null;
            shortSince = 0L;
            shortUntil = 0L;
            if (working && islandVisible) {
                postIsland();
            }
        }
    };

    private static final String TAG_AUTO = "MikaIslandAuto";
    private static final String AURA_PACKAGE = "com.facebook.aura";

    // 内容状态与可见状态分开:working 记「有没有在干活」(SHOW 置真、HIDE 清除),
    // islandVisible 记「通知+流光现在有没有摆出来」,由 applyVisibility 按
    // 「working 且 Muse 不在前台」统一决定;glowEnabled 是光圈的独立开关
    // (只在操控手机时开):每次 SHOW 由 glow extra 显式决定,HIDE 清零
    private boolean working = false;
    private boolean islandVisible = false;
    // 本进程是否已调过 startForeground:TOGGLE 分支在被 startForegroundService
    // 拉起时必须先补 startForeground,否则 5 秒超时被系统杀进程(阶段四实测崩溃)
    private boolean foreground = false;
    private boolean glowEnabled = false;
    // 本次服务会话内光圈窗是否已被显式打开(SHOW glow=true 或通知按钮开)。
    // 服务重启后为 false:偏好恢复不自动亮窗——光圈只在操控进行时亮
    // (2026-12-14 小柠檬实测:偏好 true 时服务重启没人操控也亮一圈)。
    private boolean glowSession = false;

    /** 光圈窗此刻是否应亮着:偏好开且本会话已显式打开。 */
    private boolean glowOn() { return glowEnabled && glowSession; }

    private WindowManager wm;
    private GlowView glow;
    private TextView capsule;

    // 光圈窗可见期间的状态轮询：样式偏好 + 通道暂停（auth.json 现读，
    // ChannelAuth.isPaused 与 Go 侧同一文件，远程暂停同样能感知）。
    // 500ms 一轮，只在光圈窗存在时跑，摘窗即停。
    private final Runnable glowStatePoll = new Runnable() {
        @Override public void run() {
            if (glow == null) return;
            applyGlowStyleAndPause();
            mainHandler.postDelayed(this, 500L);
        }
    };

    private void applyGlowStyleAndPause() {
        if (glow == null) return;
        String st = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_GLOW_STYLE, "classic");
        glow.setStyle(STYLE_EDGE.equals(st) ? GlowView.STYLE_EDGE : GlowView.STYLE_CLASSIC);
        boolean paused;
        try {
            paused = com.wangzan101.mika.channel.ChannelAuth.INSTANCE.isPaused(this);
        } catch (Exception e) {
            paused = false;
        }
        glow.setPaused(paused);
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        // 光圈偏好从持久化恢复(只决定语义状态);glowSession 不恢复,
        // 服务启动不自动亮窗,须等 SHOW glow=true 或按钮显式开(见 glowSession 注释)
        glowEnabled = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_GLOW, false);
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(
            new NotificationChannel(CHANNEL, "小兔挞操作提示", NotificationManager.IMPORTANCE_HIGH));
        nm.createNotificationChannel(
            new NotificationChannel(CHANNEL_CHIP, "小兔挞小岛", NotificationManager.IMPORTANCE_LOW));
        // 服务重启恢复岛本体：上次会话未 HIDE 时直接重挂岛通知与芯片。
        android.content.SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (sp.getBoolean(KEY_WORKING, false)) {
            String t = sp.getString(KEY_TEXT, null);
            if (t != null) lastText = t;
            working = true;
            islandVisible = true;
            postIsland();
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        // FGS 纪律:本服务被 startForegroundService 拉起时 5 秒内必须
        // startForeground,任何分支(含 HIDE)都不能跳过,否则系统抛
        // ForegroundServiceDidNotStartInTimeException 杀进程、连带通道
        // 子进程(2026-12-14 真机两次实测)。入口先无条件进前台。
        ensureForeground();
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_HIDE.equals(action)) {
            working = false;
            // 复审修复：会话恢复靠此落盘，进程被杀正是恢复场景，apply 异步可能丢，改 commit 同步写
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putBoolean(KEY_WORKING, false).commit();
            mainHandler.removeCallbacks(shortRevert);
            lastShort = null;
            shortUntil = 0L;
            shortSince = 0L;
            glowEnabled = false;
            glowSession = false;
            persistGlow(); // HIDE 清窗且偏好落盘为关,下次启动恢复不会再自动亮
            hideOverlays();
            NotificationManager nmHide = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nmHide != null) nmHide.cancel(NOTIF_ID_GLASS);
            stopForeground(true);
            foreground = false;
            islandVisible = false;
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE_FLOAT.equals(action)) {
            ensureForeground();
            toggleFloatWindow();
            if (working) postIsland();
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE_MODE.equals(action)) {
            ensureForeground();
            boolean toReal = !MODE_REAL.equals(readMode());
            writeMode(toReal ? MODE_REAL : MODE_VIRTUAL);
            lastStatus = toReal ? "已切真屏接管" : "已回后台模式";
            if (working) postIsland();
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE_GLOW.equals(action)) {
            // 通知按钮「开/关光圈」:翻转状态 → 持久化 → 立即生效 → 刷新按钮文案。
            // 悬浮窗权限未授予时不许静默失败(2026-12-14 实测:权限被系统置 ignore 后
            // 两按钮点了毫无反应):保持关状态、岛上明说、引导去授权页。
            ensureForeground();
            if (glow == null && !Settings.canDrawOverlays(this)) {
                lastStatus = "光圈需悬浮窗权限";
                openOverlaySettings();
            } else if (glow != null) {
                // 按窗的实际亮灭翻转:服务重启后偏好为开但窗没亮时,点按钮是开窗
                glowEnabled = false;
                glowSession = false;
                persistGlow();
                removeGlow();
                lastStatus = "光圈已关";
            } else {
                glowEnabled = true;
                glowSession = true;
                persistGlow();
                showOrUpdate(lastText);
                lastStatus = "光圈已开";
            }
            if (working) postIsland();
            return START_NOT_STICKY;
        }
        // text=语义步骤(粘性:带了才换,不带保持上次);status=实时动作状态
        // (带了才换,空串=清空);glow 只在 extra 存在时才改——守护进程的动作状态
        // 刷新不带 glow,不许把光圈冲掉;island.sh 的 show/show-glow 都显式带 glow。
        if (intent != null && intent.hasExtra("text")) {
            String t = sanitize(intent.getStringExtra("text"), 12);
            if (t != null) lastText = t;
        }
        if (intent != null && intent.hasExtra("status")) {
            String raw = intent.getStringExtra("status");
            // 空串=清空;JSON/超长等不合规直接忽略,保留上次状态
            if (raw != null && raw.isEmpty()) lastStatus = null;
            else { String s2 = sanitize(raw, 20); if (s2 != null) lastStatus = s2; }
        }
        // short=动作短标顶替脉冲(空串=立即清掉顶替);shortfinal=true 表示
        // 动作结束:自此刻起进入安静期(SHORT_QUIET_MS),且总可见时长不
        // 短于 SHORT_MIN_MS 才回切;开始脉冲只点亮并挂 30 秒安全回切,
        // 执行期间短标常驻,等结束脉冲收尾
        if (intent != null && intent.hasExtra("short")) {
            String shRaw = intent.getStringExtra("short");
            String sh = (shRaw != null && shRaw.isEmpty()) ? "" : sanitize(shRaw, 10);
            if (sh == null) sh = lastShort; // 不合规短标忽略,保持现状
            if (sh == null || sh.isEmpty()) {
                lastShort = null;
                shortUntil = 0L;
                shortSince = 0L;
                mainHandler.removeCallbacks(shortRevert);
            } else {
                long now = SystemClock.uptimeMillis();
                boolean fin = intent.getBooleanExtra("shortfinal", false);
                if (!sh.equals(lastShort)) {
                    // 换了个新短标:最低可读时长从它点亮这一刻重新算
                    lastShort = sh;
                    shortSince = now;
                }
                shortUntil = fin
                    ? Math.max(now + SHORT_QUIET_MS, shortSince + SHORT_MIN_MS)
                    : now + SHORT_SAFETY_MS;
                armShortRevert();
            }
        }
        working = true;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean(KEY_WORKING, true).putString(KEY_TEXT, lastText).commit();
        if (intent != null && intent.hasExtra("glow")) {
            glowEnabled = intent.getBooleanExtra("glow", false);
            glowSession = glowEnabled; // 显式 glow=true 才算本会话打开光圈窗
            persistGlow();
        }
        postIsland();
        islandVisible = true;
        // 手动岛(自动联动已按用户指示撤销):SHOW 即亮;光圈窗只在本会话
        // 已显式打开时亮,守护进程不带 glow 的状态刷新只保持现状,不凭
        // 恢复的偏好自动亮窗(服务重启后须等下一次显式 glow=true)。
        if (glowOn()) { showOrUpdate(lastText); } else { removeGlow(); }
        return START_NOT_STICKY;
    }

    /**
     * 岛文字校验(2026-12-11):语义/状态/短标只收人话短句。
     * JSON 形态({/[ 开头或含 "action": 等键值痕迹)、含花括号、超长一律拒绝
     * (返回 null,调用方保留上次),防调用方把动作 JSON 当步骤文字上岛。
     */
    static String sanitize(String raw, int maxLen) {
        if (raw == null) return null;
        String t = raw.trim();
        if (t.isEmpty() || t.length() > maxLen) return null;
        if (t.startsWith("{") || t.startsWith("[") || t.contains("{") || t.contains("}")
                || t.contains("\"action\"") || t.contains("\":\"")) return null;
        return t;
    }

    /** 岛图标:定版头像(2026-12-10 用户定版的 3D 黏土形象),所有出图位统一用它。 */
    private Icon islandPic() {
        return Icon.createWithBitmap(android.graphics.BitmapFactory.decodeResource(
            getResources(), R.drawable.island_avatar));
    }

    /** 小岛孔右文字位当前该显示什么:短标在有效期内优先,过期退回语义。 */
    private String smallIslandText() {
        if (lastShort != null && SystemClock.uptimeMillis() < shortUntil) return lastShort;
        return lastText;
    }

    /** 按当前 shortUntil 重新挂回切定时(先撤旧的,保证只有一份在跑)。 */
    private void armShortRevert() {
        mainHandler.removeCallbacks(shortRevert);
        long remain = shortUntil - SystemClock.uptimeMillis();
        mainHandler.postDelayed(shortRevert, Math.max(remain, 0L));
    }

    /** 大岛 content 行 / baseInfo 的动作状态行:有实时动作状态用它,没有退回默认语。 */
    private String actionLine() {
        return lastStatus != null ? lastStatus : "小兔挞操作中";
    }

    /** 光圈状态落盘(按钮手动切换与显式 glow extra 都经这里,保证按钮文案与实际一致)。 */
    private void persistGlow() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_GLOW, glowEnabled).apply();
    }

    /** 只摘流光 overlay(通知不动)。 */
    private void removeGlow() {
        mainHandler.removeCallbacks(glowStatePoll);
        try { if (glow != null) wm.removeView(glow); } catch (Exception ignored) {}
        glow = null;
    }

    /** 岛上按钮改了状态后,岛正显示着才需要重发通知刷新按钮文案。 */
    private void refreshNotificationIfVisible() {
        if (islandVisible) postIsland();
    }

    private void showOrUpdate(String text) {
        if (!Settings.canDrawOverlays(this)) return;
        try {
            if (glow == null) {
                glow = new GlowView(this);
                WindowManager.LayoutParams gp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
                gp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                wm.addView(glow, gp);
                applyGlowStyleAndPause();
                mainHandler.removeCallbacks(glowStatePoll);
                mainHandler.postDelayed(glowStatePoll, 500L);
            }
            // v3: the system island (Live Updates) carries the text now;
            // the self-drawn capsule is retired, only the edge glow remains.
        } catch (Exception e) {
            // overlay permission missing or HyperOS blocked it; notification still shows
        }
    }

    private void hideOverlays() {
        mainHandler.removeCallbacks(glowStatePoll);
        try { if (glow != null) wm.removeView(glow); } catch (Exception ignored) {}
        try { if (capsule != null) wm.removeView(capsule); } catch (Exception ignored) {}
        glow = null;
        capsule = null;
    }

    // ---- island action buttons: float-window toggle + screen-mode toggle ----

    private String readMode() {
        try {
            File f = new File(getFilesDir(), MODE_FILE);
            if (!f.isFile()) return MODE_VIRTUAL;
            FileInputStream in = new FileInputStream(f);
            byte[] buf = new byte[(int) Math.min(f.length(), 64)];
            int n = in.read(buf);
            in.close();
            if (n <= 0) return MODE_VIRTUAL;
            String v = new String(buf, 0, n, StandardCharsets.UTF_8).trim();
            return MODE_REAL.equals(v) ? MODE_REAL : MODE_VIRTUAL;
        } catch (Exception e) {
            return MODE_VIRTUAL;
        }
    }

    private void writeMode(String mode) {
        try {
            FileOutputStream out = new FileOutputStream(new File(getFilesDir(), MODE_FILE));
            out.write(mode.getBytes(StandardCharsets.UTF_8));
            out.close();
        } catch (Exception ignored) {}
    }

    private String statusLine() {
        return "小兔挞操作中 · " + (MODE_REAL.equals(readMode()) ? "真屏接管中" : "后台模式");
    }

    private void toggleFloatWindow() {
        // 开关判定以服务实际运行态为准,不只看偏好:偏好与实际态脱节时
        // (服务被系统杀掉而偏好仍 true)只看偏好会把「打开」误判成「关闭」,
        // 表现为点了没反应。
        if (FloatWindowService.Companion.getRunning()) {
            FloatWindowService.Companion.setEnabledPref(this, false);
            stopService(new Intent(this, FloatWindowService.class));
            lastStatus = "小窗已收起";
        } else if (Settings.canDrawOverlays(this)) {
            FloatWindowService.Companion.setEnabledPref(this, true);
            try {
                startForegroundService(new Intent(this, FloatWindowService.class));
                lastStatus = "小窗已显示";
            } catch (Exception e) {
                lastStatus = "小窗启动失败";
            }
        } else {
            lastStatus = "小窗需悬浮窗权限";
            openOverlaySettings();
        }
    }

    /** TOGGLE 分支入口守卫:本进程还没进前台态时先补 startForeground,
     *  防 startForegroundService 拉起后 5 秒超时被杀。 */
    private void ensureForeground() {
        if (!foreground) postIsland();
    }

    /** 悬浮窗权限未授予时引导去系统授权页。后台启动 Activity 在 HyperOS 上
     *  实测被 BAL 拦下(2026-12-14),故同时弹 Toast 明说,岛文案也同步提示,
     *  不让按钮点了像没反应。 */
    private void openOverlaySettings() {
        mainHandler.post(() -> android.widget.Toast.makeText(this,
            "挞控需要悬浮窗权限，请在设置中开启", android.widget.Toast.LENGTH_LONG).show());
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                android.net.Uri.parse("package:" + getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception ignored) {}
    }


    /** 发单通知:一张 promoted 前台通知同时承载小岛芯片与大卡按钮。
     *  顺带 cancel 旧双通知实验的 9203,升级后不留第二张卡。 */
    private void postIsland() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(NOTIF_ID_GLASS);
        startForeground(NOTIF_ID, buildGlassNotification(lastText));
        foreground = true;
    }

    private Notification buildGlassNotification(String text) {
        Intent open = new Intent(this, PreviewActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
            .setSmallIcon(islandPic())
            .setLargeIcon(islandPic())
            .setContentTitle("\uD83C\uDF65 " + text)
            .setContentText(actionLine() + " · " + (MODE_REAL.equals(readMode()) ? "真屏接管中" : "后台模式"))
            .setOngoing(true)
            .setShowWhen(true)
            .setStyle(new Notification.BigTextStyle()
                .bigText(actionLine() + " \u00B7 " + (MODE_REAL.equals(readMode()) ? "真屏接管中" : "后台模式")))
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(pi);
        // Island action buttons: toggle the floating preview window and the
        // virtual/real screen mode; both intents come back to this service.
        boolean floatOn = FloatWindowService.Companion.isEnabledPref(this);
        PendingIntent floatPi = PendingIntent.getService(this, 1,
            new Intent(this, IslandService.class).setAction(ACTION_TOGGLE_FLOAT),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        b.addAction(new Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_island),
            floatOn ? "收起小窗" : "显示小窗", floatPi).build());
        boolean realMode = MODE_REAL.equals(readMode());
        PendingIntent modePi = PendingIntent.getService(this, 2,
            new Intent(this, IslandService.class).setAction(ACTION_TOGGLE_MODE),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        b.addAction(new Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_island),
            realMode ? "释放真屏" : "接管真屏", modePi).build());
        // 第三个按钮:光圈开关(用户 2026-12-10 加);文案随当前状态翻转
        PendingIntent glowPi = PendingIntent.getService(this, 3,
            new Intent(this, IslandService.class).setAction(ACTION_TOGGLE_GLOW),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        b.addAction(new Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_island),
            glowOn() ? "关光圈" : "开光圈", glowPi).build());

        // 单通知同时带 promoted 芯片(ShortCriticalText 分时复用)与大卡
        // 三个按钮(v0.1.55 定版形态):锁屏与通知页都只有这一张卡。
        if (Build.VERSION.SDK_INT >= 36) {
            String st = smallIslandText();
            String sct = st.length() > 10 ? st.substring(0, 10) : st;
            b.setShortCriticalText(sct);
            try {
                Notification.Builder.class
                    .getMethod("setRequestPromotedOngoing", boolean.class)
                    .invoke(b, true);
            } catch (Exception ignored) {}
        }
        return b.build();
    }

    @Override public void onDestroy() {
        mainHandler.removeCallbacks(shortRevert);
        hideOverlays();
        // 服务被 stopservice/系统回收时也要摘干净两张卡,不留孤儿通知
        // (2026-12-12 残留事故:stopservice 绕过 ACTION_HIDE 的 cancel)。
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.cancel(NOTIF_ID_GLASS);
            nm.cancel(NOTIF_ID);
        }
        super.onDestroy();
    }
}
