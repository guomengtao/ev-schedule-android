package com.application.watch.classschedule;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

/**
 * 手环页（底栏第 3 tab，设备作用域）：连接管理 + 昵称 + 首页设置 + 腕聊入口。
 *
 * 与「设置」页的分工：凡是「写回手环才生效 / 设备仅有的」配置都在这里；
 * App 自身行为（后台常驻、上课提醒、主题、高级版、打赏、更新）在「设置」页。
 * 多手环：连接与记忆逻辑在 SyncEngine（preferredNodeId），这里提供查看与重置。
 *
 * ── 2026-10-05 全新界面 v1 落地（docs/手环页全新设计方案-v1.md）──
 * 病根：同一个「连接状态」首屏说三遍（设备卡 / ConnectionBar / 状态卡「连接」行），
 *       而唯一会造成断连的动作藏在一个 11sp 裸「▼」里（零文案、零确认）。
 * 三批：① 结构减法 ② 主次重排 ③ 边界打磨。零新增 token。
 */
public class BandActivity extends Activity {

    private int lastThemeVersion = 0;

    // ---- 设备主卡（唯一状态源）----
    private TextView heroNameView, heroStatusView, heroInfoView;
    private View statusDotView;
    private LinearLayout heroOpsBox;
    private Button heroPrimaryBtn, heroSecondaryBtn;

    // ---- 设备状态：2 列指标网格 ----
    private LinearLayout statusSection;
    private TextView mBatteryView, mChargeView, mWearView, mSleepView, mStorageView;

    // ---- 未连接引导卡 ----
    private LinearLayout guideCard;
    /** 未连接手环时整体隐藏的区块容器（腕聊 / 工具 / 昵称 均为「连上才有意义」） */
    private LinearLayout cfgBox;
    private View cloudCard;   // P1：网页大屏编辑行（不依赖蓝牙连接，只看有没有已存入手环的课表）

    /** 昵称设置行的右侧当前值 */
    private TextView nickValueView;
    private TextView cloudValueView;

    private TextView resultView;
    private Runnable heroTick;
    private Runnable flashHide;

    // ---- 未连接自动进排障（2026-11-05）----
    /** 未连接时停留超过这个时间就自动打开调试页，避免用户「卡在空白页、没有操作方式」 */
    private static final long AUTO_DEBUG_DELAY_MS = 1500L;
    /** 冷却：同一台机器 2 分钟内只自动跳一次，防止从调试页返回就又被弹走 */
    private static final long AUTO_DEBUG_COOLDOWN_MS = 2 * 60 * 1000L;
    private static long lastAutoJumpAt = 0L;
    private final android.os.Handler autoDebugHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable autoDebugTask;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = Ui.screen(this);
        root.addView(buildTopBar());                 // 「我的手环」+ ⋯ 设备菜单（D9 / D4）
        root.addView(Ui.space(this, Ui.GAP_MD));

        // ===== 设备主卡：全页唯一状态源（D2）=====
        root.addView(buildHeroCard());
        root.addView(Ui.space(this, Ui.GAP_MD));

        // ===== 设备状态：2 列指标网格（D3）；未连接时整块收起（D8）=====
        statusSection = buildStatusSection();
        root.addView(statusSection);
        root.addView(Ui.space(this, Ui.GAP_MD));

        // ===== 未连接引导卡（D8）：仅未连接时显示 =====
        guideCard = buildGuideCard();
        root.addView(guideCard);
        root.addView(Ui.space(this, Ui.GAP_MD));

        // ===== 已连接才有意义的区块：腕聊 / 工具 / 昵称（未连接整块收起）=====
        cfgBox = new LinearLayout(this);
        cfgBox.setOrientation(LinearLayout.VERTICAL);
        cfgBox.addView(buildChatCard());             // D5：腕聊提为独立主操作卡
        cfgBox.addView(Ui.space(this, Ui.GAP_MD));
        cfgBox.addView(buildToolsGrid());            // D5：首页设置 / 工具箱 → 2 列工具卡
        cfgBox.addView(Ui.space(this, Ui.GAP_MD));
        cfgBox.addView(buildNickRow());              // D6：昵称卡 → 设置行（点开底部弹层）
        cfgBox.addView(Ui.space(this, Ui.GAP_SM));
        cloudCard = buildCloudRow();                 // P1：网页大屏编辑（次级入口，不争视觉）
        root.addView(cfgBox);
        root.addView(cloudCard);                     // P1：网页编辑不依赖 BLE，连不上手环也要能进

        // ===== 瞬时提示条（语义色，2.6s 自动收起）=====
        root.addView(Ui.space(this, Ui.GAP_SM));
        resultView = Ui.textLh(this, "", 12.5f, Ui.MUTED, false, Ui.LH_BODY);
        resultView.setVisibility(View.GONE);
        root.addView(resultView);

        // 全部区块建好后再统一刷新一次显隐（此前 cfgBox/guideCard 可能还不存在）
        refresh();
        updateHero();

        setContentView(Ui.wrapWithBottomBar(this, root, 2));
        Analytics.pageView(this, "/apk/band");

