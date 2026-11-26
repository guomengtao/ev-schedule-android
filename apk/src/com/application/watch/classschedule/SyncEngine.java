package com.application.watch.classschedule;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.content.Intent;
import android.content.pm.PackageManager;

import com.xiaomi.xms.wearable.Status;
import com.xiaomi.xms.wearable.Wearable;
import com.xiaomi.xms.wearable.auth.Permission;
import com.xiaomi.xms.wearable.message.MessageApi;
import com.xiaomi.xms.wearable.message.OnMessageReceivedListener;
import com.xiaomi.xms.wearable.node.DataItem;
import com.xiaomi.xms.wearable.node.DataQueryResult;
import com.xiaomi.xms.wearable.node.DataSubscribeResult;
import com.xiaomi.xms.wearable.node.Node;
import com.xiaomi.xms.wearable.node.NodeApi;
import com.xiaomi.xms.wearable.node.OnDataChangedListener;
import com.xiaomi.xms.wearable.notify.NotifyApi;
import com.xiaomi.xms.wearable.tasks.OnFailureListener;
import com.xiaomi.xms.wearable.tasks.OnSuccessListener;

import java.nio.charset.Charset;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 同步引擎：把"连上手环 EV 课程表"这件事封装成 4 个可观测的步骤。
 *
 * 顺序是硬规矩：拿 nodeId → 授权 → 注册监听 → 发消息。
 * 没有注册监听就发消息，必然 0 回包（本次踩坑 4）。
 */
public final class SyncEngine {

    public static final int PENDING = 0, RUNNING = 1, OK = 2, FAIL = 3;

    /** 小米运动健康历代包名，按优先级。现网国内版是 com.mi.health（实测 3.59.1）。 */
    public static final String[] MI_HEALTH_PACKAGES = {
        "com.mi.health", "com.xiaomi.wearable", "com.xiaomi.hm.health", "com.xiaomi.health"
    };
    public static final String XMS_SERVICE_ACTION = "com.xiaomi.wearable.XMS_WEARABLE_SERVICE";

