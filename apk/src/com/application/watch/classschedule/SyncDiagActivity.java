package com.application.watch.classschedule;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.xiaomi.xms.wearable.Wearable;
import com.xiaomi.xms.wearable.tasks.OnFailureListener;
import com.xiaomi.xms.wearable.tasks.OnSuccessListener;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * 连接自检页（独立、自包含、可永久内置）。v0.6.92 起随包发布，入口 SyncDiagActivity。
 * 入口：菜单「连接深度自检」/ 失败卡片二级链接 / adb am start（exported）。
 *
 * 存在的理由：主流程"第 1 步连接"在小米运动健康未运行时失败后，后续重检永远失败，
 * 只有杀进程重开才能恢复。前几轮修复都建立在"猜缓存位置"上，两次被实测证伪。
 * 本页面的唯一目的：把"猜"换成"测"——用可重复、可截图、可粘贴的探针，一次定位
 * 坏掉的状态究竟落在哪一层（小米健康侧 / 穿戴 SDK 侧 / 我们自己的门面）。
 *
 * 设计约束（都是踩过的坑）：
 *   1) **两层显示**：顶部一行人话结论（给小学生也看得懂），下面才是探针原文。
 *      原文必须保留——翻译会把 not bond 洗成"没连上手环"，而我需要原文才能定位；
 *      但用户只需要那一句人话，别让他读 bindService；
 *   2) 结果必须能截图 / 复制，不依赖 adb；
 *   3) 探针彼此独立，任何一条失败都不阻断其它条。
 */
public class SyncDiagActivity extends Activity {

    private static final String PKG = "com.mi.health";
    private static final int OK = 0, FAIL = 1, WARN = 2;
    private static final String[] TAG = {"通过", "失败", "注意"};

    private LinearLayout list;
    private TextView summary;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<Probe> probes = new ArrayList<Probe>();
    private final StringBuilder report = new StringBuilder();
    private int round;
    /** B1 找到的候选服务名，供后续探针复用 */
    private String wearableService;
    private boolean running;
    /** 本轮结论原料：用来拼那句人话 */
    private boolean a1Ok, b1Ok;
    /** B1 的"注意"态：服务已受理但没响应（健康开着、还没连上手环就是这个样子） */
    private boolean b1Warn;
    private int b2OkCount = -1;

    interface Cb { void done(int status, String detail); }

    abstract static class Probe {
        final String name;
        Probe(String n) { name = n; }
        abstract void run(Cb cb);
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#121212"));
        root.setPadding(dp(14), dp(18), dp(14), dp(10));

        TextView title = new TextView(this);
        title.setText("连接自检 · 第 1 步排查");
        title.setTextColor(Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("下面那些带英文的行不用管，只看最上面加粗的那句结论。");
        sub.setTextColor(Color.parseColor("#9E9E9E"));
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        sub.setPadding(0, dp(4), 0, dp(8));
        root.addView(sub);

        Button run = new Button(this);
        run.setText("跑一轮检测");
        run.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { runRound(); }
        });
        root.addView(run);

