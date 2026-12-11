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
    private static final int NOTIF_ID = 9202;
    private static final String CHANNEL = "island_op";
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
                startForeground(NOTIF_ID, buildNotification(lastText));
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
    private boolean glowEnabled = false;

    private WindowManager wm;
    private GlowView glow;
    private TextView capsule;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        // 光圈状态从持久化恢复(她在通知按钮上手动开/关的结果,重启服务记得住)
        glowEnabled = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_GLOW, false);
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(
            new NotificationChannel(CHANNEL, "小兔挞操作提示", NotificationManager.IMPORTANCE_HIGH));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_HIDE.equals(action)) {
            working = false;
            mainHandler.removeCallbacks(shortRevert);
            lastShort = null;
            shortUntil = 0L;
            shortSince = 0L;
            glowEnabled = false;
            hideOverlays();
            stopForeground(true);
            islandVisible = false;
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE_FLOAT.equals(action)) {
            toggleFloatWindow();
            refreshNotificationIfVisible();
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE_MODE.equals(action)) {
            writeMode(MODE_REAL.equals(readMode()) ? MODE_VIRTUAL : MODE_REAL);
            refreshNotificationIfVisible();
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE_GLOW.equals(action)) {
            // 通知按钮「开/关光圈」:翻转状态 → 持久化 → 立即生效 → 刷新按钮文案
            glowEnabled = !glowEnabled;
            persistGlow();
            if (glowEnabled) { showOrUpdate(lastText); } else { removeGlow(); }
            refreshNotificationIfVisible();
            return START_NOT_STICKY;
        }
        // text=语义步骤(粘性:带了才换,不带保持上次);status=实时动作状态
        // (带了才换,空串=清空);glow 只在 extra 存在时才改——守护进程的动作状态
        // 刷新不带 glow,不许把光圈冲掉;island.sh 的 show/show-glow 都显式带 glow。
        if (intent != null && intent.hasExtra("text")) {
            String t = intent.getStringExtra("text");
            if (t != null && !t.isEmpty()) lastText = t;
        }
        if (intent != null && intent.hasExtra("status")) {
            String s = intent.getStringExtra("status");
            lastStatus = (s == null || s.isEmpty()) ? null : s;
        }
        // short=动作短标顶替脉冲(空串=立即清掉顶替);shortfinal=true 表示
        // 动作结束:自此刻起进入安静期(SHORT_QUIET_MS),且总可见时长不
        // 短于 SHORT_MIN_MS 才回切;开始脉冲只点亮并挂 30 秒安全回切,
        // 执行期间短标常驻,等结束脉冲收尾
        if (intent != null && intent.hasExtra("short")) {
            String sh = intent.getStringExtra("short");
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
        if (intent != null && intent.hasExtra("glow")) {
            glowEnabled = intent.getBooleanExtra("glow", false);
            persistGlow();
        }
        startForeground(NOTIF_ID, buildNotification(lastText));
        islandVisible = true;
        // 手动岛(自动联动已按用户指示撤销):SHOW 即亮,光圈只看 glow 开关
        if (glowEnabled) { showOrUpdate(lastText); } else { removeGlow(); }
        return START_NOT_STICKY;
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
        try { if (glow != null) wm.removeView(glow); } catch (Exception ignored) {}
        glow = null;
    }

    /** 岛上按钮改了状态后,岛正显示着才需要重发通知刷新按钮文案。 */
    private void refreshNotificationIfVisible() {
        if (islandVisible) startForeground(NOTIF_ID, buildNotification(lastText));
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
            }
            // v3: the system island (Live Updates) carries the text now;
            // the self-drawn capsule is retired, only the edge glow remains.
        } catch (Exception e) {
            // overlay permission missing or HyperOS blocked it; notification still shows
        }
    }

    private void hideOverlays() {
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
        if (FloatWindowService.Companion.isEnabledPref(this)) {
            FloatWindowService.Companion.setEnabledPref(this, false);
            stopService(new Intent(this, FloatWindowService.class));
        } else if (Settings.canDrawOverlays(this)) {
            FloatWindowService.Companion.setEnabledPref(this, true);
            try {
                startForegroundService(new Intent(this, FloatWindowService.class));
            } catch (Exception ignored) {}
        }
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, PreviewActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
            .setSmallIcon(islandPic())
            .setLargeIcon(islandPic())
            .setContentTitle("\uD83C\uDF65 " + text)
            .setContentText(statusLine())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(pi);

        // Android 16 Live Updates: 只申请 promoted ongoing(岛资格),
        // 不挂 ProgressStyle——挂上它大岛左侧会被系统画成进度圆环,顶掉 pic。
        if (Build.VERSION.SDK_INT >= 36) {
            // ShortCriticalText 跟分时复用走:实证(第 11 节)小岛视觉对
            // ticker/小岛 title 的就地更新不重渲,而语义更新(连带改了它)
            // 立刻翻——短标顶替期把这里也换成短标,大岛标题仍用语义 text
            String st = smallIslandText();
            String sct = st.length() > 10 ? st.substring(0, 10) : st;
            b.setShortCriticalText(sct);
            try {
                Notification.Builder.class
                    .getMethod("setRequestPromotedOngoing", boolean.class)
                    .invoke(b, true);
            } catch (Exception ignored) {}
        }

        // HyperOS focus notification, protocol v3 (per HyperIsland ToolKit models):
        // 2026-12-10 布局定版(用户看图亲定「语义在左、动作在右」):大岛左=语义
        // 步骤标题,右侧 imageTextInfoRight=实时动作状态,随守护进程动作同步刷新;
        // 模式信息留在通知副行 statusLine(小兔挞操作中 · 后台模式/真屏接管中);
        // 头像在展开卡里由 setLargeIcon 原色渲染(卡片右侧),小岛为孔左头像+
        // 孔右语义——小岛双文字位经四组字段组合实测不渲染,结论见构建报告
        // 第 10 节;highlightColor 粉 #F472A0。小岛孔右文字位另有分时复用:
        // 动作短标有效期内顶替语义(smallIslandText),大岛恒用语义标题。
        // 实证(第 11 节):本机小岛孔右视觉渲染的是 ticker 字段而非
        // smallIslandArea 的 title,故 ticker 与小岛 title 同用 small。
        try {
            String safe = text.replace("\"", "'").replace("\\", "");
            String action = actionLine().replace("\"", "'").replace("\\", "");
            String small = smallIslandText().replace("\"", "'").replace("\\", "");
            // 小岛不下发 b 区:含 pic 键对齐在内的四组字段组合实测都不渲染
            // (见 rename-build-report 第 10 节),不留无效字段。
            String title = "\uD83C\uDF65 " + safe;
            String json = "{\"param_v2\":{"
                + "\"protocol\":3,\"business\":\"muse_island\",\"updatable\":true,"
                + "\"ticker\":\"" + small + "\","
                + "\"enableFloat\":true,\"islandFirstFloat\":true,\"isShowNotification\":true,\"aodPic\":\"miui.focus.pic_pic_aod\","
                + "\"param_island\":{\"islandProperty\":1,\"islandPriority\":2,\"highlightColor\":\"#F472A0\","
                + "\"bigIslandArea\":{\"imageTextInfoLeft\":{\"type\":1,"
                + "\"picInfo\":{\"type\":1,\"pic\":\"pic_island\"},"
                + "\"textInfo\":{\"title\":\"" + safe + "\",\"content\":\"" + action + "\"}},"
                + "\"imageTextInfoRight\":{\"type\":2,"
                + "\"textInfo\":{\"title\":\"" + action + "\"}}},"
                + "\"smallIslandArea\":{\"imageTextInfoLeft\":{\"type\":1,"
                + "\"picInfo\":{\"type\":1,\"pic\":\"pic_island\"},"
                + "\"textInfo\":{\"title\":\"" + small + "\"}}}},"
                + "\"baseInfo\":{\"type\":1,\"title\":\"" + title + "\",\"content\":\"" + action + "\"}}}";
            // 岛图标与 pic 引用按 HyperIsland-ToolKit 的配方对齐(2026-12-10):
            // PicInfo.pic 只写裸 key(如 pic_island),miui.focus.pics 包内 key 用
            // 全名(miui.focus.pic_pic_island)。展开卡左侧的 pic 槽位在本机
            // HyperOS 上恒按 alpha 剪影渲染(红图/位图/资源图标/pic 键两种写法
            // 实测都一样),卡片里的原色头像改走 setLargeIcon(卡片右侧位);
            // 小岛 pic 槽位原色渲染正常。Icon 本体用资源图标
            // (createWithResource,工具包 HyperPicture 同款);通知小图标
            // setSmallIcon 仍用位图(island-src 原版一致)。
            Icon pic = Icon.createWithResource(this, R.drawable.island_avatar);
            Bundle pics = new Bundle();
            pics.putParcelable("miui.focus.pic_pic_island", pic);
            pics.putParcelable("miui.focus.pic_pic_highlight", pic);
            pics.putParcelable("miui.focus.pic_pic_ticker", pic);
            pics.putParcelable("miui.focus.pic_pic_aod", pic);
            Bundle focus = new Bundle();
            focus.putString("miui.focus.param", json);
            focus.putBundle("miui.focus.pic", pics);
            focus.putBundle("miui.focus.pics", pics);
            focus.putParcelable("miui.focus.pic_pic_island", pic);
            focus.putParcelable("miui.focus.pic_pic_highlight", pic);
            focus.putParcelable("miui.focus.pic_pic_ticker", pic);
            focus.putParcelable("miui.focus.pic_pic_aod", pic);
            b.addExtras(focus);
        } catch (Exception ignored) {}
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
            glowEnabled ? "关光圈" : "开光圈", glowPi).build());
        return b.build();
    }

    @Override public void onDestroy() {
        mainHandler.removeCallbacks(shortRevert);
        hideOverlays();
        super.onDestroy();
    }
}