    /** L1：包是否安装。返回命中的包名；null 才是真的没装。 */
    public static String installedMiHealth(Context c) {
        PackageManager pm = c.getPackageManager();
        for (int i = 0; i < MI_HEALTH_PACKAGES.length; i++) {
            try {
                pm.getPackageInfo(MI_HEALTH_PACKAGES[i], 0);
                return MI_HEALTH_PACKAGES[i];
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** L3：该包是否声明了穿戴服务。 */
    public static boolean serviceDeclared(Context c, String pkg) {
        try {
            Intent i = new Intent(XMS_SERVICE_ACTION).setPackage(pkg);
            return c.getPackageManager().resolveService(i, 0) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 分层结论：只有 L1 查不到包，才允许说「未安装」；其余一律归为服务不可用。 */
    public static String serviceDiagnosis(Context c) {
        String pkg = installedMiHealth(c);
        if (pkg == null) {
            return "还没装小米运动健康";
        }
        return "小米运动健康已装好，但手环没回应。打开它，再点一次；还不行就用兑换码";
    }

    public interface Steps {
        void onUpdate(String[] labels, int[] states, String[] details);
        void onFinish(boolean ok, String hint);
    }

    public interface Reply {
        void onReply(String json);
        void onTimeout(String hint);
        void onError(String msg);

        /**
         * 可选回调：手环端没响应，正在拉起手环 EV 并等待它冷启动。
         * 冷启动可能要好几秒（最多重试 3 次），界面可借此给出「正在唤醒手环」提示，
         * 避免用户以为点了没反应。默认空实现，旧调用方无需改动。
         */
        default void onWaking() { }
    }

    public interface Cb {
        void on(boolean ok, String msg);
    }

    /**
     * 无人认领的消息（手环主动 push）：当没有正在等待回包的请求时，
     * 不再直接丢弃，而是交给观察者处理（例如留言提醒）。
     */
    public interface Observer {
        void onMessage(String json);
    }

    private static SyncEngine inst;

    public static synchronized SyncEngine get(Context c) {
        if (inst == null) {
            inst = new SyncEngine(c.getApplicationContext());
        }
        return inst;
    }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private MessageApi api;
    private String nodeId;
    private boolean listening;
    private Reply pending;
    private Runnable timeoutTask;
    // 串行化发送队列：同一时刻只允许一个请求在途（pending 非空），后续请求排队而非覆盖 pending。
    // 真机踩坑：连接流程的 ping 在途时 cacheDeviceId() 发 get_device_id，后者覆盖了 pending，
    // 手环先回的 ping 回包被错发给 get_device_id 的 callback（action 不匹配）→ deviceId 恒空。
    private final java.util.ArrayDeque<Runnable> sendQueue = new java.util.ArrayDeque<Runnable>();

    /** 最近一次成功同步到的手环信息 */
    public String deviceName = "";
    public String nickname = "";
    public String versionName = "";
    public int versionCode = 0;
    public int courseCount = 0;
    public String lastExportJson;

    /** 手环真实设备 ID（多设备隔离路由键）。连接成功后由 cacheDeviceId() 异步填充，
     *  来源 get_device_id 回包；拿不到时留空，ScheduleStore 侧退化为 "legacy-unknown"。 */
    public String watchDeviceId = "";
    public String watchDeviceId4 = "";
    public boolean watchDeviceFallback = false;

    // ======================= 多设备（多手环）支持 =======================
    // 一个账号下可能同时连着多台手环（如手环 + 手表），getConnectedNodes() 会返回多台。
    // 老代码直接取 nodes.get(0) → 多设备用户会连错机器。这里改成：记住上次选择；没记住就问用户。

    /** 设置项存储（与 SyncService 共用同一个文件） */
    public static final String PREFS = "ev_settings";
    /** 记住的手环 nodeId */
    public static final String KEY_PREFERRED_NODE = "preferred_node";

    public static final class DeviceInfo {
        public final String id;
        public final String name;

        DeviceInfo(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    /** 发现多台设备时交给 UI 选择；未注册则退回"取第一台"的旧行为 */
    public interface NodeChooser {
        void onNeedChoose(List<DeviceInfo> devices, String preferredId);
    }

    private NodeChooser chooser;
    private List<DeviceInfo> pendingDevices;
    private Steps pendingSteps;
    private String[] pendingLabels, pendingDetails;
    private int[] pendingStates;

    // 埋点统计：本次连接第一个失败步（1-4，0=没失败）与详情，供 Stats.connectEnd 落盘
    private int failStep;
    private String failDetail = "";

    public void setNodeChooser(NodeChooser c) {
        chooser = c;
    }

    public List<DeviceInfo> pendingDevices() {
        return pendingDevices;
    }

    public String preferredNodeId() {
        try {
            return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_PREFERRED_NODE, "");
        } catch (Throwable t) {
            return "";
        }
    }

    public void setPreferredNodeId(String id) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_PREFERRED_NODE, id == null ? "" : id).apply();
        } catch (Throwable ignored) {
        }
    }

    /** 用户在 UI 里选好了设备：记住它并继续连接流程 */
    public void chooseNode(String id) {
        if (pendingDevices == null || id == null) {
            return;
        }
        DeviceInfo hit = null;
        for (int i = 0; i < pendingDevices.size(); i++) {
            if (id.equals(pendingDevices.get(i).id)) {
                hit = pendingDevices.get(i);
                break;
            }
        }
        if (hit == null) {
            return;
        }
        Steps s = pendingSteps;
        String[] labels = pendingLabels, details = pendingDetails;
        int[] states = pendingStates;
        pendingDevices = null;
        pendingSteps = null;
        if (s == null || labels == null || states == null || details == null) {
            return;
        }
        setPreferredNodeId(hit.id);
        useNode(hit, "上次就是这台", s, labels, states, details);
    }

    /** 落定一台设备，进入第 3 步（授权） */
    private void useNode(DeviceInfo d, String note, Steps s,
                         String[] labels, int[] states, String[] details) {
        nodeId = d.id;
        deviceName = d.name;
        states[1] = OK;
        details[1] = d.name + (note == null ? "" : "  " + note);
        emit(s, labels, states, details);
        stepPerm(s, labels, states, details);
    }

    private SyncEngine(Context c) {
        ctx = c;
        try {
            api = Wearable.getMessageApi(c);
        } catch (Throwable t) {
            api = null;
        }
    }

    public boolean sdkReady() { return api != null; }

    /** 重新取 SDK 门面：api 不能是构造时的一次性快照，否则服务后来恢复了也永远报没装。 */
    public void rebind() {
        try {
            api = Wearable.getMessageApi(ctx);
        } catch (Throwable t) {
            api = null;
        }
    }

    /** 四步共用的超时层：穿戴 SDK 的回调可能永不触发，绝不让 UI 无限停在 RUNNING。 */
    private Cb withTimeout(final Cb cb, final long ms, final String fallback) {
        final boolean[] done = {false};
        final Runnable timeout = new Runnable() {
            @Override public void run() {
                if (!done[0]) {
                    done[0] = true;
                    cb.on(false, fallback);
                }
            }
        };
        main.postDelayed(timeout, ms);
        return new Cb() {
            @Override public void on(boolean ok, String msg) {
                if (done[0]) return;
                done[0] = true;
                main.removeCallbacks(timeout);
                cb.on(ok, msg);
            }
        };
    }
    public boolean hasNode() { return nodeId != null; }
    public String getNodeId() { return nodeId; }

    /** 当前连接手环的真实设备 ID（多设备强隔离路由键）；空 = 还没取到 / 手环版本过低 */
    public String currentDeviceId() { return watchDeviceId == null ? "" : watchDeviceId; }

    /** 当前连接手环的展示名（如「小米手环 10 Pro」） */
    public String currentDeviceName() { return deviceName == null ? "" : deviceName; }
    public boolean connected() { return hasNode() && versionName.length() > 0; }

    private final OnMessageReceivedListener rx = new OnMessageReceivedListener() {
        @Override
        public void onMessageReceived(String from, byte[] message) {
            final String text = (message == null) ? "" : new String(message, Charset.forName("UTF-8"));
            main.post(new Runnable() {
                @Override public void run() {
                    // ⚠️ 手环主动 push（cmd / chat / chat_read）即使在途请求（pending != null）也绝不能当回包吞掉：
                    //    手机侧恰有请求在飞（课表同步 / 留言发送等，各占 6 秒窗口）时，
                    //    手环点「找手机」会石沉大海 —— 2026-10-04 真机实测：消息到达 8 次、cmd 执行 0 次。
                    //    chat_read（P2 已读回执）同理：它是手环「看见了」的通知，不是任何请求的回包，
                    //    若被 pending 吞掉，用户会看到「消息明明读了却一直显示已送达」。
                    boolean unsolicited = false;
                    try {
                        org.json.JSONObject o = new org.json.JSONObject(text);
                        String a = o.optString("action", "");
                        unsolicited = "cmd".equals(a) || "chat".equals(a) || "chat_read".equals(a)
                                || "typing".equals(a);
                    } catch (Throwable ignored) {
                    }
                    android.util.Log.i("EVSync", "rx: " + text);
                    if (!unsolicited) {
                        if (timeoutTask != null) {
                            main.removeCallbacks(timeoutTask);
                            timeoutTask = null;
                        }
                        Reply r = pending;
                        pending = null;
                        if (r != null) {
                            r.onReply(text);
                            pumpNext(); // 回包已消费，放行队列里的下一个请求
                            return;
                        }
                        // 没有待回包的请求 → 这是手环主动 push，交观察者处理（不再静默丢弃）
                        if (observer != null) {
                            try {
                                observer.onMessage(text);
                            } catch (Throwable ignored) {
                            }
                        }
                        // 消息投递追踪：收到来自后台的推送时，自动回 ACK
                        ackIfNeeded(text);
                        pumpNext();
                        return;
                    }
                    // 主动 push：pending 与超时保持原状（真正的回包仍会按期到来），只投观察者
                    if (observer != null) {
                        try {
                            observer.onMessage(text);
                        } catch (Throwable ignored) {
                        }
                    }
                    ackIfNeeded(text);
                    // 应用层回执：让手环能「确证」手机在线（此前手环→手机方向无 ACK，手环只能盲发）
                    sendRxAck(text);
                }
            });
        }
    };

    /** 手环主动 push（chat / cmd）收到后，回一条应用层回执 rx_ack。
     *  手环端 app.ux 收到后记「手机最后在线时间」，留言板据此显示手机在线状态。 */
    private void sendRxAck(String text) {
        try {
            org.json.JSONObject o = new org.json.JSONObject(text);
            String a = o.optString("action", "");
            if (!"chat".equals(a) && !"cmd".equals(a)) {
                return;
            }
            org.json.JSONObject ack = new org.json.JSONObject();
            ack.put("action", "rx_ack");
            ack.put("refAction", a);
            ack.put("refId", o.optString("id", ""));
            ack.put("ts", System.currentTimeMillis());
            sendFireAndForget(ack.toString());
        } catch (Throwable ignored) {
        }
    }

    /** 直接发送、不进队列、不等回包（用于回执类报文，绝不能占用 pending / 超时窗口） */
    private void sendFireAndForget(String json) {
        try {
            if (api == null || nodeId == null) {
                return;
            }
            ensureListener();
            api.sendMessage(nodeId, json.getBytes(Charset.forName("UTF-8")));
        } catch (Throwable ignored) {
        }
    }

    /** 对外暴露的「无状态发送」：用于 typing 这类高频状态报文 —— 绝不占用 pending / 6s 超时窗口，
     *  也不会与课表同步/留言发送抢唯一的在途槽位（否则输入态会把真正的请求回包挤掉）。 */
    public void sendStateless(String json) {
        sendFireAndForget(json);
    }

    /** 如果消息体含 messageId，则回 ACK 到后台用于投递追踪 */
    private void ackIfNeeded(String text) {
        try {
            if (text == null || text.isEmpty()) {
                return;
            }
            org.json.JSONObject msg = new org.json.JSONObject(text);
            String messageId = msg.optString("messageId", null);
            if (messageId == null || messageId.isEmpty()) {
                return;
            }
            org.json.JSONObject ack = new org.json.JSONObject();
            ack.put("messageId", messageId);
            ack.put("deviceId", nodeId != null ? nodeId : "");
            Net.postJson(Net.BASE + "/api/notify/ack", ack.toString(), null);
        } catch (Throwable ignored) {
        }
    }

    private Observer observer;

    /** 注册/清除「手环主动消息」观察者（传 null 清除） */
    public void setObserver(Observer o) {
        observer = o;
    }

    private void ensureListener() {
        if (api == null || nodeId == null || listening) {
            return;
        }
        try {
            api.addListener(nodeId, rx).addOnSuccessListener(new OnSuccessListener<Void>() {
                @Override public void onSuccess(Void v) {
                    listening = true;
                    // 使用统计 P0：连接一就绪就异步探一次 MAC。
                    // 放在这里而不是只放 cacheDeviceId 里，是因为后者在 get_device_id
                    // 回包失败/超时时会提前 return，MAC 探测永远轮不到（线上 0 命中根因）。
                    // 异步 + 只读系统 bonding 列表，不扫描、不弹窗、不拖慢连接流程。
                    Stats.probeWatchMacAsync(ctx, nodeId);
                    cacheDeviceId(); // 监听就绪后再取真实设备 ID，保证回包能收到
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** 发一条报文，等待回包（6 秒无回应判超时）。
     *  串行化：若已有请求在途（pending 非空），新请求排队等待而非覆盖，杜绝回包错配。 */
    public void send(final String json, final Reply cb) {
        if (api == null) {
            cb.onError(serviceDiagnosis(ctx));
            return;
        }
        if (nodeId == null) {
            cb.onError("还没有选中设备，请先完成连接");
            return;
        }
        Runnable task = new Runnable() {
            @Override public void run() { doSend(json, cb); }
        };
        if (pending != null) {
            sendQueue.addLast(task);
        } else {
            task.run();
        }
    }

    /** 真正的发送（仅在 pending 为空时调用） */
    private void doSend(String json, final Reply cb) {
        lastSendAt = System.currentTimeMillis();
        ensureListener();
        pending = cb;
        timeoutTask = new Runnable() {
            @Override public void run() {
                timeoutTask = null;
                pending = null;
                cb.onTimeout("手环没有回应。请先在手表上打开一次「EV 课程表」，然后重试。");
                pumpNext();
            }
        };
        main.postDelayed(timeoutTask, 6000);
        try {
            api.sendMessage(nodeId, json.getBytes(Charset.forName("UTF-8")))
                    .addOnSuccessListener(new OnSuccessListener<Void>() {
                        @Override public void onSuccess(Void v) { /* 受理 != 送达 */ }
                    })
                    .addOnFailureListener(new OnFailureListener() {
                        @Override public void onFailure(Exception e) {
                            if (timeoutTask != null) {
                                main.removeCallbacks(timeoutTask);
                                timeoutTask = null;
                            }
                            pending = null;
                            cb.onError(humanize(e));
                            pumpNext();
                        }
                    });
        } catch (Throwable t) {
            if (timeoutTask != null) {
                main.removeCallbacks(timeoutTask);
                timeoutTask = null;
            }
            pending = null;
            cb.onError(humanize(t));
            pumpNext();
        }
    }

    /** 放行发送队列里的下一个请求（仅在无在途请求时） */
    private void pumpNext() {
        if (pending != null || sendQueue.isEmpty()) {
            return;
        }
        Runnable next = sendQueue.pollFirst();
        if (next != null) {
            next.run();
        }
    }

    public void ping(Reply cb) {
        send("{\"action\":\"ping\"}", cb);
    }

    public void export(Reply cb) {
        send("{\"action\":\"export\"}", cb);
    }

    /**
     * 导出授权状态（只读）：手环端 SYNC_ACCESS.auth = explicit（≥1.7.96），须显式传 scopes。
     * 回包 data.auth = {status, displayStatus, isActivated, isPermanent, isExpired, isTrial,
     * remainingDays, expireAt, expireText, text}；旧版手环无此字段（消费方按 UNKNOWN 处理）。
     */
    public void exportAuth(Reply cb) {
        send("{\"action\":\"export\",\"scopes\":[\"auth\"]}", cb);
    }

    /** 请求课程表清单（多课程表导出前置）：回包 {ok,action:"list_schedules",names:[...],current:N}
     *  ⭐ 任何调用方拿到结果都会顺手缓存「手环真实清单」，供课程表管理页按真实套数渲染。 */
    public void listSchedules(final Reply cb) {
        send("{\"action\":\"list_schedules\"}", new Reply() {
            @Override public void onReply(String json) {
                cacheBandList(json);
                cb.onReply(json);
            }
            @Override public void onTimeout(String hint) { cb.onTimeout(hint); }
            @Override public void onError(String msg) { cb.onError(msg); }
        });
    }

    private void cacheBandList(String json) {
        try {
            org.json.JSONObject o = new org.json.JSONObject(json);
            org.json.JSONArray names = o.optJSONArray("names");
            if (names == null) {
                return;
            }
            bandScheduleCount = names.length();
            bandScheduleNames = new String[names.length()];
            for (int i = 0; i < names.length(); i++) {
                bandScheduleNames[i] = names.optString(i);
            }
            bandCurrent = o.optInt("current", -1);
        } catch (Throwable ignored) {
        }
        notifyStatus();
    }

    /** 导出指定第 index 套课程表（index 对应 allCourses_<index>） */
    public void exportSchedule(int index, Reply cb) {
        send("{\"action\":\"export\",\"scheduleIndex\":" + index + "}", cb);
    }

    /**
     * 索取手环设备ID（APK 侧拿不到）：回包 {ok,action:"get_device_id",deviceId,deviceId4,fallback}
     *
     * 📱 A4：取到后立刻缓存到 {@link Stats}（幂等，不改动调用方语义）。
     * 为什么在这里缓存而不是让调用方自己存：这是**唯一**能拿到手环真实 deviceId 的入口，
     * 而它是「这台手机 ↔ 这只手环」的合并钥匙（与激活用的同一个 deviceId），
     * 后续每次埋点上报都要用，不能只在激活页临时用一次就丢。
     */
    public void getDeviceId(Reply cb) {
        final Reply outer = (cb != null) ? cb : new Reply() {
            @Override public void onReply(String json) { }
            @Override public void onTimeout(String hint) { }
            @Override public void onError(String msg) { }
        };
        send("{\"action\":\"get_device_id\"}", new Reply() {
            @Override public void onReply(String json) {
                try {
                    Stats.cacheWatchDeviceId(ctx, json, nodeId);
                } catch (Throwable ignored) {
                }
                outer.onReply(json);
            }
            @Override public void onTimeout(String hint) {
                outer.onTimeout(hint);
            }
            @Override public void onError(String msg) {
                outer.onError(msg);
            }
        });
    }

    /** 连接落定后取手环真实设备 ID 并缓存；拿到后把升级前遗留的 legacy-unknown 课表
     *  升级归位到本设备（pullMissingFromWatch 以真实 deviceId 触发一次兼容迁移）。 */
    private void cacheDeviceId() {
        if (nodeId == null) {
            return;
        }
        android.util.Log.d("EVProbe", "cacheDeviceId: send get_device_id (nodeId=" + nodeId + ")");
        getDeviceId(new Reply() {
            @Override public void onReply(String json) {
                android.util.Log.d("EVProbe", "cacheDeviceId reply: " + json);
                try {
                    org.json.JSONObject o = new org.json.JSONObject(json);
                    if (o.optBoolean("ok", false) && "get_device_id".equals(o.optString("action"))) {
                        watchDeviceId = o.optString("deviceId");
                        watchDeviceId4 = o.optString("deviceId4");
                        watchDeviceFallback = o.optBoolean("fallback", false);
                        ScheduleStore.migrateLegacyToDevice(ctx, watchDeviceId, deviceName); // 老数据归位
                        pullMissingFromWatch(ctx); // deviceId 已就位：把 legacy-unknown 记录升级
                    }
                } catch (Throwable ignored) {
                }
            }
            @Override public void onTimeout(String h) { android.util.Log.d("EVProbe", "cacheDeviceId timeout: " + h); }
            @Override public void onError(String m) { android.util.Log.d("EVProbe", "cacheDeviceId error: " + m); }
        });
    }

    /** 一键激活：把后端换来的 18 位激活码交给手环本地校验并落库 */
    public void activate(String code18, Reply cb) {
        send("{\"action\":\"activate\",\"code\":" + quote(code18) + "}", cb);
    }

    public void setNickname(String nick, Reply cb) {
        send("{\"action\":\"update_settings\",\"payload\":{\"nickname\":" + quote(nick) + "}}", cb);
    }

    public static String quote(String s) {
        if (s == null) {
            return "\"\"";
        }
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.append('"').toString();
    }

    // ======================= 前台保活心跳 =======================
    // 手环上的 EV 快应用闲置一会儿就会退出（症状：首页连得好好的，切到别的页操作就无回应）。
    // App 在前台期间每 60s 静默 ping 一次保活；ping 超时说明 EV 退了，悄悄拉起它，
    // 下一轮心跳自然恢复。全程无 UI、不改连接状态；有操作在途或 30s 内有真实收发时跳过，
    // 避免单 pending 槽位被心跳顶掉用户操作的回包。
    private static final long KEEPALIVE_MS = 60 * 1000;
    private long lastSendAt;
    private Runnable keepaliveTick;
    private boolean keepaliveOn;

    /** App 进前台时调用（EvApp 生命周期钩子）；重复调用安全。 */
    public void startKeepalive() {
        if (keepaliveOn) {
            return;
        }
        keepaliveOn = true;
        scheduleKeepalive(KEEPALIVE_MS);
    }

    /** App 退到后台时调用：心跳停止，留言接收交给常驻服务观察者。 */
    public void stopKeepalive() {
        keepaliveOn = false;
        if (keepaliveTick != null) {
            main.removeCallbacks(keepaliveTick);
            keepaliveTick = null;
        }
    }

    private void scheduleKeepalive(long delay) {
        if (!keepaliveOn) {
            return;
        }
        if (keepaliveTick != null) {
            main.removeCallbacks(keepaliveTick);
        }
        keepaliveTick = new Runnable() {
            @Override public void run() {
                keepaliveTick = null;
                if (!keepaliveOn) {
                    return;
                }
                boolean idle = (System.currentTimeMillis() - lastSendAt) > 30 * 1000;
                if (!connected()) {
                    // 离线自愈：心跳发现没连上（或连接中断）→ 自动重连一轮
                    android.util.Log.d("EVProbe", "keepalive: offline → autoReconnect");
                    autoReconnect();
                } else if (nodeId != null && pending == null && idle) {
                    // P4/A5（§7.1 遗留 #2）：空闲时补拿手环真实 deviceId —— 从未拿到过、
                    // 或换了手环（nodeId 与缓存不同）时借这次心跳的空闲窗口发一次
                    // get_device_id（不占用户操作：pending==null 才会走到这）。
                    if (Stats.needsDeviceIdRefresh(ctx, nodeId)) {
                        android.util.Log.d("EVProbe", "keepalive: refresh deviceId");
                        getDeviceId(new Reply() {
                            @Override public void onReply(String json) { }
                            @Override public void onTimeout(String hint) {
                                // 与 ping 分支同款自愈：EV 没回应多半是退了，拉起来，
                                // 下一轮心跳自然能刷新成功
                                android.util.Log.d("EVProbe", "keepalive: deviceId 无回应，拉起");
                                wakeUpPeer();
                            }
                            @Override public void onError(String msg) {
                                // 同上：EV 退出后 sendMessage 也可能【立即失败】而非超时，
                                // 这条路径不补拉起的话，保活会在最需要时失灵
                                android.util.Log.d("EVProbe", "keepalive: deviceId 失败，拉起");
                                wakeUpPeer();
                            }
                        });
                    } else {
                        android.util.Log.d("EVProbe", "keepalive: ping");
                        ping(new Reply() {
                            @Override public void onReply(String json) { /* 通道活着，什么都不做 */ }
                            @Override public void onTimeout(String hint) {
                                android.util.Log.d("EVProbe", "keepalive: EV 无回应，拉起");
                                wakeUpPeer();
                            }
                            @Override public void onError(String msg) {
                                // 早期这里静默放过 → EV 一退出、通道没建立时就再没人拉起它，
                                // 保活形同虚设。现在超时/立即失败都走同一条自愈。
                                android.util.Log.d("EVProbe", "keepalive: ping 失败，拉起");
                                wakeUpPeer();
                            }
                        });
                    }
                } else {
                    android.util.Log.d("EVProbe", "keepalive: skip("
                            + (nodeId == null ? "未连接" : pending != null ? "操作在途" : "刚有收发") + ")");
                }
                scheduleKeepalive(KEEPALIVE_MS);
            }
        };
        main.postDelayed(keepaliveTick, delay);
    }

    // ======================= 状态条回调 + 离线自动重连 =======================
    // 多监听：ConnectionBar 与各页面的回调共存（弱引用持有，页面销毁自动失效不泄漏）。
    private final java.util.List<java.lang.ref.WeakReference<Runnable>> statusCbs =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private boolean autoRetryRunning;
    private volatile String connectProgress = "";
    /** 手环上真实的课程表套数（list_schedules 的 names.length；-1=未知）。 */
    public int bandScheduleCount = -1;
    /** 手环上真实的课程表名字清单（null=未知）；bandCurrent = 手环当前激活的下标 */
    public String[] bandScheduleNames = null;
    public int bandCurrent = -1;
    private boolean pullingMissing = false;
    private int pulledCount = 0;
    private int pullFailCount = 0;

    /** 自动补齐的进度回调（仅注册方收到，主线程回调）；给「课程表」Tab 做加载/成功/失败提示用 */
    public interface PullCallback {
        /** 开始拉取 */
        void onStart();
        /** 结束：pulled=本次成功入库套数，failed=超时/失败项数（0 = 全部顺利或本机已齐） */
        void onDone(int pulled, int failed);
    }

    private volatile PullCallback pullCb = null;

    /** 是否正在自动补齐（UI 显示加载态用） */
    public boolean isPullingMissing() { return pullingMissing; }

    /** 注册状态刷新回调；连接进度 / 心跳 / 套数刷新都会触发（主线程）。重复注册会重复回调。 */
    public void addStatusCallback(Runnable r) {
        if (r != null) {
            statusCbs.add(new java.lang.ref.WeakReference<>(r));
        }
        notifyStatus();
    }

    public void removeStatusCallback(Runnable r) {
        for (java.lang.ref.WeakReference<Runnable> wr : statusCbs) {
            if (r.equals(wr.get())) {
                statusCbs.remove(wr);
                break;
            }
        }
    }

    private void notifyStatus() {
        main.post(new Runnable() {
            @Override public void run() {
                for (java.lang.ref.WeakReference<Runnable> wr : statusCbs) {
                    Runnable r = wr.get();
                    if (r == null) {
                        statusCbs.remove(wr); // 页面已销毁，顺手清掉
                        continue;
                    }
                    try {
                        r.run();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    /** 离线时自动重连一轮。四步连接内层已带「自动拉起 EV ×3」，外层不再叠次数——
     *  一轮失败后状态条转「去连接调试」，心跳每 60s 会自动再触发新一轮。单例锁防多页面打架。
     *  重连成功后与首页一样：顺手把手环课表拉回本地保存。 */
    public void autoReconnect() {
        if (autoRetryRunning || connected()) {
            return;
        }
        autoRetryRunning = true;
        notifyStatus();
        connect(new Steps() {
            @Override public void onUpdate(String[] labels, int[] st, String[] details) {
                notifyStatus();
            }
            @Override public void onFinish(boolean ok, String hint) {
                autoRetryRunning = false;
                if (ok) {
                    pullAndStore(ctx);
                    requestBattery(); // EV 支持就显示电量，不支持静默
                }
                notifyStatus();
            }
        });
    }

    /** 状态条用：是否正处于自动重连中。 */
    public boolean autoRetryRunning() {
        return autoRetryRunning;
    }

    /** 状态条用：最近一次连接进度文案（如「连接中（2/4）：查找已连接设备」）。 */
    public String connectProgress() {
        return connectProgress;
    }

    /** 连接成功后把手环当前课表拉回本地保存（与首页连接成功后的动作一致）。
     *  静默版：结果只刷新状态回调，不弹 UI。 */
    public void pullAndStore(final Context c) {
        export(new Reply() {
            @Override public void onReply(String json) {
                try {
                    org.json.JSONObject o = new org.json.JSONObject(json);
                    org.json.JSONObject d = o.optJSONObject("data");
                    final org.json.JSONArray sch = (d == null) ? null : d.optJSONArray("schedule");
                    if (sch == null) {
                        notifyStatus();
                        return;
                    }
                    lastExportJson = json;
                    listSchedules(new Reply() {
                        @Override public void onReply(String j2) {
                            String name = "";
                            try {
                                org.json.JSONObject o2 = new org.json.JSONObject(j2);
                                org.json.JSONArray names = o2.optJSONArray("names");
                                int cur = o2.optInt("current", 0);
                                if (names != null && cur >= 0 && cur < names.length()) {
                                    name = names.optString(cur);
                                }
                                if (names != null) {
                                    bandScheduleCount = names.length(); // 手环真实套数
                                }
                            } catch (Throwable ignored) {
                            }
                            ScheduleStore.upsertFromWatch(c, currentDeviceId(), currentDeviceName(), name, sch);
                            notifyStatus();
                        }
                        @Override public void onTimeout(String h) { storeQuietly(c, sch); }
                        @Override public void onError(String m) { storeQuietly(c, sch); }
                    });
                } catch (Throwable t) {
                    notifyStatus();
                }
            }
            @Override public void onTimeout(String hint) { notifyStatus(); }
            @Override public void onError(String msg) { notifyStatus(); }
        });
    }

    /** 自动把「手环上有、本机还没有」的课表读到本机（按清单下标逐个 export → 入库）。
     *  全部标记为 source=sync，归属「手环课表」组；静默执行，单例锁防重复跑。 */
    public void pullMissingFromWatch(final Context c) {
        pullMissingFromWatch(c, null);
    }

    /** 同上，带进度回调（onStart/onDone 均在主线程；cb 只保留最近一次注册的）。 */
    public void pullMissingFromWatch(final Context c, final PullCallback cb) {
        if (nodeId == null || bandScheduleNames == null || pullingMissing) {
            return;
        }
        pullingMissing = true;
        pulledCount = 0;
        pullFailCount = 0;
        pullCb = cb;
        if (cb != null) {
            main.post(new Runnable() {
                @Override public void run() {
                    try { cb.onStart(); } catch (Throwable ignored) { }
                }
            });
        }
        pullNextMissing(c, 0);
    }

    private void pullNextMissing(final Context c, final int i) {
        if (i >= bandScheduleNames.length) {
            pullingMissing = false;
            final PullCallback cb = pullCb;
            pullCb = null;
            final int pulled = pulledCount;
            final int failed = pullFailCount;
            // ⚠️ 只在真的拉到课表时才 notify：否则「通知 → 回调 → 再补齐（瞬间完成）」会
            // 形成主线程死循环，界面直接卡死、所有按钮失灵。
            if (pulledCount > 0) {
                notifyStatus();
            }
            if (cb != null) {
                main.post(new Runnable() {
                    @Override public void run() {
                        try { cb.onDone(pulled, failed); } catch (Throwable ignored) { }
                    }
                });
            }
            return;
        }
        final String name = bandScheduleNames[i];
        if (ScheduleStore.findByDeviceName(c, currentDeviceId(), name) != null) { // 本机已有（按设备），跳过
            pullNextMissing(c, i + 1);
            return;
        }
        exportSchedule(i, new Reply() {
            @Override public void onReply(String json) {
                try {
                    org.json.JSONObject o = new org.json.JSONObject(json);
                    org.json.JSONObject d = o.optJSONObject("data");
                    org.json.JSONArray sch = (d == null) ? null : d.optJSONArray("schedule");
                    if (sch != null) {
                        ScheduleStore.upsertFromWatch(c, currentDeviceId(), currentDeviceName(), name, sch);
                        pulledCount++;
                    }
                } catch (Throwable ignored) {
                }
                pullNextMissing(c, i + 1);
            }
            @Override public void onTimeout(String hint) { pullFailCount++; pullNextMissing(c, i + 1); }
            @Override public void onError(String msg) { pullFailCount++; pullNextMissing(c, i + 1); }
        });
    }

    /** 手环电量（0=未知）。两路来源：① 小米穿戴 SDK {@link NodeApi#query} 直读（首选）；
     *  ② 手环侧 EV 上报 {@code action=get_battery}（老路径，EV 暂不支持 → 静默）。 */
    public int batteryPercent = 0;
    public int batteryDays = 0;

    // ======================= 设备状态（小米穿戴 SDK 直读，见手机读取手环能力分析）=======================
    // query 支持：连接 / 电量 / 充电 / 佩戴 / 睡眠 5 项；subscribe 只支持后 4 项中的连接/充电/佩戴/睡眠
    //（电量不可订阅，靠 query 拉取或进页面时刷）。
    // 每项单独记「是否已拿到过真实值」——SDK 可能只回填被查询的那一项，
    // 用单一标志会导致「没查过的项」被当成 false 显示（如充电→未充电），故逐项标记。
    /** 连接状态已获取 */
    public boolean bandConnKnown = false;
    /** 电量已获取（等价于 batteryPercent > 0） */
    public boolean bandBatteryKnown = false;
    /** 充电状态已获取 */
    public boolean bandChargingKnown = false;
    /** 佩戴状态已获取 */
    public boolean bandWearingKnown = false;
    /** 睡眠状态已获取 */
    public boolean bandSleepingKnown = false;
    /** 存储信息已获取（来自手环端 sysinfo） */
    public boolean bandStorageKnown = false;
    /** 连接状态（SDK query ITEM_CONNECTION） */
    public boolean bandConnected = false;
    /** 充电中（SDK query ITEM_CHARGING） */
    public boolean bandCharging = false;
    /** 佩戴中（SDK query ITEM_WEARING） */
    public boolean bandWearing = false;
    /** 睡眠中（SDK query ITEM_SLEEP） */
    public boolean bandSleeping = false;

    /** 手环存储（来自手环端 EV {@code action=sysinfo} 回包；0=未知） */
    public long bandTotalStorage = 0;
    public long bandAvailStorage = 0;
    /** 手环型号（sysinfo 回包，来自 device.getInfo().model） */
    public String bandModel = "";

    /** 已订阅设备状态变化（避免重复订阅） */
    private boolean bandSubscribed = false;

    /** 设备状态变化监听：连接 / 充电 / 佩戴 / 睡眠（电量不可订阅）。 */
    private final OnDataChangedListener bandDataListener = new OnDataChangedListener() {
        @Override public void onDataChanged(String nid, DataItem item, DataSubscribeResult data) {
            if (data == null || item == null) {
                return;
            }
            try {
                if (item == DataItem.ITEM_CONNECTION) {
                    bandConnected = (data.getConnectedStatus() == DataSubscribeResult.RESULT_CONNECTION_CONNECTED);
                    bandConnKnown = true;
                } else if (item == DataItem.ITEM_CHARGING) {
                    int s = data.getChargingStatus();
                    if (s == DataSubscribeResult.RESULT_CHARGING_START) bandCharging = true;
                    else if (s == DataSubscribeResult.RESULT_CHARGING_QUIT
                            || s == DataSubscribeResult.RESULT_CHARGING_FINISH) bandCharging = false;
                    else return;
                    bandChargingKnown = true;
                } else if (item == DataItem.ITEM_WEARING) {
                    int s = data.getWearingStatus();
                    if (s == DataSubscribeResult.RESULT_WEARING_ON) bandWearing = true;
                    else if (s == DataSubscribeResult.RESULT_WEARING_OFF) bandWearing = false;
                    else return;
                    bandWearingKnown = true;
                } else if (item == DataItem.ITEM_SLEEP) {
                    int s = data.getSleepStatus();
                    if (s == DataSubscribeResult.RESULT_SLEEP_IN) bandSleeping = true;
                    else if (s == DataSubscribeResult.RESULT_SLEEP_OUT) bandSleeping = false;
                    else return;
                    bandSleepingKnown = true;
                } else {
                    return;
                }
                notifyStatus();
            } catch (Throwable ignored) {
            }
        }
    };

    /**
     * 向手环 EV 要电量（前向兼容：EV 侧暂不支持 → 超时静默失败，界面不显示，绝不给假数据）。
     * EV 以后支持 {"action":"get_battery"} 回 {ok,battery,days} 即可自动显示。
     */
    public void requestBattery() {
        if (nodeId == null) {
            return;
        }
        send("{\"action\":\"get_battery\"}", new Reply() {
            @Override public void onReply(String json) {
                try {
                    org.json.JSONObject o = new org.json.JSONObject(json);
                    int p = o.optInt("battery", o.optInt("percent", 0));
                    if (p > 0) {
                        batteryPercent = p;
                        batteryDays = o.optInt("days", o.optInt("lastFullDays", 0));
                        notifyStatus();
                    }
                } catch (Throwable ignored) {
                }
            }
            @Override public void onTimeout(String h) { }
            @Override public void onError(String m) { }
        });
    }

    /**
     * 拉一次设备状态（连接 / 电量 / 充电 / 佩戴 / 睡眠）。小米穿戴 SDK {@code NodeApi.query} 直读，
     * 需 {@code DEVICE_MANAGER} 权限（连接流程第 3 步已申请）。结果经状态回调通知；
     * 单项失败（老版本 / 该机型不支持）静默，不影响其它项。
     */
    public void queryDeviceState() {
        if (nodeId == null) {
            EvLog.i("devstate query SKIP nodeId=null");
            return;
        }
        EvLog.i("devstate query BEGIN nodeId=" + nodeId + " items=5");
        final NodeApi na;
        try {
            na = Wearable.getNodeApi(ctx);
        } catch (Throwable t) {
            return;
        }
        DataItem[] items = {DataItem.ITEM_CONNECTION, DataItem.ITEM_BATTERY,
                DataItem.ITEM_CHARGING, DataItem.ITEM_WEARING, DataItem.ITEM_SLEEP};
        for (final DataItem item : items) {
            try {
                na.query(nodeId, item)
                        .addOnSuccessListener(new OnSuccessListener<DataQueryResult>() {
                            @Override public void onSuccess(DataQueryResult r) {
                                applyQueryResult(item, r);
                                notifyStatus();
                            }
                        })
                        .addOnFailureListener(new OnFailureListener() {
                            @Override public void onFailure(Exception e) {
                                // 单条查询失败不致命：该机型/版本不支持的项留零值，但必须留下可诊断线索
                                EvLog.i("devstate query FAIL item=" + item + " err=" + e);
                            }
                        });
            } catch (Throwable ignored) {
            }
        }
    }

    /** 把一条 query 结果并入对应字段（DataQueryResult 各项与 DataItem 一一对应）。 */
    private void applyQueryResult(DataItem item, DataQueryResult r) {
        if (r == null) {
            EvLog.i("devstate query OK but result=null item=" + item);
            return;
        }
        EvLog.i("devstate query OK item=" + item + " connected=" + r.isConnected
                + " battery=" + r.battery + " charging=" + r.isCharging
                + " wearing=" + r.isWearing + " sleeping=" + r.isSleeping);
        if (item == DataItem.ITEM_CONNECTION) {
            bandConnected = r.isConnected;
            bandConnKnown = true;
        } else if (item == DataItem.ITEM_BATTERY) {
            if (r.battery > 0) {
                batteryPercent = r.battery;
                bandBatteryKnown = true;
            }
        } else if (item == DataItem.ITEM_CHARGING) {
            bandCharging = r.isCharging;
            bandChargingKnown = true;
        } else if (item == DataItem.ITEM_WEARING) {
            bandWearing = r.isWearing;
            bandWearingKnown = true;
        } else if (item == DataItem.ITEM_SLEEP) {
            bandSleeping = r.isSleeping;
            bandSleepingKnown = true;
        }
    }

    /**
     * 订阅设备状态变化（连接 / 充电 / 佩戴 / 睡眠）。电量**不可订阅**（SDK 限制），
     * 靠 {@link #queryDeviceState()} 拉取。幂等；需 {@code DEVICE_MANAGER} 权限。
     */
    public void subscribeDeviceState() {
        if (nodeId == null || bandSubscribed) {
            return;
        }
        final NodeApi na;
        try {
            na = Wearable.getNodeApi(ctx);
        } catch (Throwable t) {
            return;
        }
        bandSubscribed = true;
        DataItem[] items = {DataItem.ITEM_CONNECTION, DataItem.ITEM_CHARGING,
                DataItem.ITEM_WEARING, DataItem.ITEM_SLEEP};
        for (DataItem item : items) {
            try {
                na.subscribe(nodeId, item, bandDataListener);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 连接落到新设备 / 连接失败时清设备状态与订阅标记（下次连接会重新拉取 + 订阅）。 */
    private void resetBandState() {
        bandSubscribed = false;
        bandConnKnown = false;
        bandBatteryKnown = false;
        bandChargingKnown = false;
        bandWearingKnown = false;
        bandSleepingKnown = false;
        bandStorageKnown = false;
        bandConnected = false;
        bandCharging = false;
        bandWearing = false;
        bandSleeping = false;
        bandTotalStorage = 0;
        bandAvailStorage = 0;
        bandModel = "";
        batteryPercent = 0;
        batteryDays = 0;
    }

    /**
     * 向手环 EV 要系统信息（存储空间 / 型号）。手环端 {@code action=sysinfo} 回包：
     * {@code {ok:true, action:"sysinfo", totalStorage, availableStorage, model}}。
     * 老版本 EV 不认此 action → 超时静默，UI 不显示存储项（绝不给假数据）。
     */
    public void requestSysinfo() {
        if (nodeId == null) {
            return;
        }
        send("{\"action\":\"sysinfo\"}", new Reply() {
            @Override public void onReply(String json) {
                try {
                    org.json.JSONObject o = new org.json.JSONObject(json);
                    if (!o.optBoolean("ok", false)) {
                        return;
                    }
                    long total = o.optLong("totalStorage", 0);
                    long avail = o.optLong("availableStorage", 0);
                    String model = o.optString("model", "");
                    if (total > 0) {
                        bandTotalStorage = total;
                        bandStorageKnown = true;
                    }
                    if (avail > 0) bandAvailStorage = avail;
                    if (model != null && model.length() > 0) bandModel = model;
                    notifyStatus();
                } catch (Throwable ignored) {
                }
            }
            @Override public void onTimeout(String h) { }
            @Override public void onError(String m) { }
        });
    }

    /** 向手环要一次清单，刷新真实套数（静默，结果经状态回调通知）。 */
    public void refreshBandScheduleCount() {
        if (nodeId == null) {
            return;
        }
        listSchedules(new Reply() {
            @Override public void onReply(String j) {
                try {
                    org.json.JSONObject o = new org.json.JSONObject(j);
                    org.json.JSONArray names = o.optJSONArray("names");
                    if (names != null) {
                        bandScheduleCount = names.length();
                    }
                } catch (Throwable ignored) {
                }
                notifyStatus();
            }
            @Override public void onTimeout(String h) { }
            @Override public void onError(String m) { }
        });
    }

    private void storeQuietly(Context c, org.json.JSONArray sch) {
        try {
            ScheduleStore.upsertFromWatch(c, currentDeviceId(), currentDeviceName(), "", sch);
        } catch (Throwable ignored) {
        }
        notifyStatus();
    }

    // ======================= 四步连接 =======================

    public void connect(final Steps s) {
        // 重新连接：清掉上一次"等待用户选设备"的残留状态
        pendingDevices = null;
        pendingSteps = null;
        failStep = 0; step1Retried = false;
        failDetail = "";
        Stats.connectStart(ctx);
        final String[] labels = {"看看小米运动健康在不在", "找找你的手环", "请手环点个同意", "打开手环上的课程表"};
        final int[] states = {RUNNING, PENDING, PENDING, PENDING};
        final String[] details = {"", "", "", ""};
        emit(s, labels, states, details);
        stepService(s, labels, states, details);
    }

    private void emit(final Steps s, final String[] labels, final int[] states, final String[] details) {
        // 顺手记下本次连接「第一个失败步」及其详情（finish 拿不到 states，埋点统计在这里采集）
        try {
            if (failStep == 0) {
                for (int i = 0; i < states.length; i++) {
                    if (states[i] == FAIL) {
                        failStep = i + 1;
                        failDetail = details[i] == null ? "" : details[i];
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        main.post(new Runnable() {
            @Override public void run() {
                if (s != null) {
                    s.onUpdate(labels, states, details);
                }
            }
        });
        // 记录最近连接进度（状态条与首页迷你条共用同一份文案）
        String running = null;
        for (int i = 0; i < states.length; i++) {
            if (states[i] == RUNNING) {
                running = "连接中（" + (i + 1) + "/" + states.length + "）：" + labels[i];
                break;
            }
        }
        if (running != null) {
            connectProgress = running;
        }
        notifyStatus();
    }

    private void finish(final Steps s, final boolean ok, final String hint) {
        if (!ok) {
            // 连接失败：清掉上一轮缓存的连接痕迹。否则版本号还是旧值，
            // connected() 恒为 true，状态条会拿着死链数据谎报「已连接」（用户实测踩过）。
            versionName = "";
            versionCode = 0;
            courseCount = 0;
            connectProgress = "连接失败：" + hint;
        } else {
            connectProgress = "已连接 · " + versionName;
        }
        // 连接成功：拉一次设备状态（电量/连接/充电/佩戴/睡眠）并订阅其变化；顺带要一次存储。
        // 失败：清掉设备状态，避免拿死链数据谎报（与上面清 versionName 同理）。
        if (ok) {
            queryDeviceState();
            subscribeDeviceState();
            requestSysinfo();
        } else {
            resetBandState();
        }
        try {
            Stats.connectEnd(ctx, ok, failStep, failStep > 0 ? failDetail : hint);
        } catch (Throwable ignored) {
        }
        try {
            ConnLog.record(ctx, ok, deviceName, nodeId,
                    ok ? 0 : failStep,
                    ok ? "" : (failStep > 0 ? failDetail : hint),
                    ok ? versionName : "");
        } catch (Throwable ignored) {
        }
        // P4/A5：多手环历史清单——成功失败都算「见过这只手环」。
        //   失败时 versionName 已被上面清空，recordWatchSeen 对空值不覆盖，保留上次记录。
        try {
            Stats.recordWatchSeen(ctx, nodeId, deviceName, ok ? versionName : "", ok);
        } catch (Throwable ignored) {
        }
        // P3（§4.4）：连接结果事件。ok 只落库（connect 推送与 page_visit 重复）；
        //   fail 走服务端「失败合并桶」——每次尝试都落 tracking_events，但通知至多 1 小时合并一条。
        try {
            if (ok) {
                Analytics.event(ctx, "app_connect_ok", null);
            } else {
                Analytics.event(ctx, "app_connect_fail",
                        Analytics.p("stage", failStep, "reason", failStep > 0 ? failDetail : hint));
            }
        } catch (Throwable ignored) {
        }
        main.post(new Runnable() {
            @Override public void run() {
                if (s != null) {
                    s.onFinish(ok, hint);
                }
            }
        });
        notifyStatus();
    }

    // ======================= 异常翻译 =======================

    /**
     * 底层 SDK 抛的是英文异常（如 {@code IllegalStateException: not bond}），
     * 直接显示会把类名/堆栈前缀糊到用户脸上。这里统一翻译成短中文短语，
     * 用于「四步进度」里的 detail（要求短，一行放得下）。
     */
    static String humanize(Throwable t) {
        String raw = String.valueOf(t);                                   // java.lang.IllegalStateException: not bond
        String msg = String.valueOf(t == null ? null : t.getMessage());   // not bond
        String low = (raw + " " + msg).toLowerCase();
        if (low.contains("not bond") || low.contains("not bonded")) {
            return "手机还没和手环配对";
        }
        // 穿戴 SDK 的 RESULT_PACKAGE_NOT_INSTALLED 被 ExceptionUtil 直接写成英文 "app not installed"，
        // 极易被误读成「手机上的 App 没装」。真实含义是：手环侧没有同包名的快应用（EV 课程表）。
        // 这条必须排在 permission 分支之前，否则会被误判成「权限被拒绝」。
        if (low.contains("not installed") || low.contains("packagenotinstalled") || low.contains("appnotinstalled")) {
            return "手环上还没装课程表";
        }
        if (low.contains("signature")) {
            return "手机和手环的版本不是一套";
        }
        if (low.contains("permission") || low.contains("securityexception")) {
            return "手环没同意";
        }
        if (low.contains("timeout") || low.contains("timed out")) {
            return "手环没回应";
        }
        if (low.contains("disconnected") || low.contains("binder died")) {
            return "连接断了";
        }
        if (low.contains("not found") || low.contains("unavailable")) {
            return "手环没回应";
        }
        // 穿戴 SDK 通道没建立时会直接报 "sendMessage failed"：
        // 它短且无冒号，会掉进下面兜底分支把英文糊给用户，必须先拦掉
        if (low.contains("sendmessage failed") || low.contains("send message failed")) {
            return "还没连上手环";
        }
        // 兜底：只有 message 足够短、且不含类名前缀时才敢直接用，否则给通用文案
        if (msg.length() > 0 && msg.length() <= 40 && msg.indexOf(':') < 0) {
            return msg;
        }
        return "手环没回应";
    }

    /** 首屏失败时的可执行建议（比 detail 长，讲清楚下一步该干什么） */
    static String hintFor(Throwable t) {
        if (t == null) {
            return "小米运动健康还没准备好。打开它，再点一次；还不行就用兑换码";
        }
        String low = (String.valueOf(t) + " " + String.valueOf(t.getMessage())).toLowerCase();
        if (low.contains("not bond") || low.contains("not bonded")) {
            return "手环还没连上手机。先在手环点「连接到新手机」，再用小米运动健康配对好。";
        }
        if (low.contains("not installed") || low.contains("packagenotinstalled") || low.contains("appnotinstalled")) {
            return "手环上还没装 EV 课程表。用电脑装好后，在手环上点开一次。";
        }
        if (low.contains("signature")) {
            return "手机和手环的版本不是一套。重装配套的版本就好。";
        }
        if (low.contains("sendmessage failed") || low.contains("send message failed")) {
            return "还没连上手环。在小米运动健康里确认手环在线，再点一次。";
        }
        return "小米运动健康还没准备好。打开它，再点一次；还不行就用兑换码";
    }

        // ===== 精确重置穿戴 SDK 绑定（2026-11-25 实机定位后新增）=====
    // 实测：进程首次创建时小米健康未运行，SDK 内 bindService 被系统受理但服务没起来，
    // 于是静态单例里留下"已发起绑定(d=true)、binder 为空(f=null)"的中间态；此后 SDK
    // 入口 if (f != null || d) return; 直接短路，永远不再重绑，onServiceDisconnected 也
    // 不会触发 —— 这就是"重检永远同一结论、只有杀进程才能恢复"的真因。
    // 杀进程之所以有效，本质是把 static 单例清零；这里把该动作精准化，不需要重启 App。
    private boolean step1Retried;

    private void resetWearableBinding() {
        try {
            Class<?> c = Class.forName("com.xiaomi.xms.wearable.d");
            java.lang.reflect.Field holder = null;
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) && f.getType() == c) {
                    holder = f;
                    break;
                }
            }
            if (holder == null) {
                android.util.Log.d("EVProbe", "resetWearableBinding: 未找到静态单例字段");
                return;
            }
            holder.setAccessible(true);
            Object inst = holder.get(null);
            if (inst != null) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    if (android.content.ServiceConnection.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        Object conn = f.get(inst);
                        if (conn instanceof android.content.ServiceConnection) {
                            try { ctx.unbindService((android.content.ServiceConnection) conn); } catch (Throwable ignored) { }
                        }
                    }
                }
            }
            holder.set(null, null);
            android.util.Log.i("EVProbe", "resetWearableBinding: 已清空穿戴SDK单例");
        } catch (Throwable t) {
            android.util.Log.d("EVProbe", "resetWearableBinding 失败: " + t);
        }
    }

    /** 第 1 步失败时重置一次并重试；返回 true 表示已接管，调用方不要再 finish。 */
    private boolean resetAndRetry(final Steps s, final String[] labels, final int[] states, final String[] details) {
        if (step1Retried) return false;
        step1Retried = true;
        resetWearableBinding();
        android.util.Log.d("EVProbe", "step1 失败 -> 重置SDK单例后重试一次");
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() { stepService(s, labels, states, details); }
        }, 400L);
        return true;
    }

// 步骤 1：穿戴服务
    private void stepService(final Steps s, final String[] labels, final int[] states, final String[] details) {
        if (api == null) {
            states[0] = FAIL;
            details[0] = serviceDiagnosis(ctx);
            emit(s, labels, states, details);
            finish(s, false, serviceDiagnosis(ctx));
            return;
        }
        try {
            Wearable.getServiceApi(ctx).getServiceApiLevel()
                    .addOnSuccessListener(new OnSuccessListener<Integer>() {
                        @Override public void onSuccess(Integer lv) {
                            states[0] = OK;
                            details[0] = "已就绪";
                            emit(s, labels, states, details);
                            stepNodes(s, labels, states, details);
                        }
                    })
                    .addOnFailureListener(new OnFailureListener() {
                        @Override public void onFailure(Exception e) {
                            states[0] = FAIL;
                            // 2026-11-25 自检页实测：小米健康没开时，SDK 报的是 "not bond"，
                            // 翻译过来是"手机还没和手环配对"——这是**假的**。手环配对着呢，
                            // 只是对方 App 没开。照旧文案走，用户会跑去重新配对，白折腾一轮。
                            boolean healthUp = miHealthServiceAlive();
                            details[0] = healthUp ? humanize(e) : "小米运动健康没开着";
                            emit(s, labels, states, details);
                            if (!healthUp) {
                                finish(s, false, "先去桌面打开「小米运动健康」，看到手环显示「已连接」，"
                                        + "再回来点重试。这时候重启本 App 也没用。");
                                return;
                            }
                            if (resetAndRetry(s, labels, states, details)) return;
                            finish(s, false, hintFor(e));
                        }
                    });
        } catch (Throwable t) {
            states[0] = FAIL;
            boolean healthUp = miHealthServiceAlive();
            details[0] = healthUp ? humanize(t) : "小米运动健康没开着";
            emit(s, labels, states, details);
            if (!healthUp) {
                finish(s, false, "先去桌面打开「小米运动健康」，看到手环显示「已连接」，"
                        + "再回来点重试。这时候重启本 App 也没用。");
                return;
            }
            if (resetAndRetry(s, labels, states, details)) return;
                finish(s, false, hintFor(t));
        }
    }

    // 步骤 2：找设备
    private void stepNodes(final Steps s, final String[] labels, final int[] states, final String[] details) {
        states[1] = RUNNING;
        details[1] = "正在找你的手环…";
        emit(s, labels, states, details);
        try {
            Wearable.getNodeApi(ctx).getConnectedNodes()
                    .addOnSuccessListener(new OnSuccessListener<List<Node>>() {
                        @Override public void onSuccess(List<Node> nodes) {
                            if (nodes == null || nodes.isEmpty()) {
                                states[1] = FAIL;
                                details[1] = "还没看到你的手环";
                                emit(s, labels, states, details);
                                finish(s, false, "在手环上点「连接到新手机」，再到「小米运动健康」里配对好、保持连接");
                                return;
                            }
                            java.util.List<DeviceInfo> list = new java.util.ArrayList<>();
                            for (int i = 0; i < nodes.size(); i++) {
                                Node n = nodes.get(i);
                                list.add(new DeviceInfo(n.id, n.name));
                            }
                            if (list.size() == 1) {
                                useNode(list.get(0), "已连上", s, labels, states, details);
                                return;
                            }
                            // 多台手环：优先用上次记住的那台；没记住就交给 UI 让用户选
                            final String pref = preferredNodeId();
                            for (int i = 0; i < list.size(); i++) {
                                if (list.get(i).id.equals(pref)) {
                                    useNode(list.get(i), "上次就是这台", s, labels, states, details);
                                    return;
                                }
                            }
                            if (chooser == null) {
                                // 没有 UI 兜底：保持老行为（取第一台），但把提示写清楚
                                useNode(list.get(0), "先选了这台", s, labels, states, details);
                                return;
                            }
                            pendingDevices = list;
                            pendingSteps = s;
                            pendingLabels = labels;
                            pendingStates = states;
                            pendingDetails = details;
                            states[1] = RUNNING;
                            details[1] = "发现 " + list.size() + " 台设备，等待选择…";
                            emit(s, labels, states, details);
                            final List<DeviceInfo> forUi = list;
                            main.post(new Runnable() {
                                @Override public void run() {
                                    if (chooser != null) {
                                        chooser.onNeedChoose(forUi, pref);
                                    }
                                }
                            });
                        }
                    })
                    .addOnFailureListener(new OnFailureListener() {
                        @Override public void onFailure(Exception e) {
                            states[1] = FAIL;
                            details[1] = humanize(e);
                            emit(s, labels, states, details);
                            finish(s, false, "读取设备列表失败，请检查小米运动健康的手环连接");
                        }
                    });
        } catch (Throwable t) {
            states[1] = FAIL;
            details[1] = humanize(t);
            emit(s, labels, states, details);
            finish(s, false, "读取设备列表失败");
        }
    }

    // 步骤 3：权限
    private void stepPerm(final Steps s, final String[] labels, final int[] states, final String[] details) {
        states[2] = RUNNING;
        details[2] = "正在申请…";
        emit(s, labels, states, details);
        try {
            Wearable.getAuthApi(ctx)
                    .requestPermission(nodeId, Permission.DEVICE_MANAGER, Permission.NOTIFY)
                    .addOnSuccessListener(new OnSuccessListener<Permission[]>() {
                        @Override public void onSuccess(Permission[] ps) {
                            states[2] = OK;
                            details[2] = "已授权";
                            emit(s, labels, states, details);
                            stepPing(s, labels, states, details);
                        }
                    })
                    .addOnFailureListener(new OnFailureListener() {
                        @Override public void onFailure(Exception e) {
                            String m = String.valueOf(e);
                            boolean sig = m.contains("Signature") || m.contains("fingerprint");
                            states[2] = FAIL;
                            details[2] = humanize(e);
                            emit(s, labels, states, details);
                            finish(s, false, sig
                                    ? "手机和手环的版本不是一套。重装一下就好"
                                    : "手环没同意。在小米运动健康里点「允许」");
                        }
                    });
        } catch (Throwable t) {
            states[2] = FAIL;
            details[2] = humanize(t);
            emit(s, labels, states, details);
            finish(s, false, "手环没同意。再点一次");
        }
    }

    // 步骤 4：ping 通 EV（EV 冷启动经常超过 6s 超时：无回应自动拉起 EV 再试，最多 3 次）
    private void stepPing(final Steps s, final String[] labels, final int[] states, final String[] details) {
        stepPingOnce(s, labels, states, details, 3);
    }

    private void stepPingOnce(final Steps s, final String[] labels, final int[] states,
                              final String[] details, final int left) {
        states[3] = RUNNING;
        details[3] = (left == 3) ? "正在叫醒手环…"
                : ("还没回应，再试第 " + (4 - left) + " 次…");
        emit(s, labels, states, details);
        ping(new Reply() {
            @Override public void onReply(String json) {
                try {
                    org.json.JSONObject o = new org.json.JSONObject(json);
                    if (!o.optBoolean("ok", false) || !o.optBoolean("pong", false)) {
                        states[3] = FAIL;
                        details[3] = "课程表没回应";
                        emit(s, labels, states, details);
                        finish(s, false, "手环回的话没听清。把课程表更到最新，再点一次");
                        return;
                    }
                    versionName = o.optString("versionName");
                    versionCode = o.optInt("versionCode");
                    states[3] = OK;
                    details[3] = versionName + " (code " + versionCode + ")";
                    emit(s, labels, states, details);
                    finish(s, true, "");
                } catch (Throwable t) {
                    states[3] = FAIL;
                    details[3] = "没听清，再点一次";
                    emit(s, labels, states, details);
                    finish(s, false, "手环回的话没听清。更新课程表，再点一次");
                }
            }

            @Override public void onTimeout(String hint) {
                retryPing(s, labels, states, details, left, hint);
            }

            @Override public void onError(String msg) {
                retryPing(s, labels, states, details, left, msg);
            }
        });
    }

    /** ping 无回应：拉起 EV 等它冷启动后重试；用完次数才判失败。 */
    private void retryPing(final Steps s, final String[] labels, final int[] states,
                           final String[] details, final int left, final String why) {
        if (left <= 1) {
            states[3] = FAIL;
            details[3] = "还是没回应，已经试过几次了";
            emit(s, labels, states, details);
            finish(s, false, why);
            return;
        }
        try {
            Wearable.getNodeApi(ctx).launchWearApp(nodeId, Variant.peerPkg(ctx));
        } catch (Throwable ignored) {
        }
        main.postDelayed(new Runnable() {
            @Override public void run() { stepPingOnce(s, labels, states, details, left - 1); }
        }, 3500);
    }

    // ======================= 单步动作（调试页用） =======================

    public void step1Service(final Cb cb) { step1Service(cb, false); }

    /**
     * 第 1 步：穿戴服务。失败时**精确重置 SDK 静态单例并重试一次**。
     * 实机定位（2026-11-25）：进程首次创建时小米健康未运行，SDK 的 bindService 被系统受理
     * 但服务没起来，静态单例留下"已发起绑定、binder 为空"的中间态，此后 SDK 入口直接短路，
     * 永远不再重绑；表现为"重检永远同一结论，只有杀进程才能好"。这里把杀进程的效果精准化。
     */
    public void step1Service(final Cb cb, final boolean retried) {
        // 失败与超时统一走这里：未重试过就重置 SDK 单例并延迟重试一次。
        // （实机实测：重置后立刻重试会因绑定尚未建立而挂住，必须给它 2.5 秒）
        final Cb gate = new Cb() {
            @Override public void on(boolean ok, String msg) {
                if (ok) { cb.on(true, msg); return; }
                // 失败先问一句"对方活没活"（2026-11-25 实测）：小米健康没开着时
                // bindService 直接返回 false，清 SDK 缓存、重启本进程全是白折腾。
                // 这种情形一步到位讲人话，别让用户陪着我们转两圈。
                if (!miHealthServiceAlive()) {
                    android.util.Log.i("EVProbe", "step1 失败且小米健康未运行 -> 不重试不重启，直接引导开 App");
                    cb.on(false, "小米运动健康没开着");
                    return;
                }
                if (!retried) { retryStep1(cb); return; }
                // 第 1 档（清单例+重试）无效 → 第 2 档：重启进程。实测最可靠。
                if (healRestart()) return;
                cb.on(ok, msg);
            }
        };
        final Cb safe = withTimeout(gate, 8000L, serviceDiagnosis(ctx));
        if (installedMiHealth(ctx) == null) {
            safe.on(false, "还没装小米运动健康");
            return;
        }
        rebind();
        if (api == null) {
            safe.on(false, serviceDiagnosis(ctx));
            return;
        }
        try {
            Wearable.getServiceApi(ctx).getServiceApiLevel()
                    .addOnSuccessListener(new OnSuccessListener<Integer>() {
                        @Override public void onSuccess(Integer lv) { safe.on(true, "已就绪"); }
                    })
                    .addOnFailureListener(new OnFailureListener() {
                        @Override public void onFailure(Exception e) { safe.on(false, humanize(e)); }
                    });
        } catch (Throwable t) {
            safe.on(false, humanize(t));
        }
    }

    /** 清空穿戴 SDK 静态单例后重试第 1 步（只做一次）。 */
    // ===== 第 2 档自愈：重启本进程（2026-11-25 实机结论）=====
    // 实测三组对照：同一失败态下，只重启本应用 → 4/4 通过；只重启小米健康 → 也 4/4；
    // 而仅清空 SDK 静态单例（第 1 档）→ 仍 not bond。说明僵尸绑定记录在小米健康侧，
    // 只有 binder 死亡才会被清理。杀掉自己是最接近、也最可靠的无权限解法。
    private static final String HEAL_PREF = "ev_sync_heal";
    private static final String K_HEAL_AT = "last_heal_at";
    private static final String K_HEAL_PENDING = "heal_pending";
    /** 冷却：太短会在用户来回切页时反复自杀；12 秒足以覆盖"开健康→切回来"的操作节奏。 */
    private static final long HEAL_MIN_INTERVAL_MS = 12000L;

    /** 重启后是否需要立刻自动重连一次（跨进程保存）。 */
    public boolean healPending() {
        try {
            return ctx.getSharedPreferences(HEAL_PREF, 0).getBoolean(K_HEAL_PENDING, false);
        } catch (Throwable t) {
            return false;
        }
    }

    public void clearHealPending() {
        try {
            ctx.getSharedPreferences(HEAL_PREF, 0).edit().remove(K_HEAL_PENDING).apply();
        } catch (Throwable ignored) { }
    }

    /**
     * 小米运动健康的穿戴服务此刻在不在运行？—— 用 flags=0 直接 bind 试探，最硬的证据。
     * 返回 false = 小米健康压根没开着（服务没起）。此时重启本 App 一万次也没用，
     * 所以它不是"想不想重启"的问题，而是重启**有没有意义**的问题 —— 自愈的重启闸门。
     * flags 必须为 0：带 BIND_AUTO_CREATE 会把小米健康顺手拉起来，判断就失真了。
     */
    /** 探活结果缓存 2 秒：用户连点重试时不必每次都 bindService，少打扰小米健康。 */
    private long aliveAt;
    private boolean aliveVal;

    public boolean miHealthServiceAlive() { return miHealthServiceAlive(false); }

    /**
     * @param force true=跳过缓存取实时值。自愈重启前**必须**用实时值——
     *              拿一个 2 秒前的旧结果去决定"要不要杀了自己"，风险不对称。
     */
    public boolean miHealthServiceAlive(boolean force) {
        long now0 = android.os.SystemClock.elapsedRealtime();
        if (!force && now0 - aliveAt < 2000L) return aliveVal;
        aliveAt = now0;
        String pkg = installedMiHealth(ctx);
        if (pkg == null) return aliveVal = false;
        String svc = null;
        try {
            android.content.pm.PackageInfo pi = ctx.getPackageManager()
                    .getPackageInfo(pkg, android.content.pm.PackageManager.GET_SERVICES);
            if (pi.services != null) {
                for (android.content.pm.ServiceInfo si : pi.services) {
                    String n = si.name == null ? "" : si.name.toLowerCase();
                    if (n.contains("wearable") || n.contains("xms")) { svc = si.name; break; }
                }
            }
        } catch (Throwable t) {
            android.util.Log.i("EVProbe", "miHealthServiceAlive 查服务失败: " + t);
            return false;
        }
        if (svc == null) return false;
        final android.content.ServiceConnection conn = new android.content.ServiceConnection() {
            @Override public void onServiceConnected(android.content.ComponentName n, android.os.IBinder b) { }
            @Override public void onServiceDisconnected(android.content.ComponentName n) { }
        };
        boolean alive = false;
        try {
            android.content.Intent it = new android.content.Intent();
            it.setComponent(new android.content.ComponentName(pkg, svc));
            alive = ctx.bindService(it, conn, 0);
        } catch (Throwable t) {
            alive = false;
        }
        if (alive) {
            try { ctx.unbindService(conn); } catch (Throwable ignored) { }
        }
        aliveVal = alive;
        android.util.Log.i("EVProbe", "miHealthServiceAlive=" + alive + " svc=" + svc);
        return alive;
    }

    private static final String K_HEAL_WIN = "heal_win_start";
    private static final String K_HEAL_CNT = "heal_win_count";
    /** 滑动窗口 10 分钟、最多 3 次：再多就是"我们救不了"，该让用户看见提示而不是看它闪。 */
    private static final long HEAL_WINDOW_MS = 600000L;
    private static final int HEAL_MAX_PER_WINDOW = 3;

    /**
     * 预约拉起自身并杀掉本进程。
     * 用 AlarmManager 而不是直接 startActivity：killProcess 紧跟 startActivity 会连带把刚
     * 拉起的页面杀掉；Alarm 由系统托管，进程死后才投递，才能拿到一个干净的新进程。
     * @return true=已安排重启，调用方不要再回调（进程即将被替换）
     */
    private boolean healRestart() {
        try {
            // 闸门①（2026-11-25 实测）：小米健康的穿戴服务没在运行 → 重启本应用毫无意义。
            // 实测那一组结果就是 bindService=false + 五次 not bond，杀自己一万次也还是这样。
            // 宁可原地不动给提示，也绝不让用户看 App 反复自杀。
            if (!miHealthServiceAlive(true)) {
                android.util.Log.i("EVProbe", "healRestart 放弃：小米健康服务未运行，重启无意义");
                return false;
            }
            android.content.SharedPreferences sp = ctx.getSharedPreferences(HEAL_PREF, 0);
            long now = System.currentTimeMillis();
            if (now - sp.getLong(K_HEAL_AT, 0L) < HEAL_MIN_INTERVAL_MS) {
                android.util.Log.i("EVProbe", "healRestart 跳过：12s 冷却内");
                return false;
            }
            // 闸门②：10 分钟内最多 3 次。超了说明连续失败不是僵尸绑定，重启治不好。
            long winStart = sp.getLong(K_HEAL_WIN, 0L);
            int winCnt = sp.getInt(K_HEAL_CNT, 0);
            if (winStart == 0L || now - winStart > HEAL_WINDOW_MS) { winStart = now; winCnt = 0; }
            if (winCnt >= HEAL_MAX_PER_WINDOW) {
                android.util.Log.i("EVProbe", "healRestart 跳过：10 分钟内已重启 " + winCnt + " 次");
                return false;
            }
            android.content.Intent it = ctx.getPackageManager()
                    .getLaunchIntentForPackage(ctx.getPackageName());
            if (it == null) {
                return false;
            }
            it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                    | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK);
            int flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT;
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                flags |= android.app.PendingIntent.FLAG_IMMUTABLE;
            }
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(ctx, 0x5E11, it, flags);
            android.app.AlarmManager am = (android.app.AlarmManager)
                    ctx.getSystemService(android.content.Context.ALARM_SERVICE);
            if (am == null) {
                return false;
            }
            sp.edit().putLong(K_HEAL_AT, now).putBoolean(K_HEAL_PENDING, true)
                    .putLong(K_HEAL_WIN, winStart).putInt(K_HEAL_CNT, winCnt + 1).apply();
            am.set(android.app.AlarmManager.RTC, now + 600L, pi);
            android.util.Log.i("EVProbe", "healRestart: 重置无效，重启进程重建绑定");
            main.postDelayed(new Runnable() {
                @Override public void run() {
                    android.os.Process.killProcess(android.os.Process.myPid());
                }
            }, 200L);
            return true;
        } catch (Throwable t) {
            android.util.Log.i("EVProbe", "healRestart 失败: " + t);
            return false;
        }
    }

    private void retryStep1(final Cb cb) {
        resetWearableBinding();
        android.util.Log.i("EVProbe", "step1 失败 -> 重置SDK单例后重试");
        main.postDelayed(new Runnable() {
            @Override public void run() { step1Service(cb, true); }
        }, 500L);
    }

    /** 步骤 2：查已连接设备。⚠️ 必须带超时——小米运动健康偶尔不回调（蓝牙断/手环 USB 调试模式），
     *  不加超时会永远「卡在第二步」。 */
    public void step2Nodes(final Cb cb) {
        final boolean[] done = {false};
        final Runnable timeout = new Runnable() {
            @Override public void run() {
                if (!done[0]) {
                    done[0] = true;
                    cb.on(false, "手环和手机好像断开了。打开「小米运动健康」等它重新连上；连不上的话，在手环上点「连接到新手机」重新配对一次，再回来重试");
                }
            }
        };
        main.postDelayed(timeout, 10000);
        try {
            Wearable.getNodeApi(ctx).getConnectedNodes()
                    .addOnSuccessListener(new OnSuccessListener<List<Node>>() {
                        @Override public void onSuccess(List<Node> nodes) {
                            if (done[0]) {
                                return;
                            }
                            done[0] = true;
                            main.removeCallbacks(timeout);
                            if (nodes == null || nodes.isEmpty()) {
                                cb.on(false, "还没看到你的手环");
                                return;
                            }
                            Node pick = nodes.get(0);
                            String pref = preferredNodeId();
                            for (int i = 0; i < nodes.size(); i++) {
                                if (nodes.get(i).id.equals(pref)) {
                                    pick = nodes.get(i);
                                    break;
                                }
                            }
                            nodeId = pick.id;
                            deviceName = pick.name;
                            // 界面只给用户看「已连上」，nodeId 这类排障信息留给 logcat
                            android.util.Log.i("EV_SYNC", "nodeId=" + nodeId + " deviceName=" + deviceName);
                            cb.on(true, deviceName + " 已连上"
                                    + (nodes.size() > 1
                                        ? ("（共 " + nodes.size() + " 台，可在首页切换）") : ""));
                        }
                    })
                    .addOnFailureListener(new OnFailureListener() {
                        @Override public void onFailure(Exception e) {
                            if (done[0]) {
                                return;
                            }
                            done[0] = true;
                            main.removeCallbacks(timeout);
                            cb.on(false, humanize(e));
                        }
                    });
        } catch (Throwable t) {
            if (!done[0]) {
                done[0] = true;
                main.removeCallbacks(timeout);
            }
            cb.on(false, humanize(t));
        }
    }

    public void step3Perm(final Cb cb) {
        final Cb safe = withTimeout(cb, 8000L, "授权没有回应，请在小米运动健康里确认手环在线后重试");
        if (nodeId == null) {
            safe.on(false, "先执行步骤 2");
            return;
        }
        try {
            Wearable.getAuthApi(ctx)
                    .requestPermission(nodeId, Permission.DEVICE_MANAGER, Permission.NOTIFY)
                    .addOnSuccessListener(new OnSuccessListener<Permission[]>() {
                        @Override public void onSuccess(Permission[] ps) { safe.on(true, "已授权"); }
                    })
                    .addOnFailureListener(new OnFailureListener() {
                        @Override public void onFailure(Exception e) { safe.on(false, humanize(e)); }
                    });
        } catch (Throwable t) {
            safe.on(false, humanize(t));
        }
    }

    /** 调试页第 4 步：同四步连接一样带「无回应自动拉起 EV 重试」。 */
    public void step4Ping(final Cb cb) {
        final Cb safe = withTimeout(cb, 15000L, "手环没有回应，请打开手环上的 EV 课程表后重试");
        step4PingN(safe, 3);
    }

    private void step4PingN(final Cb cb, final int left) {
        if (nodeId == null) {
            cb.on(false, "先执行步骤 2、3");
            return;
        }
        ping(new Reply() {
            @Override public void onReply(String json) {
                try {
                    org.json.JSONObject o = new org.json.JSONObject(json);
                    versionName = o.optString("versionName");
                    versionCode = o.optInt("versionCode");
                    cb.on(o.optBoolean("pong", false), json);
                } catch (Throwable t) {
                    cb.on(false, json);
                }
            }
            @Override public void onTimeout(String hint) { retry4(cb, left, hint); }
            @Override public void onError(String msg) { retry4(cb, left, msg); }
        });
    }

    private void retry4(final Cb cb, final int left, final String why) {
        if (left <= 1) {
            cb.on(false, why + "（已自动拉起 EV 重试过；到手环上手动打开一次 EV 课程表再试）");
            return;
        }
        try {
            Wearable.getNodeApi(ctx).launchWearApp(nodeId, Variant.peerPkg(ctx));
        } catch (Throwable ignored) {
        }
        main.postDelayed(new Runnable() {
            @Override public void run() { step4PingN(cb, left - 1); }
        }, 3500);
    }

    /**
     * 通用「发消息 + 无回应/通道没建立自动唤醒」：呼叫手环 / 上课了 / 导出等即时指令都走这里。
     *
     * 两种情况都算「手环端没准备好」，都要拉起对端再补发（最多 3 次）：
     *   ① {@code onTimeout}：报文被 SDK 受理但 6s 没回包 —— EV 冷启动慢；
     *   ② {@code onError}：{@code sendMessage} 【立即失败】—— EV 压根没在运行，
     *      interconnect 通道没建立，SDK 直接报 {@code sendMessage failed}。
     *
     * 早期实现只在 ① 里拉起，漏了 ② —— 于是「手环上没打开过 EV」时点按钮会立刻失败、
     * 既不重试也唤不醒手环（用户反馈的「无法唤起手环」）。现两条路径统一收口到
     * {@link #wakeRetry}。
     */
    public void sendWake(final String json, final Reply cb) { sendWakeN(json, cb, 3); }

    private void sendWakeN(final String json, final Reply cb, final int left) {
        send(json, new Reply() {
            @Override public void onReply(String r) { cb.onReply(r); }
            @Override public void onTimeout(String hint) { wakeRetry(json, cb, left, hint, true); }
            @Override public void onError(String msg) { wakeRetry(json, cb, left, msg, false); }
        });
    }

    /**
     * 统一的「拉起手环 EV → 等它冷启动 → 重发」。
     *
     * @param timeout 原回调类型：true=超时、false=立即失败。保留是为了让调用方的
     *                onTimeout/onError 文案分支不被混淆；但两者都会在这里尝试拉起。
     */
    private void wakeRetry(final String json, final Reply cb, final int left,
                           final String why, final boolean timeout) {
        // 重试耗尽，或本就没条件拉起（没选设备 / SDK 不可用）→ 按原类型如实上报
        if (left <= 1 || nodeId == null || api == null) {
            if (timeout) {
                cb.onTimeout(left <= 1 ? why + "（已自动拉起 EV 重试过）" : why);
            } else {
                cb.onError(why);
            }
            return;
        }
        wakeUpPeer();
        cb.onWaking();
        main.postDelayed(new Runnable() {
            @Override public void run() { sendWakeN(json, cb, left - 1); }
        }, 3500);
    }

    /**
     * 尽力拉起手环端快应用，失败静默。
     *
     * 手环上的 EV 快应用闲置一会儿就会被系统回收，此时 interconnect 通道没建立，
     * 发消息会直接失败 —— 所以要靠 {@code launchWearApp} 把它叫醒。
     * 「用户点击重试」({@link #wakeRetry}) 与「前台保活心跳」都走这里，避免两处各写一遍漂移。
     */
    private void wakeUpPeer() {
        if (nodeId == null) {
            return;
        }
        try {
            Wearable.getNodeApi(ctx).launchWearApp(nodeId, Variant.peerPkg(ctx));
        } catch (Throwable ignored) {
        }
    }

    public void launchEv(final Cb cb) {
        if (nodeId == null) {
            cb.on(false, "先执行步骤 2");
            return;
        }
        try {
            Wearable.getNodeApi(ctx).launchWearApp(nodeId, Variant.peerPkg(ctx))
                    .addOnSuccessListener(new OnSuccessListener<Void>() {
                        @Override public void onSuccess(Void v) { cb.on(true, "已请求拉起，请看手环"); }
                    })
                    .addOnFailureListener(new OnFailureListener() {
                        @Override public void onFailure(Exception e) { cb.on(false, humanize(e)); }
                    });
        } catch (Throwable t) {
            cb.on(false, humanize(t));
        }
    }

    public void notifyTest(final Cb cb) {
        if (nodeId == null) {
            cb.on(false, "先执行步骤 2");
            return;
        }
        try {
            Wearable.getNotifyApi(ctx).sendNotify(nodeId, "EV 同步器", "下行测试")
                    .addOnSuccessListener(new OnSuccessListener<Status>() {
                        @Override public void onSuccess(Status st) {
                            cb.on(st != null && st.isSuccess(),
                                    "status=" + (st == null ? "null" : st.getCode()));
                        }
                    })
                    .addOnFailureListener(new OnFailureListener() {
                        @Override public void onFailure(Exception e) { cb.on(false, humanize(e)); }
                    });
        } catch (Throwable t) {
            cb.on(false, humanize(t));
        }
    }

    /**
     * 把任意文本推成「手表通知」—— 走 {@link NotifyApi}（小米运动健康通知转发），
     * 完全不经过 EV 的 interconnect 点对点通道，因此**不依赖手环上是否装了 EV 课程表**。
     *
     * 与 {@link #notifyTest} 是同一通道，区别仅在于内容由调用方指定。
     * 典型用途：发留言时把正文同时推到手环，让没装 EV 的用户也能在手环看到。
     */
    public void notifyWatch(String title, String msg, final Cb cb) {
        if (nodeId == null) {
            cb.on(false, "先连接手环");
            return;
        }
        try {
            Wearable.getNotifyApi(ctx).sendNotify(nodeId, title, msg)
                    .addOnSuccessListener(new OnSuccessListener<Status>() {
                        @Override public void onSuccess(Status st) {
                            cb.on(st != null && st.isSuccess(),
                                    "status=" + (st == null ? "null" : st.getCode()));
                        }
                    })
                    .addOnFailureListener(new OnFailureListener() {
                        @Override public void onFailure(Exception e) { cb.on(false, humanize(e)); }
                    });
        } catch (Throwable t) {
            cb.on(false, humanize(t));
        }
    }

    /**
     * 「呼叫手环」双通道（2026-10-04 起）—— 两路互补，任一路断开另一路兜底：
     *   ① 系统通知卡 {@link #notifyWatch} → {@link NotifyApi#sendNotify}：
     *      走小米运动健康通知转发，**完全不经过 EV 的 interconnect 点对点通道**，
     *      因此**不依赖手环上是否装了 EV 课程表**；
     *   ② EV 协议 {@code action=call}（interconnect）：手环端 EV 响铃 + 长震动，
     *      冷启动无回应时 {@link #sendWake} 会自动拉起 EV 并重试 3 次。
     *
     * 只要任一路送达，手环就会震动/弹卡提醒；两路都失败才算呼叫失败。
     * 结果经 {@code cb} 合并回报：{@code ok} = 至少一路送达（① 成功即视为已呼叫到手环）。
     */
    public void ringBand(final Cb cb) {
        if (nodeId == null) {
            cb.on(false, "手环未连接");
            return;
        }
        // ① 系统通知卡（best-effort：结果只用于文案，不阻塞 ②；不依赖手环装没装 EV）
        final AtomicBoolean notifyOk = new AtomicBoolean(false);
        notifyWatch("呼叫手环", "🔔 你的手环在这里 —— 来自手机 Ev课程表同步器", new Cb() {
            @Override public void on(boolean ok, String msg) { notifyOk.set(ok); }
        });

        // ② EV 协议 action=call（响铃 + 长震动；超时自动拉起 EV 重试 3 次）
        sendWake("{\"action\":\"call\",\"text\":\"请查看手机\"}", new Reply() {
            @Override public void onReply(String r) {
                cb.on(true, notifyOk.get() ? "通知卡 + 震动" : "震动提醒");
            }
            @Override public void onTimeout(String hint) {
                boolean n = notifyOk.get();
                cb.on(n, n ? "通知卡" : "EV 无回应");
            }
            @Override public void onError(String msg) {
                boolean n = notifyOk.get();
                cb.on(n, n ? "通知卡" : "EV 未连接（" + msg + "）");
            }
        });
    }

    public void evInstalled(final Cb cb) {
        if (nodeId == null) {
            cb.on(false, "先执行步骤 2");
            return;
        }
        try {
            Wearable.getNodeApi(ctx).isWearAppInstalled(nodeId)
                    .addOnSuccessListener(new OnSuccessListener<Boolean>() {
                        @Override public void onSuccess(Boolean b) { cb.on(Boolean.TRUE.equals(b), String.valueOf(b)); }
                    })
                    .addOnFailureListener(new OnFailureListener() {
                        @Override public void onFailure(Exception e) { cb.on(false, humanize(e)); }
                    });
        } catch (Throwable t) {
            cb.on(false, humanize(t));
        }
    }
}