        Button copy = new Button(this);
        copy.setText("复制全部结果");
        copy.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { copyAll(); }
        });
        root.addView(copy);

        summary = new TextView(this);
        summary.setTextColor(Color.parseColor("#FFD54F"));
        summary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        summary.setPadding(0, dp(10), 0, dp(8));
        summary.setText("点「跑一轮检测」，等几秒。\n最上面这句会告诉你：现在缺什么、下一步该做什么。");
        root.addView(summary);

        ScrollView sc = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        sc.addView(list, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        probes.add(pA1());
        probes.add(pA2());
        probes.add(pB1());
        probes.add(pB2());
        probes.add(pE1());
        sub.setText("共 " + probes.size() + " 项检测，互不影响。看不懂下面的英文没关系，只看最上面加粗那句。");
    }

    // ---------------- 探针 ----------------

    /** A1：小米健康是否可被我们看到（Android 11+ 包可见性）。 */
    private Probe pA1() {
        return new Probe("A1 小米健康：是否可见 / 已安装") {
            @Override void run(Cb cb) {
                try {
                    PackageInfo pi = getPackageManager().getPackageInfo(PKG, 0);
                    cb.done(OK, "已安装，v" + pi.versionName + " (" + pi.versionCode + ")");
                } catch (Throwable t) {
                    cb.done(FAIL, "查不到包 → " + t.getClass().getSimpleName()
                            + "（若确实装了，多半是 <queries> 包可见性缺失）");
                }
            }
        };
    }

    /** A2：应用是否被停用/被系统冻结——停用状态下服务永远绑不上。 */
    private Probe pA2() {
        return new Probe("A2 小米健康：启用状态") {
            @Override void run(Cb cb) {
                try {
                    ApplicationInfo ai = getPackageManager().getApplicationInfo(PKG, 0);
                    int st = getPackageManager().getApplicationEnabledSetting(PKG);
                    boolean okState = (st == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                            || st == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT);
                    cb.done(okState && ai.enabled ? OK : FAIL,
                            "enabled=" + ai.enabled + " setting=" + st);
                } catch (Throwable t) {
                    cb.done(WARN, "读取失败 " + t.getClass().getSimpleName());
                }
            }
        };
    }

    /**
     * B1：我们自己直接 bindService（flags=0，不 AUTO_CREATE，因此不会顺手拉起小米健康）。
     * 这是"服务到底活没活"最硬的证据：绕开穿戴 SDK 的全部缓存。
     * 返回 false 基本等价于"服务没在运行"——此时任何重启都救不了，必须先让用户开健康。
     */
    private Probe pB1() {
        return new Probe("B1 直连绑定：小米健康穿戴服务") {
            @Override void run(final Cb cb) {
                try {
                    PackageInfo pi = getPackageManager()
                            .getPackageInfo(PKG, PackageManager.GET_SERVICES);
                    List<String> cand = new ArrayList<String>();
                    if (pi.services != null) {
                        for (ServiceInfo si : pi.services) {
                            String n = si.name == null ? "" : si.name.toLowerCase();
                            if (n.contains("wearable") || n.contains("xms")) {
                                cand.add(si.name);
                            }
                        }
                    }
                    if (cand.isEmpty()) {
                        cb.done(WARN, "未发现 wearable/xms 相关服务（共 "
                                + (pi.services == null ? 0 : pi.services.length) + " 个服务）");
                        return;
                    }
                    wearableService = cand.get(0);
                    final long t0 = SystemClock.elapsedRealtime();
                    final boolean[] done = {false};
                    ServiceConnection conn = new ServiceConnection() {
                        @Override public void onServiceConnected(ComponentName c, IBinder b) {
                            if (done[0]) return;
                            done[0] = true;
                            try { unbindService(this); } catch (Throwable ignored) { }
                            cb.done(OK, wearableService + " 已绑定，耗时 "
                                    + (SystemClock.elapsedRealtime() - t0) + "ms");
                        }
                        @Override public void onServiceDisconnected(ComponentName c) { }
                    };
                    Intent it = new Intent();
                    it.setComponent(new ComponentName(PKG, wearableService));
                    boolean accepted = bindService(it, conn, 0);
                    if (!accepted) {
                        done[0] = true;
                        cb.done(FAIL, "小米运动健康没开着 → 先去桌面打开它，等手环显示「已连接」，"
                                + "再回来点「跑一轮检测」。现在重启本 App 没用。\n"
                                + "    技术细节：bindService=false；候选服务 " + cand.get(0)
                                + "（共 " + cand.size() + " 个 wearable/xms 服务）");
                        return;
                    }
                    ui.postDelayed(new Runnable() {
                        @Override public void run() {
                            if (!done[0]) {
                                done[0] = true;
                                cb.done(WARN, "小米健康开着，但它的服务没回应 → 点「跑一轮检测」再试一次；"
                                        + "还这样就让 App 重启一次。\n"
                                        + "    技术细节：bindService 已受理，4 秒内无 onServiceConnected");
                            }
                        }
                    }, 4000);
                } catch (Throwable t) {
                    cb.done(FAIL, "异常 " + t.getClass().getName() + " : " + t.getMessage());
                }
            }
        };
    }

    /**
     * B2：穿戴 SDK 的服务等级查询，连跑 5 次（间隔 1.5s）。
     * 这条直接回答"重检到底行不行"：若 5 次结果完全一致且恒失败，就是"粘性"的硬证据；
     * 若第 1 次失败、后面成功，说明只是就绪延迟，不是死锁。
     * 失败时必须打印异常原文——这里才是 not bond 与 service unavailable 的分水岭。
     */
    private Probe pB2() {
        return new Probe("B2 SDK 查询 ×5（每次间隔 1.5s）") {
            @Override void run(final Cb cb) {
                queryOnce(1, 5, new StringBuilder(), cb);
            }
        };
    }

    private void queryOnce(final int idx, final int total, final StringBuilder log, final Cb cb) {
        final long t0 = SystemClock.elapsedRealtime();
        final boolean[] done = {false};
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (done[0]) return;
                done[0] = true;
                log.append("#").append(idx).append(" 5s无回调; ");
                next(idx, total, log, cb);
            }
        }, 5000);
        try {
            Wearable.getServiceApi(getApplicationContext()).getServiceApiLevel()
                    .addOnSuccessListener(new OnSuccessListener<Integer>() {
                        @Override public void onSuccess(Integer lv) {
                            if (done[0]) return;
                            done[0] = true;
                            log.append("#").append(idx).append(" OK level=").append(lv)
                                    .append(" ").append(SystemClock.elapsedRealtime() - t0).append("ms; ");
                            next(idx, total, log, cb);
                        }
                    })
                    .addOnFailureListener(new OnFailureListener() {
                        @Override public void onFailure(Exception e) {
                            if (done[0]) return;
                            done[0] = true;
                            log.append("#").append(idx).append(" FAIL ")
                                    .append(e.getClass().getName()).append(" : ")
                                    .append(e.getMessage()).append("; ");
                            next(idx, total, log, cb);
                        }
                    });
        } catch (Throwable t) {
            if (!done[0]) {
                done[0] = true;
                log.append("#").append(idx).append(" EXC ")
                        .append(t.getClass().getName()).append(" : ").append(t.getMessage()).append("; ");
                next(idx, total, log, cb);
            }
        }
    }

    private void next(final int idx, final int total, final StringBuilder log, final Cb cb) {
        final String s = log.toString();
        if (idx >= total) {
            int okCount = s.split(" OK ", -1).length - 1;
            int st = okCount == total ? OK : (okCount == 0 ? FAIL : WARN);
            String head = okCount == total ? "连接通了（5 次全成功）"
                    : (okCount == 0 ? "完全连不上：小米健康没开，或者配对信息和手环对不上"
                    : "时好时坏：" + okCount + "/5 次成功，多半是刚打开还没准备好");
            cb.done(st, head + "\n    原始记录：" + s);
            return;
        }
        ui.postDelayed(new Runnable() {
            @Override public void run() { queryOnce(idx + 1, total, log, cb); }
        }, 1500);
    }

    /**
     * E1：把穿戴 SDK 单例的静态字段全部 dump 出来。
     * 前两轮的反射清理都建立在"猜字段名 b/d/f/i"上，两次都错。这条不猜：枚举全部字段。
     */
    private Probe pE1() {
        return new Probe("E1 SDK 单例字段转储") {
            @Override void run(Cb cb) {
                try {
                    Class<?> c = Class.forName("com.xiaomi.xms.wearable.d");
                    StringBuilder sb = new StringBuilder();
                    for (Field f : c.getDeclaredFields()) {
                        try {
                            f.setAccessible(true);
                            boolean st = Modifier.isStatic(f.getModifiers());
                            Object v = st ? f.get(null) : null;
                            String sv = st ? String.valueOf(v) : "(非静态)";
                            if (sv.length() > 70) sv = sv.substring(0, 70) + "…";
                            sb.append(st ? "static " : "").append(f.getType().getSimpleName())
                                    .append(" ").append(f.getName()).append("=").append(sv).append(" | ");
                        } catch (Throwable t) {
                            sb.append(f.getName()).append("=读取失败 | ");
                        }
                    }
                    cb.done(OK, sb.length() == 0 ? "(无字段)" : sb.toString());
                } catch (Throwable t) {
                    cb.done(FAIL, "类不存在或不可见 " + t.getClass().getSimpleName());
                }
            }
        };
    }

    // ---------------- 执行与展示 ----------------

    private void runRound() {
        if (running) {
            Toast.makeText(this, "上一轮还没跑完", Toast.LENGTH_SHORT).show();
            return;
        }
        running = true;
        round++;
        a1Ok = b1Ok = b1Warn = false;
        b2OkCount = -1;
        list.removeAllViews();
        report.setLength(0);
        // 带上版本号：吃过一次亏——用户反馈「还是不行」，却无法确认他装的是哪一版。
        String ver = "?";
        try {
            ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable ignored) { }
        report.append("=== 连接自检 第 ").append(round).append(" 轮 · v").append(ver).append(" ===\n");

        TextView head = new TextView(this);
        head.setText("第 " + round + " 轮");
        head.setTextColor(Color.parseColor("#90CAF9"));
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        head.setPadding(0, dp(8), 0, dp(4));
        list.addView(head);

        summary.setText("检测中…");
        runProbe(0);
    }

    private void runProbe(final int idx) {
        if (idx >= probes.size()) {
            running = false;
            String v = verdict();
            summary.setText(v);
            summary.setTextColor(Color.parseColor(v.startsWith("一切正常") ? "#81C784" : "#FF7043"));
            summary.setTypeface(Typeface.DEFAULT_BOLD);
            summary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            report.append("\n>>> 结论：").append(v.replace("\n", " ")).append("\n");
            return;
        }
        final Probe p = probes.get(idx);
        final TextView row = new TextView(this);
        row.setTextColor(Color.parseColor("#BDBDBD"));
        row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        row.setPadding(0, dp(6), 0, dp(6));
        row.setText("… " + p.name + "\n    执行中");
        list.addView(row);

        p.run(new Cb() {
            @Override public void done(int status, String detail) {
                if (p.name.startsWith("A1")) a1Ok = status == OK;
                else if (p.name.startsWith("B1")) {
                    b1Ok = status == OK;
                    b1Warn = status == WARN;
                }
                else if (p.name.startsWith("B2")) b2OkCount = detail.split(" OK ", -1).length - 1;
                String color = status == OK ? "#81C784" : (status == FAIL ? "#E57373" : "#FFB74D");
                row.setTextColor(Color.parseColor(color));
                row.setText("[" + TAG[status] + "] " + p.name + "\n    " + detail);
                report.append("[").append(TAG[status]).append("] ").append(p.name)
                        .append("\n    ").append(detail).append("\n");
                runProbe(idx + 1);
            }
        });
    }

    /**
     * 五条技术探针 → 一句话人话。这是本页唯一需要用户读懂的东西：
     * 说清楚"现在缺什么、去做什么、要不要重启"，别让他看 bindService。
     */
    private String verdict() {
        if (!a1Ok) {
            return "手机上没有找到「小米运动健康」。\n去应用商店搜它、装上，再回来检测。";
        }
        if (b2OkCount > 0) {
            // B2 才是真实链路。B1 是我们自己 bindService(flags=0) 探活后立刻 unbind，
            // 会和小米健康的绑定计数打架，偶发"已受理但 4 秒无回调"——那是探针副作用，
            // 不是故障。只要 B2 通了，就不许对用户说"还没准备好"。
            return "一切正常，可以回去连手环了。";
        }
        if (!b1Ok) {
            // 「健康开着、但服务还没响应」和「压根没开」是两回事，绝不能共用一句
            // "没开着" —— 用户明明开着，我们却让他去开，这是最伤口碑的那种错。
            if (b1Warn) {
                return "「小米运动健康」开着，但还没准备好。\n在手环上看一眼是不是显示「已连接」；"
                        + "连上了就再点一次检测。\n还是这样，就让本 App 重启一次（会自己回来）。";
            }
            return "「小米运动健康」现在没开着。\n去桌面点开它，等手环上显示「已连接」，"
                    + "再回来点「跑一轮检测」。\n这一步重启本 App 没有用，别重启。";
        }
        if (b2OkCount == 0) {
            return "小米健康开着，但中间的连接坏了。\n把它划掉关掉再打开一次，"
                    + "或让本 App 重启一次就能修好。";
        }
        if (b2OkCount > 0) {
            return "一切正常，可以回去连手环了。";
        }
        return "检测没跑完，再点一次「跑一轮检测」。";
    }

    private void copyAll() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("sync-diag", report.toString()));
            Toast.makeText(this, "已复制，可粘贴到聊天窗口", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(this, "复制失败：" + t, Toast.LENGTH_LONG).show();
        }
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }
}