        heroTick = new Runnable() {
            @Override public void run() { updateHero(); }
        };
        SyncEngine.get(this).addStatusCallback(heroTick);
    }

    // ======================= 顶栏 + 设备菜单（D4 / D9）=======================

    /** 顶栏：左「我的手环」标题 + 右 ⋯（44dp 热区 / 34dp 视觉，与首页/课表库同一套）。
     *  原来那个 11sp 的裸「▼」（点击 = 清除设备记忆并重连）语义不明、零文案，收进这里。 */
    private View buildTopBar() {
        android.widget.FrameLayout bar = new android.widget.FrameLayout(this);

        TextView t = Ui.textMediumLh(this, "我的手环", Ui.SP_TITLE, Ui.TEXT, Ui.LH_TITLE);
        bar.addView(t, new android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.Gravity.CENTER_VERTICAL));

        android.widget.FrameLayout hit = new android.widget.FrameLayout(this);
        ImageView more = new ImageView(this);
        more.setImageResource(R.drawable.ic_more_vertical);
        more.setColorFilter(Ui.ACCENT);
        more.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
        more.setBackground(Ui.round(Ui.CARD2, Ui.R_CTRL, 0, this));
        hit.addView(more, new android.widget.FrameLayout.LayoutParams(
                Ui.dp(this, 34), Ui.dp(this, 34), android.view.Gravity.CENTER));
        hit.setClickable(true);
        hit.setContentDescription("手环设置");
        hit.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showDeviceMenu(v); }
        });
        bar.addView(hit, new android.widget.FrameLayout.LayoutParams(
                Ui.dp(this, Ui.TOUCH_MIN), Ui.dp(this, Ui.TOUCH_MIN),
                android.view.Gravity.CENTER_VERTICAL | android.view.Gravity.END));
        return bar;
    }

    /** ⋯ 设备菜单（沿用首页 / 课表库的既有菜单样式：白底圆角单框 + 文字行 + 细分隔线）。
     *  ⚠️ 方案 D4 原画三项（切换手环 / 清除记忆并重连 / 连接调试），落地合并为**两项**：
     *  当前实现里「切换手环」与「清除记忆并重连」是**同一个动作**（都走
     *  {@code setPreferredNodeId("") + autoReconnect()}，多手环时重新询问选哪台），
     *  按 P2「一件事只说一处」不摆两个同义项。若将来加了设备列表页，可拆回两项。 */
    private void showDeviceMenu(View anchor) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(Ui.round(Ui.CARD, Ui.R_CTRL, Ui.LINE, this));
        int pad = Ui.dp(this, Ui.GAP_SM);
        panel.setPadding(pad, pad, pad, pad);

        final android.widget.PopupWindow pw = new android.widget.PopupWindow(panel,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true);
        pw.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
        pw.setOutsideTouchable(true);

        // 有副作用的动作：琥珀 + 一句后果说明（原来它藏在没人认识的裸「▼」里）
        addMenuItem(panel, pw, "忘掉这只手环，重新连", "会清掉记住的手环，要重新选一次", Ui.WARN, new Runnable() {
            @Override public void run() { clearMemoryAndReconnect(); }
        });
        panel.addView(menuDivider());
        // 排障入口：连不上时更需要它（D7：从常驻页底收进菜单）
        addMenuItem(panel, pw, "连不上？一步步看看", "连不上时，一步一步看哪里卡住", Ui.TEXT, new Runnable() {
            @Override public void run() {
                startActivity(new Intent(BandActivity.this, DebugActivity.class));
            }
        });
        // 深度自检：把"猜"换成"测"。逐步探针 + 刷新测试 + SDK 状态转储，
        // 结果可截图可复制，用户不必接电脑也能取证（v0.6.92 起内置）。
        addMenuItem(panel, pw, "连接深度自检", "逐项探测小米健康/手环/刷新机制，可复制结果", Ui.TEXT, new Runnable() {
            @Override public void run() {
                startActivity(new Intent(BandActivity.this, SyncDiagActivity.class));
            }
        });

        panel.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        int[] loc = new int[2];
        anchor.getLocationOnScreen(loc);
        pw.showAtLocation(anchor, android.view.Gravity.NO_GRAVITY,
                loc[0] + anchor.getWidth() - panel.getMeasuredWidth(),
                loc[1] + anchor.getHeight() + Ui.dp(this, 6));
    }

    private View menuDivider() {
        View v = new View(this);
        v.setBackgroundColor(Ui.LINE);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(this, 1)));
        p.leftMargin = Ui.dp(this, Ui.GAP_MD);
        p.rightMargin = Ui.dp(this, Ui.GAP_MD);
        v.setLayoutParams(p);
        return v;
    }

    /** 菜单里的一行：主文案（可染色）+ 可选副文案。 */
    private void addMenuItem(LinearLayout panel, final android.widget.PopupWindow pw,
                             String label, String sub, int color, final Runnable action) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(Ui.dp(this, Ui.GAP_LG), Ui.dp(this, 6),
                Ui.dp(this, Ui.GAP_LG), Ui.dp(this, 6));
        TextView t = Ui.textLh(this, label, Ui.SP_BODY, color, false, Ui.LH_BODY);
        row.addView(t);
        if (sub != null && sub.length() > 0) {
            TextView s = Ui.textLh(this, sub, Ui.SP_MICRO, Ui.MUTED, false, Ui.LH_MICRO);
            s.setPadding(0, Ui.dp(this, 2), 0, 0);
            row.addView(s);
        }
        row.setClickable(true);
        panel.addView(row, new LinearLayout.LayoutParams(
                Ui.dp(this, 200), Ui.dp(this, Ui.TOUCH_MIN)));
        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                pw.dismiss();
                action.run();
            }
        });
    }

    /** 清除设备记忆并重连（多手环时会重新询问选哪台）。 */
    private void clearMemoryAndReconnect() {
        SyncEngine.get(this).setPreferredNodeId("");
        SyncEngine.get(this).autoReconnect();
        flash("旧记录已经忘掉了，正在重新连接…", Ui.ACCENT);
        updateHero();
    }

    // ======================= 设备主卡（D2）=======================

    /** 设备主卡：左表盘图形 + 右（名称 / 状态点+状态 / 元信息），下方两枚等高操作按钮。
     *  全页只剩这一个「连接状态」来源（ConnectionBar 与状态卡的「连接」行都已删除）。 */
    private View buildHeroCard() {
        LinearLayout hero = Ui.card(this);

        LinearLayout hRow = new LinearLayout(this);
        hRow.setOrientation(LinearLayout.HORIZONTAL);
        hRow.setGravity(android.view.Gravity.CENTER_VERTICAL);

        // 左：表盘线稿（无背景，主色）
        ImageView watchIv = new ImageView(this);
        watchIv.setImageResource(R.drawable.ic_tab_watch);
        watchIv.setColorFilter(Ui.ACCENT);
        watchIv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        watchIv.setPadding(Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 6), Ui.dp(this, 4));
        LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(
                Ui.dp(this, 56), Ui.dp(this, 60));
        wp.rightMargin = Ui.dp(this, Ui.GAP_MD);
        hRow.addView(watchIv, wp);

        // 右：名称 / 状态行 / 元信息
        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);

        heroNameView = Ui.textMediumLh(this, "还没连上手环", Ui.SP_TITLE, Ui.TEXT, Ui.LH_TITLE);
        info.addView(heroNameView);

        LinearLayout sRow = new LinearLayout(this);
        sRow.setOrientation(LinearLayout.HORIZONTAL);
        sRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        sRow.setPadding(0, Ui.dp(this, 4), 0, 0);
        statusDotView = new View(this);
        statusDotView.setBackground(Ui.round(Ui.MUTED, 4, 0, this));   // 8dp 圆 = 半径 4
        LinearLayout.LayoutParams dp = new LinearLayout.LayoutParams(
                Ui.dp(this, 8), Ui.dp(this, 8));
        dp.rightMargin = Ui.dp(this, 6);
        sRow.addView(statusDotView, dp);
        heroStatusView = Ui.textMediumLh(this, "未连接", 12.5f, Ui.MUTED, Ui.LH_BODY);
        sRow.addView(heroStatusView);
        info.addView(sRow);

        heroInfoView = Ui.textLh(this, "在小米运动健康里连上手环", Ui.SP_CAPTION, Ui.MUTED,
                false, Ui.LH_CAPTION);
        heroInfoView.setPadding(0, Ui.dp(this, 3), 0, 0);
        info.addView(heroInfoView);

        hRow.addView(info, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        hero.addView(hRow);

        // 操作区：两枚等高按钮（已连接 = 呼叫手环 + 同步课表；未连接 = 单枚「同步手环课表」）
        hero.addView(Ui.space(this, Ui.GAP_MD));
        heroOpsBox = new LinearLayout(this);
        heroOpsBox.setOrientation(LinearLayout.HORIZONTAL);

        heroPrimaryBtn = Ui.button(this, "把课表存进手机", true, new View.OnClickListener() {
            @Override public void onClick(View v) { manualSync(); }
        });
        heroOpsBox.addView(heroPrimaryBtn, new LinearLayout.LayoutParams(
                0, Ui.dp(this, 38), 1f));

        heroSecondaryBtn = Ui.button(this, "更新课表", false, new View.OnClickListener() {
            @Override public void onClick(View v) { manualSync(); }
        });
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                0, Ui.dp(this, 38), 1f);
        sp.leftMargin = Ui.dp(this, Ui.GAP_SM);
        heroOpsBox.addView(heroSecondaryBtn, sp);

        hero.addView(heroOpsBox);
        return hero;
    }

    // ======================= 设备状态：2 列指标网格（D3）=======================

    /** 一格指标：上=数值（电量用主色 17sp 做锚点），下=标签。 */
    private View metricCell(TextView value, String label) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setGravity(android.view.Gravity.CENTER_VERTICAL);
        c.setPadding(Ui.dp(this, 2), Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10));
        c.addView(value);
        TextView l = Ui.textLh(this, label, Ui.SP_CAPTION, Ui.MUTED, false, Ui.LH_CAPTION);
        l.setPadding(0, Ui.dp(this, 3), 0, 0);
        c.addView(l);
        return c;
    }

    private View hLine() {
        View v = new View(this);
        v.setBackgroundColor(Ui.LINE);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(this, 1))));
        return v;
    }

    private View vLine() {
        View v = new View(this);
        v.setBackgroundColor(Ui.LINE);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                Math.max(1, Ui.dp(this, 1)), LinearLayout.LayoutParams.MATCH_PARENT));
        return v;
    }

    /** 两列一行。 */
    private View metricRow(View a, View b) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, Ui.dp(this, 56), 1f);
        r.addView(a, lp);
        r.addView(vLine());
        r.addView(b, lp);
        return r;
    }

    /** 设备状态卡：删掉重复的「连接」行（状态只从设备卡读），收成 2 列指标网格。 */
    private LinearLayout buildStatusSection() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(Ui.textMediumLh(this, "手环状态", Ui.SP_BODY, Ui.TEXT, Ui.LH_BODY));
        box.addView(Ui.space(this, Ui.GAP_SM));

        LinearLayout card = Ui.card(this);
        // 电量/充电/佩戴/睡眠：SDK 数据面在「小米运动健康+部分机型」环境不开放
        // （NodeApi.query 恒 query failed，2026-11-05 日志实锤），四格恒「—」观感差，
        // 先隐藏只留存储格；等手环端 EV 上报通道（get_battery）打通后恢复。
        mBatteryView = null;
        mChargeView = null;
        mWearView = null;
        mSleepView = null;
        mStorageView = Ui.textMedium(this, "—", 12.5f, Ui.TEXT);

        LinearLayout storageCell = new LinearLayout(this);
        storageCell.setOrientation(LinearLayout.VERTICAL);
        storageCell.setPadding(Ui.dp(this, 2), Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10));
        storageCell.addView(mStorageView);
        TextView sl = Ui.textLh(this, "还能存多少", Ui.SP_CAPTION, Ui.MUTED, false, Ui.LH_CAPTION);
        sl.setPadding(0, Ui.dp(this, 3), 0, 0);
        storageCell.addView(sl);
        card.addView(storageCell, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 56)));
        box.addView(card);
        return box;
    }

    // ======================= 腕聊主操作卡（D5）=======================

    private View buildChatCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(android.view.Gravity.CENTER_VERTICAL);
        card.setPadding(Ui.dp(this, 13), Ui.dp(this, 13), Ui.dp(this, Ui.GAP_MD), Ui.dp(this, 13));
        card.setBackground(Ui.round(Ui.ACCENT_LIGHT, Ui.R_CARD,
                (Ui.ACCENT & 0x00FFFFFF) | 0x38000000, this));
        card.setMinimumHeight(Ui.dp(this, 64));
        card.setClickable(true);
        card.setContentDescription(MessageActivity.CHAT_NAME);
        card.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(BandActivity.this, MessageActivity.class));
            }
        });

        android.widget.FrameLayout icBox = new android.widget.FrameLayout(this);
        icBox.setBackground(Ui.round(Ui.ACCENT, Ui.R_CTRL, 0, this));
        ImageView ic = new ImageView(this);
        ic.setImageResource(R.drawable.ic_tab_message);
        ic.setColorFilter(Ui.ON_ACCENT);
        ic.setPadding(Ui.dp(this, 9), Ui.dp(this, 9), Ui.dp(this, 9), Ui.dp(this, 9));
        icBox.addView(ic, new android.widget.FrameLayout.LayoutParams(
                Ui.dp(this, 38), Ui.dp(this, 38), android.view.Gravity.CENTER));
        LinearLayout.LayoutParams ibp = new LinearLayout.LayoutParams(
                Ui.dp(this, 38), Ui.dp(this, 38));
        ibp.rightMargin = Ui.dp(this, Ui.GAP_MD);
        card.addView(icBox, ibp);

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.addView(Ui.textMediumLh(this, MessageActivity.CHAT_NAME, Ui.SP_SUBTITLE,
                Ui.ACCENT, Ui.LH_SUBTITLE));
        TextView sub = Ui.textLh(this, "和手环聊天", Ui.SP_CAPTION, Ui.MUTED,
                false, Ui.LH_CAPTION);
        sub.setPadding(0, Ui.dp(this, 2), 0, 0);
        info.addView(sub);
        card.addView(info, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        ImageView chev = new ImageView(this);
        chev.setImageResource(R.drawable.ic_chevron_right);
        chev.setColorFilter(Ui.ACCENT);
        card.addView(chev, new LinearLayout.LayoutParams(
                Ui.dp(this, 18), Ui.dp(this, 18)));
        return card;
    }

    // ======================= 2 列工具卡（D5）=======================

    private View toolCell(int iconRes, String title, String sub, final Class<?> target) {
        LinearLayout cell = Ui.card(this);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);

        android.widget.FrameLayout icBox = new android.widget.FrameLayout(this);
        icBox.setBackground(Ui.round(Ui.ACCENT_LIGHT, 10, 0, this));
        ImageView ic = new ImageView(this);
        ic.setImageResource(iconRes);
        ic.setColorFilter(Ui.ACCENT);
        ic.setPadding(Ui.dp(this, 7), Ui.dp(this, 7), Ui.dp(this, 7), Ui.dp(this, 7));
        icBox.addView(ic, new android.widget.FrameLayout.LayoutParams(
                Ui.dp(this, 32), Ui.dp(this, 32), android.view.Gravity.CENTER));
        LinearLayout.LayoutParams ibp = new LinearLayout.LayoutParams(
                Ui.dp(this, 32), Ui.dp(this, 32));
        ibp.rightMargin = Ui.dp(this, Ui.GAP_SM);
        row.addView(icBox, ibp);

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.addView(Ui.textMediumLh(this, title, 12.5f, Ui.TEXT, Ui.LH_BODY));
        TextView s = Ui.textLh(this, sub, Ui.SP_MICRO, Ui.MUTED, false, Ui.LH_MICRO);
        s.setPadding(0, Ui.dp(this, 2), 0, 0);
        info.addView(s);
        row.addView(info, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        cell.addView(row);
        cell.setClickable(true);
        cell.setContentDescription(title);
        cell.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(BandActivity.this, target));
            }
        });
        return cell;
    }

    private View buildToolsGrid() {
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp2.leftMargin = Ui.dp(this, Ui.GAP_SM);
        grid.addView(toolCell(R.drawable.ic_tab_home, "手环首页", "挑模板、调字号",
                HomepageSettingsActivity.class), lp);
        grid.addView(toolCell(R.drawable.ic_timer, "工具箱", "找手机 / 静音",
                ToolboxActivity.class), lp2);
        return grid;
    }

    // ======================= 网页大屏编辑（P1 次级入口）=======================

    /** 很辅助的功能：做成设置行样式、不与主操作争视觉；副行写明「需联网」。
     *  只对「已存进手环」的课表开放——本地新建的表没有设备归属，服务端无法定位。 */
    private View buildCloudRow() {
        LinearLayout card = Ui.card(this);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(Ui.dp(this, 24));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(Ui.textLh(this, "网页大屏编辑", Ui.SP_BODY, Ui.TEXT, false, Ui.LH_BODY));
        cloudValueView = Ui.textLh(this, "需联网 · 仅本设备课表", 11.5f, Ui.MUTED, false, Ui.LH_BODY);
        texts.addView(cloudValueView);
        row.addView(texts, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        ImageView chev = new ImageView(this);
        chev.setImageResource(R.drawable.ic_chevron_right);
        chev.setColorFilter(Ui.MUTED);
        row.addView(chev, new LinearLayout.LayoutParams(
                Ui.dp(this, 16), Ui.dp(this, 16)));

        card.addView(row);
        card.setClickable(true);
        card.setContentDescription("网页大屏编辑");
        card.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openCloudEditor(); }
        });
        return card;
    }

    /** 找「本设备 + 已存入手环」的那张表；找不到返回 null（不猜、不拿本地新建的顶替）。 */
    private ScheduleStore.Schedule findCloudSchedule() {
        String dev = null;
        try { dev = SyncEngine.get(this).currentDeviceId(); } catch (Throwable ignored) { }
        for (ScheduleStore.Schedule s : ScheduleStore.list(this)) {
            if (!s.isSync()) continue;
            if (dev != null && dev.length() > 0
                    && s.deviceId != null && !dev.equals(s.deviceId)) continue;
            return s;
        }
        return null;
    }

    private void openCloudEditor() {
        final ScheduleStore.Schedule s = findCloudSchedule();
        if (s == null) {
            new android.app.AlertDialog.Builder(this)
                    .setTitle("还没有可编辑的课表")
                    .setMessage("网页编辑只支持「已存进手环」的课表。\n请先把手机上的课表存进手环，再来开通。")
                    .setPositiveButton("知道了", null)
                    .show();
            return;
        }
        // 锚点优先用蓝牙 MAC（跨重装不变）；此时若还没探到 MAC，说明手环没连着，
        // 会退化成 deviceId 兜底——但下一次连上手环再点一次，会自动把 watch_key 换成 MAC。
        try {
            if (Stats.watchMac(this).length() == 0) {
                android.widget.Toast.makeText(this,
                        "手环未连接：本次按设备号开通，连上手环再点一次会自动换成蓝牙ID",
                        android.widget.Toast.LENGTH_LONG).show();
            }
        } catch (Throwable ignored) { }
        if (cloudValueView != null) cloudValueView.setText("正在上传…");
        CloudSyncWorker.enableAndPublish(this, s, new CloudSyncWorker.SyncCb() {
            @Override public void on(boolean ok, String msg, final String url, int rev) {
                if (cloudValueView != null) {
                    cloudValueView.setText(ok ? ("已开通 · 云端 rev " + rev) : "上传失败，请检查网络");
                }
                if (!ok) return;
                new android.app.AlertDialog.Builder(BandActivity.this)
                        .setTitle("网页编辑已开通")
                        .setMessage("在电脑浏览器打开下面的链接，即可大屏编辑《" + s.name + "》：\n\n" + url
                                + "\n\n注意：网页上的改动会同步到这台手机；手环仍需你在手机上点一次同步才会变。")
                        .setNeutralButton("允许编辑", new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface d, int w) {
                                allowWebEdit(s, url);
                            }
                        })
                        .setPositiveButton("复制链接", new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface d, int w) {
                                try {
                                    android.content.ClipboardManager cm =
                                            (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                                    cm.setPrimaryClip(android.content.ClipData.newPlainText("网页编辑", url));
                                    android.widget.Toast.makeText(BandActivity.this, "链接已复制",
                                            android.widget.Toast.LENGTH_SHORT).show();
                                } catch (Throwable ignored) { }
                            }
                        })
                        .setNegativeButton("关闭", null)
                        .show();
            }
        });
    }

    /**
     * 开一段 7 天的网页可写窗口。默认只读——用户点这一下，才把写权限放出去。
     * 到期自动收回，不需要任何账号或验证码。
     */
    private void allowWebEdit(final ScheduleStore.Schedule s, final String url) {
        if (s == null || s.guid == null || s.guid.length() == 0) return;
        android.widget.Toast.makeText(this, "正在开启…", android.widget.Toast.LENGTH_SHORT).show();
        CloudApi.edit(this, s.guid, true, 7, new CloudApi.Cb() {
            @Override public void on(int code, String body) {
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (code != 200) {
                            android.widget.Toast.makeText(BandActivity.this, "开启失败，请检查网络后再试",
                                    android.widget.Toast.LENGTH_LONG).show();
                            return;
                        }
                        if (cloudValueView != null) cloudValueView.setText("可网页编辑 · 7 天");
                        try {
                            android.content.ClipboardManager cm =
                                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("网页编辑", url));
                        } catch (Throwable ignored) { }
                        new android.app.AlertDialog.Builder(BandActivity.this)
                                .setTitle("网页编辑已开启 7 天")
                                .setMessage("链接已复制。在电脑浏览器打开即可改课程：\n\n" + url
                                        + "\n\n7 天后自动转回只读；想立刻收回，再点一次「网页大屏编辑」即可。")
                                .setPositiveButton("知道了", null)
                                .show();
                    }
                });
            }
        });
    }

    // ======================= 昵称设置行（D6）=======================

    private View buildNickRow() {
        LinearLayout card = Ui.card(this);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(Ui.dp(this, 24));   // 卡内已有 12dp 上下 padding，合起来 ≥ 44dp 热区

        row.addView(Ui.textLh(this, "手环昵称", Ui.SP_BODY, Ui.TEXT, false, Ui.LH_BODY),
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT));

        nickValueView = Ui.textLh(this, "—", 12.5f, Ui.MUTED, false, Ui.LH_BODY);
        nickValueView.setGravity(android.view.Gravity.END);
        LinearLayout.LayoutParams vp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        vp.leftMargin = Ui.dp(this, Ui.GAP_SM);
        row.addView(nickValueView, vp);

        ImageView chev = new ImageView(this);
        chev.setImageResource(R.drawable.ic_chevron_right);
        chev.setColorFilter(Ui.MUTED);
        row.addView(chev, new LinearLayout.LayoutParams(
                Ui.dp(this, 16), Ui.dp(this, 16)));

        card.addView(row);
        card.setClickable(true);
        card.setContentDescription("编辑手环昵称");
        card.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showNickSheet(); }
        });
        return card;
    }

    /** 昵称编辑底部弹层（展示归展示、编辑归编辑）。 */
    private void showNickSheet() {
        final android.app.Dialog d = new android.app.Dialog(this);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(Ui.round(Ui.CARD, 18, 0, this));
        panel.setPadding(Ui.dp(this, 18), Ui.dp(this, Ui.GAP_LG),
                Ui.dp(this, 18), Ui.dp(this, Ui.GAP_LG));

        panel.addView(Ui.textMediumLh(this, "手环昵称", Ui.SP_SUBTITLE, Ui.TEXT, Ui.LH_SUBTITLE));
        TextView sd = Ui.textLh(this, "显示在手环首页的名字", Ui.SP_CAPTION, Ui.MUTED,
                false, Ui.LH_CAPTION);
        sd.setPadding(0, Ui.dp(this, 3), 0, Ui.dp(this, Ui.GAP_MD));
        panel.addView(sd);

        final EditText input = Ui.editText(this);
        input.setTextSize(14f);
        input.setTextColor(Ui.TEXT);
        input.setHintTextColor(Ui.MUTED);
        input.setHint("请输入昵称");
        String nick = SyncEngine.get(this).nickname;
        if (nick != null && nick.length() > 0) {
            input.setText(nick);
        }
        input.setBackground(Ui.round(Ui.CARD2, Ui.R_CTRL, Ui.LINE, this));
        input.setPadding(Ui.dp(this, Ui.GAP_MD), Ui.dp(this, Ui.GAP_MD),
                Ui.dp(this, Ui.GAP_MD), Ui.dp(this, Ui.GAP_MD));
        panel.addView(input, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        panel.addView(Ui.space(this, Ui.GAP_LG));
        LinearLayout ops = new LinearLayout(this);
        ops.setOrientation(LinearLayout.HORIZONTAL);
        Button cancel = Ui.button(this, "取消", false, new View.OnClickListener() {
            @Override public void onClick(View v) { d.dismiss(); }
        });
        Button ok = Ui.button(this, "保存", true, new View.OnClickListener() {
            @Override public void onClick(View v) {
                d.dismiss();
                saveNick(input.getText().toString().trim());
            }
        });
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                0, Ui.dp(this, Ui.TOUCH_MIN), 1f);
        LinearLayout.LayoutParams bp2 = new LinearLayout.LayoutParams(
                0, Ui.dp(this, Ui.TOUCH_MIN), 1f);
        bp2.leftMargin = Ui.dp(this, Ui.GAP_SM);
        ops.addView(cancel, bp);
        ops.addView(ok, bp2);
        panel.addView(ops);

        d.setContentView(panel);
        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            w.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(android.view.Gravity.BOTTOM);
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            android.view.WindowManager.LayoutParams attrs = w.getAttributes();
            attrs.dimAmount = 0.28f;
            w.setAttributes(attrs);
        }
        d.show();
    }

    // ======================= 未连接引导卡（D8）=======================

    private LinearLayout buildGuideCard() {
        LinearLayout card = Ui.card(this);
        card.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
        card.setPadding(Ui.dp(this, 24), Ui.dp(this, 18), Ui.dp(this, 24), Ui.dp(this, 20));

        ImageView art = new ImageView(this);
        art.setImageResource(R.drawable.ic_tab_watch);
        art.setColorFilter(Ui.MUTED);
        card.addView(art, new LinearLayout.LayoutParams(Ui.dp(this, 64), Ui.dp(this, 64)));

        TextView t = Ui.textMediumLh(this, "还没连上手环呀", Ui.SP_SUBTITLE, Ui.TEXT, Ui.LH_SUBTITLE);
        t.setGravity(android.view.Gravity.CENTER);
        t.setPadding(0, Ui.dp(this, Ui.GAP_MD), 0, 0);
        card.addView(t);

        TextView s = Ui.textLh(this,
                "先在「小米运动健康」里把手环连上，再回来点「把课表存进手机」，课表就进来了。",
                12.5f, Ui.MUTED, false, Ui.LH_BODY);
        s.setGravity(android.view.Gravity.CENTER);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sp.topMargin = Ui.dp(this, Ui.GAP_SM);
        card.addView(s, sp);

        Button go = Ui.button(this, "把课表存进手机", true, new View.OnClickListener() {
            @Override public void onClick(View v) { manualSync(); }
        });
        LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, Ui.TOUCH_MIN));
        gp.topMargin = Ui.dp(this, Ui.GAP_LG);
        card.addView(go, gp);

        // 排障文字链：连不上时它反而更显眼（D7 / R2 —— 常驻入口收进菜单后，这里兜底）
        TextView link = Ui.textLh(this, "连不上？点这里一步一步看", Ui.SP_MICRO, Ui.ACCENT,
                false, Ui.LH_MICRO);
        link.setGravity(android.view.Gravity.CENTER);
        link.setPadding(0, Ui.dp(this, Ui.GAP_MD), 0, 0);
        link.setClickable(true);
        link.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(BandActivity.this, DebugActivity.class));
            }
        });
        card.addView(link);

        // 二级排障：上一步（DebugActivity）答不出"为什么重检无效"时，进深度自检
        TextView diag = Ui.textLh(this, "还是连不上？连接深度自检", Ui.SP_MICRO, Ui.MUTED,
                false, Ui.LH_MICRO);
        diag.setGravity(android.view.Gravity.CENTER);
        diag.setPadding(0, Ui.dp(this, Ui.GAP_SM), 0, 0);
        diag.setClickable(true);
        diag.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(BandActivity.this, SyncDiagActivity.class));
            }
        });
        card.addView(diag);
        return card;
    }

    // ======================= 快捷操作（自首页设备卡迁入）=======================

    /** 从手环拉当前课表写入本地多课表存储（先问课表名，失败用兜底名）。 */
    private void manualSync() {
        final SyncEngine e = SyncEngine.get(this);
        if (!e.hasNode()) {
            flash("手环还没连上，先连一下吧", Ui.WARN);
            return;
        }
        flash("正在从手环里取课表…", Ui.ACCENT);
        e.sendWake("{\"action\":\"export\"}", new SyncEngine.Reply() {
            @Override public void onReply(String json) {
                try {
                    JSONObject o = new JSONObject(json);
                    JSONObject d = o.optJSONObject("data");
                    final org.json.JSONArray sch = (d == null) ? null : d.optJSONArray("schedule");
                    if (sch == null) {
                        flash("手环里还没有课表", Ui.WARN);
                        return;
                    }
                    e.lastExportJson = json;
                    e.listSchedules(new SyncEngine.Reply() {
                        @Override public void onReply(String j2) {
                            String name = "";
                            try {
                                JSONObject o2 = new JSONObject(j2);
                                org.json.JSONArray names = o2.optJSONArray("names");
                                int cur = o2.optInt("current", 0);
                                if (names != null && cur >= 0 && cur < names.length()) {
                                    name = names.optString(cur);
                                }
                            } catch (Throwable ignored) {
                            }
                            ScheduleStore.upsertFromWatch(BandActivity.this,
                                    SyncEngine.get(BandActivity.this).currentDeviceId(),
                                    SyncEngine.get(BandActivity.this).currentDeviceName(), name, sch);
                            flash("课表已经存好 ✓" + (name.length() > 0 ? "（" + name + "）" : ""), Ui.OK);
                        }
                        @Override public void onTimeout(String h) { store(sch); }
                        @Override public void onError(String m) { store(sch); }
                    });
                } catch (Throwable t) {
                    flash("没成功：没读懂手环的回复", Ui.ERR);
                }
            }
            @Override public void onTimeout(String hint) {
                flash("等太久了：" + hint, Ui.WARN);
            }
            @Override public void onError(String msg) {
                flash("没成功：" + msg, Ui.ERR);
            }
        });
    }

    private void store(org.json.JSONArray sch) {
        ScheduleStore.upsertFromWatch(BandActivity.this,
                SyncEngine.get(BandActivity.this).currentDeviceId(),
                SyncEngine.get(BandActivity.this).currentDeviceName(), "", sch);
        flash("课表已经存好 ✓（没看到课表名，先用默认名）", Ui.OK);
    }

    /** 呼叫手环：双通道（① 系统通知卡 + ② EV {@code action=call}），一路断开另一路兜底。 */
    private void callBand() {
        SyncEngine e = SyncEngine.get(this);
        if (!e.hasNode()) {
            flash("手环还没连上，叫不醒它", Ui.WARN);
            return;
        }
        flash("正在呼叫手环…", Ui.ACCENT);
        e.ringBand(new SyncEngine.Cb() {
            @Override public void on(boolean ok, String info) {
                if (ok) {
                    flash("叫到手环啦 ✓（" + info + "）看看手腕吧", Ui.OK);
                } else {
                    flash("呼叫失败：" + info + "。可以到「连不上？」里让手环打开课程表再试", Ui.WARN);
                }
            }
        });
    }

    /** 快速留言：入队，连上后自动补发（与留言页同一份存储）。 */
    private void quickMessage() {
        final EditText input = Ui.editText(this);
        input.setHint("写一条留言给手环…");
        input.setTextSize(14f);
        new android.app.AlertDialog.Builder(this)
                .setTitle("发消息给手环")
                .setView(input)
                .setPositiveButton("发送", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        String text = input.getText().toString().trim();
                        if (text.length() == 0) {
                            return;
                        }
                        MessageActivity.enqueueOutgoing(BandActivity.this, text);
                        flash("留言先存着（连上手环就自动发过去）", Ui.OK);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 四步连接，进度逐行写进结果区。 */
    private void startConnect() {
        final SyncEngine e = SyncEngine.get(this);
        flash("连接中…", Ui.ACCENT);
        e.connect(new SyncEngine.Steps() {
            @Override public void onUpdate(String[] labels, int[] states, String[] details) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < labels.length; i++) {
                    String mark = states[i] == SyncEngine.OK ? "✅"
                            : states[i] == SyncEngine.FAIL ? "❌"
                            : states[i] == SyncEngine.RUNNING ? "⏳" : "·";
                    sb.append(mark).append(' ').append(labels[i]);
                    if (details[i] != null && details[i].length() > 0) {
                        sb.append("：").append(details[i]);
                    }
                    sb.append('\n');
                }
                flash(sb.toString().trim(), Ui.TEXT);
            }
            @Override public void onFinish(boolean ok, String hint) {
                if (ok) {
                    flash("已连接 " + e.deviceName + " · v" + e.versionName
                            + scheduleSetsSuffix(e), Ui.OK);
                    updateHero();
                    refresh();
                } else {
                    flash("还没连上：" + hint + "\n可以点「连不上？」一步一步看", Ui.ERR);
                }
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (Ui.needRecreate(this, lastThemeVersion)) {
            recreate();
            return;
        }
        lastThemeVersion = Ui.themeVersion;
        refresh();
        updateHero();
        SyncEngine e = SyncEngine.get(this);
        if (e.connected()) {
            e.requestBattery();     // 老路径（EV 上报），有结果经状态回调刷新头部
            e.queryDeviceState();   // SDK 直读：电量/连接/充电/佩戴/睡眠
            e.requestSysinfo();     // 手环端要一次存储/型号
            e.refreshBandScheduleCount(); // 刷新手环真实课表套数（顶部「课表 N 套」）
        }
        scheduleAutoDebugIfStuck();
    }

    @Override
    protected void onPause() {
        // 离开页面（含手动进了调试页）就取消待跳，避免在后台突然弹页
        cancelAutoDebug();
        super.onPause();
    }

    // ======================= 未连接自动进排障 =======================

    /**
     * 手环页在未连接时原本只有一句静态提示，用户会「卡着、不知道点哪」。
     * 这里做兜底：停留 1.5 秒仍连不上，就自动打开调试页（四步排查），
     * 让用户至少有一个可操作的地方。
     *
     * 三条收敛条件，避免变成骚扰：
     *   ① 只在仍未连接时跳（期间连上了就不跳）；
     *   ② 同一台机器 2 分钟内只跳一次（从调试页返回不会被立刻弹走）；
     *   ③ 页面不可见时取消（onPause / onDestroy）。
     */
    private void scheduleAutoDebugIfStuck() {
        cancelAutoDebug();
        SyncEngine cur = SyncEngine.get(this);
        if (cur.connected()) return;
        autoDebugTask = new Runnable() {
            @Override public void run() {
                autoDebugTask = null;
                if (isFinishing()) return;
                if (SyncEngine.get(BandActivity.this).connected()) return;
                long now = System.currentTimeMillis();
                if (now - lastAutoJumpAt < AUTO_DEBUG_COOLDOWN_MS) return;
                lastAutoJumpAt = now;
                flash("手环还没连上，先带你去一步步排查", Ui.WARN);
                try {
                    startActivity(new Intent(BandActivity.this, DebugActivity.class));
                } catch (Throwable ignored) {
                }
            }
        };
        autoDebugHandler.postDelayed(autoDebugTask, AUTO_DEBUG_DELAY_MS);
    }

    private void cancelAutoDebug() {
        if (autoDebugTask != null) {
            autoDebugHandler.removeCallbacks(autoDebugTask);
            autoDebugTask = null;
        }
    }

    // ======================= 状态刷新 =======================

    /** 设备主卡按连接状态刷新（名称/状态点/状态行/元信息/操作按钮）。 */
    private void updateHero() {
        SyncEngine e = SyncEngine.get(this);
        boolean on = e.connected();
        if (on) {
            String name = (e.deviceName == null || e.deviceName.length() == 0)
                    ? "手环" : e.deviceName;
            heroNameView.setText(name);
            heroNameView.setTextColor(Ui.TEXT);
            // 状态行：状态点 +「已连接 · 电量 85%」（电量未知则只报「已连接」，绝不给假数据）
            statusDotView.setBackground(Ui.round(Ui.OK, 4, 0, this));
            heroStatusView.setText("已连接" + (e.batteryPercent > 0
                    ? " · 电量 " + e.batteryPercent + "%" : ""));
            heroStatusView.setTextColor(Ui.OK);
            // 元信息独立次行：只报 EV 版本 + 课表套数（电量已上移到状态行/指标网格）
            heroInfoView.setText("手环课程表 " + e.versionName + scheduleSetsSuffix(e));
            heroInfoView.setTextColor(Ui.MUTED);
            // 两枚等高按钮：呼叫手环（主）+ 同步课表（次）
            heroPrimaryBtn.setText("呼叫手环");
            heroPrimaryBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { callBand(); }
            });
            heroSecondaryBtn.setVisibility(View.VISIBLE);
        } else {
            heroNameView.setText("还没连上手环");
            heroNameView.setTextColor(Ui.MUTED);
            statusDotView.setBackground(Ui.round(Ui.MUTED, 4, 0, this));
            heroStatusView.setText("未连接");
            heroStatusView.setTextColor(Ui.MUTED);
            heroInfoView.setText("在小米运动健康里连上手环");
            heroInfoView.setTextColor(Ui.MUTED);
            heroPrimaryBtn.setText("把课表存进手机");
            heroPrimaryBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { manualSync(); }
            });
            heroSecondaryBtn.setVisibility(View.GONE);
        }
        // 未连接：设备状态区整块收起（D8）、配置区收起、引导卡出现
        if (statusSection != null) {
            statusSection.setVisibility(on ? View.VISIBLE : View.GONE);
        }
        if (guideCard != null) {
            guideCard.setVisibility(on ? View.GONE : View.VISIBLE);
        }
        applyConnectionVisibility(on);
        updateStatus();
    }

    /** 课表套数后缀（顶部/连接完成文案共用）：优先手环真实套数（list_schedules 权威值，
     *  由 {@code refreshBandScheduleCount} 刷新），未知时退回本机已存的本设备 sync 套数；
     *  都拿不到则不带后缀 —— 只报「套」，不再显示「节」。
     *  {@code bandScheduleCount >= 0} 是「已知」判据（见 SyncEngine）。 */
    private String scheduleSetsSuffix(SyncEngine e) {
        int n = e.bandScheduleCount;
        if (n < 0) {
            String dev = e.currentDeviceId();
            int local = 0;
            for (ScheduleStore.Schedule s : ScheduleStore.list(this)) {
                if (s.isSync() && (dev == null || dev.length() == 0 || dev.equals(s.deviceId))) {
                    local++;
                }
            }
            n = (local > 0) ? local : -1;
        }
        return (n >= 0) ? (" · 手环里有 " + n + " 份") : "";
    }

    /** 按 SyncEngine 的最新设备状态刷新指标网格。未取到的项一律显示「—」，绝不给假数据。 */
    private void updateStatus() {
        SyncEngine e = SyncEngine.get(this);

        // 四格 view 已隐藏（见 buildStatusSection），判空兜底，恢复时无需改这里
        if (mBatteryView != null) {
            mBatteryView.setText(e.batteryPercent > 0 ? (e.batteryPercent + "%") : "—");
        }

        if (mChargeView != null) {
            if (e.bandChargingKnown) {
                mChargeView.setText(e.bandCharging ? "充电中" : "未充电");
                mChargeView.setTextColor(e.bandCharging ? Ui.ACCENT : Ui.TEXT);
            } else {
                mChargeView.setText("—");
                mChargeView.setTextColor(Ui.TEXT);
            }
        }

        if (mWearView != null) {
            mWearView.setText(e.bandWearingKnown ? (e.bandWearing ? "佩戴中" : "未佩戴") : "—");
            mWearView.setTextColor(Ui.TEXT);
        }

        if (mSleepView != null) {
            if (e.bandSleepingKnown) {
                mSleepView.setText(e.bandSleeping ? "睡眠中" : "清醒");
            } else {
                mSleepView.setText("—");
            }
            mSleepView.setTextColor(Ui.TEXT);
        }

        if (mStorageView != null) {
            mStorageView.setText(e.bandStorageKnown
                    ? (fmtBytes(e.bandAvailStorage) + " 可用 / " + fmtBytes(e.bandTotalStorage))
                    : "—");
        }
    }

    /** 字节数人性化（B / KB / MB / GB）。 */
    private static String fmtBytes(long b) {
        if (b <= 0) return "—";
        if (b >= 1073741824L) return String.format(java.util.Locale.US, "%.2f GB", b / 1073741824.0);
        if (b >= 1048576L) return String.format(java.util.Locale.US, "%.1f MB", b / 1048576.0);
        if (b >= 1024L) return (b / 1024) + " KB";
        return b + " B";
    }

    /** 未连接手环时隐藏「连接后才有意义」的区块（腕聊 / 工具 / 昵称），连上后自动恢复。 */
    private void applyConnectionVisibility(boolean connected) {
        if (cfgBox == null) {
            return;
        }
        cfgBox.setVisibility(connected ? View.VISIBLE : View.GONE);
        // P1：网页编辑只需要「已经存进过手环的课表」，此刻连没连上蓝牙无关；
        // 一张都没有（新用户 / 只在本地建过表）就不显示，避免点了弹出「先存入手环」的空入口。
        if (cloudCard != null) {
            cloudCard.setVisibility(findCloudSchedule() == null ? View.GONE : View.VISIBLE);
        }
    }

    /** 瞬时提示：语义色，2.6s 后自动收起（稳态不占位）。 */
    private void flash(String msg, int color) {
        if (resultView == null) {
            return;
        }
        resultView.setText(msg);
        resultView.setTextColor(color);
        resultView.setVisibility(View.VISIBLE);
        if (flashHide != null) {
            resultView.removeCallbacks(flashHide);
        }
        flashHide = new Runnable() {
            @Override public void run() {
                if (resultView != null) {
                    resultView.setVisibility(View.GONE);
                }
            }
        };
        resultView.postDelayed(flashHide, 2600);
    }

    private void refresh() {
        SyncEngine e = SyncEngine.get(this);
        String nick = e.nickname;
        if (nickValueView != null) {
            nickValueView.setText((nick == null || nick.length() == 0) ? "未设置" : nick);
        }
    }

    /** 保存昵称（底部弹层「保存」按钮）。 */
    private void saveNick(String nick) {
        if (TextUtils.isEmpty(nick)) {
            flash("昵称不能为空", Ui.WARN);
            return;
        }
        if (!SyncEngine.get(this).connected()) {
            flash("手环还没连上：先回首页连一下", Ui.WARN);
            return;
        }
        flash("正在存进手环…", Ui.MUTED);
        SyncEngine.get(this).setNickname(nick, new SyncEngine.Reply() {
            @Override public void onReply(String json) {
                try {
                    JSONObject o = new JSONObject(json);
                    if (o.optBoolean("ok", false)) {
                        SyncEngine.get(BandActivity.this).nickname = (nick == null) ? "" : nick;
                        flash("已保存，手环首页昵称已更新", Ui.OK);
                        refresh();
                    } else {
                        flash("手环说不行：" + o.optString("reason"), Ui.ERR);
                    }
                } catch (Throwable t) {
                    flash("没读懂手环的回复：" + json, Ui.ERR);
                }
            }

            @Override public void onTimeout(String hint) {
                flash(hint, Ui.ERR);
            }

            @Override public void onError(String msg) {
                flash("没存进去：" + msg, Ui.ERR);
            }
        });
    }
}
