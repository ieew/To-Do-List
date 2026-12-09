package com.dshkit.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * L3 业务会话：把「nudge → pull → 应用 → ack」串起来，并负责票据/令牌与重连。
 *
 * 可靠性口径（设计 §7.3）：数据库是唯一真相源，nudge 丢了不影响正确性——
 * 每次连上、每 2 分钟、以及每条 nudge 都会触发一次幂等 pull。
 *
 * 线程：所有方法都可以从任意线程调；内部一律丢给 {@link Scheduler} 的单线程队列。
 */
public final class Session {

    public interface Applier {
        /** 返回 true = 已处理，可以 ack；false = 暂时没处理，先不 ack（下轮再试）。 */
        boolean apply(String kind, String msgId, String payloadJson, boolean live);
    }

    public interface Listener {
        void onSessionChanged(Map<String, Object> status);
    }

    /**
     * 与待办 App 的桥：插件不保存账号密码，只向 App 取设备凭证。
     * 由 Kit 实现（provider 调用）；CLI 调试时可以为 null。
     */
    public interface Authorizer {
        /** 取授权信息：server / device_id / credential / credential_expires_at 等；失败返回 null。 */
        Map<String, Object> fetch();

        /** 续期后回写轮换的新凭证。 */
        void update(String credential, long expiresAt);

        /** 回写 MQTT 连接状态，供 App 设置页展示。 */
        void report(boolean connected, String error);

        /** 收到 nudge，让 App 立刻 pull（App 负责通知与提醒）。 */
        void nudge();

        /** 数据变更信号：seq 与受影响工作区（逗号分隔），让 App 立即跑 op 同步。 */
        void sync(long seq, String workspacesCsv);
    }

    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 20;
    private static final long TOKEN_MARGIN_MS = 60_000L;
    private static final long TICKET_MARGIN_MS = 60_000L;
    private static final long CREDENTIAL_MARGIN_MS = 86_400_000L;
    /**
     * §7.2 自适应兜底：在线时 15 分钟才 pull 一次（推送是主路径，轮询只防信号丢失）；
     * 面板可见时用户在看着，降到 30 秒；离线不轮询——onOnline 会立即补一次。
     */
    private static final long SAFETY_PULL_MS = 15L * 60_000L;
    /**
     * 推送不通时的兜底拉取间隔。
     *
     * MQTT 连不上（broker 拒绝、1883 被挡）并不代表网络不可用——HTTP 的 8001 往往是通的。
     * 间隔放长一点：真断网时也不至于每 30 秒空转一次。
     */
    private static final long OFFLINE_PULL_MS = 5L * 60_000L;
    /** lastPullAt 落在这个窗口内，就认为拉取通道是新鲜的，状态不该再报「正在连接」。 */
    private static final long PULL_FRESH_MS = 10L * 60_000L;
    /** 重放队列时只看这个时间窗内的消息，更早的只留档（避免一次弹出大量旧通知）。 */
    private static final long REPLAY_MAX_AGE_MS = 10L * 60L * 1000L;
    private static final long SAFETY_TICK_MS = 30_000L;
    private volatile boolean uiVisible;
    private volatile StateNotifier stateNotifier;
    private String lastNotifiedLine;
    /** §7.7：上一次写入日志的通道结论与时间，状态不变时最多 5 分钟一行。 */
    private volatile String lastStateLine = "";
    private volatile long lastStateLogAt;

    private static final String K_DEVICE_ID = "device_id";
    /** §5.1：device_id + 票据 + 过期时刻 + broker 端点，加密后落盘，冷启动免一次 HTTP。 */
    private static final String K_TICKET = "device_ticket";
    /** §5.2：退避带 jitter，连续失败这么多次就认定票据层可能有问题，强制走一次完整续期。 */
    private static final int FAIL_FORCE_REFRESH = 3;
    private static final String K_CURSOR = "cursor";
    private static final String K_ACCESS = "access";
    private static final String K_ACCESS_EXP = "access_exp";
    private static final String K_REFRESH = "refresh";
    private static final String K_REFRESH_EXP = "refresh_exp";
    private static final String K_CREDENTIAL = "credential";
    /**
     * 应用令牌（`dshapp_`）：由待办 App 代插件申请后经 provider 转发。
     *
     * 插件的常态是「只有设备凭证、没有账号 token」，而服务端明确不允许设备票据调 /push，
     * 所以「测试通知」这类需要主动推送的动作只能用它。服务端该表不过期、只可吊销，
     * 因此插件这边不需要续期，被吊销后 App 会下发空串，届时清掉本地即可。
     */
    private static final String K_APP_TOKEN = "app_token";
    private static final String K_CREDENTIAL_EXP = "credential_exp";
    private static final String K_SERVER = "server";

    private volatile Config cfg;
    private final HttpApi api;
    private final Transport transport;
    private final Store store;
    private final Scheduler sched;
    private final Log log;
    private final Applier applier;
    private final Queue queue;
    /** 已展示但还没 ack 的 seq（队列重放产生的）。下一次 ack 一并带上。 */
    private final java.util.List<Long> replayAcks = new java.util.ArrayList<Long>();

    private volatile boolean running;
    private volatile boolean pulling;
    private volatile boolean online;
    /** 防重入：同一时刻只允许一个 attempt（ensureToken 里是阻塞网络调用）。 */
    private final AtomicBoolean attempting = new AtomicBoolean(false);
    /** 同一时刻只挂一个退避重连任务。 */
    private final AtomicBoolean reconnectPending = new AtomicBoolean(false);
    /** 手动重连合并：连点多下只算一次。 */
    private final AtomicBoolean kickPending = new AtomicBoolean(false);
    private volatile ScheduledFuture<?> reconnectFuture;

    private volatile String access;
    private volatile long accessExp;
    private volatile String refreshToken;
    private volatile String credential;
    private volatile String appToken;
    private volatile long credentialExp;
    private volatile HttpApi.Device device;
    private volatile Authorizer authorizer;
    private volatile long cursor;
    private volatile String lastError = "";
    private volatile long lastNudgeAt;
    private volatile long lastPullAt;
    private volatile long pulledCount;
    private volatile long appliedCount;
    private volatile long ackedCount;
    private volatile long reconnectDelay = 2000L;
    /** 连续连接失败次数：成功一次归零（§5.2/§5.3）。 */
    private volatile int failStreak;
    /**
     * 终态：服务端已吊销本设备（`device_revoked`）。此时重试没有意义，只会每 60 秒打一次服务端。
     * 进终态后停止连接与一切定时任务，只有用户显式重新授权才离开（见 §5.5）。
     */
    private volatile boolean revoked;
    private volatile long lastAuthProbeAt;
    private volatile Listener listener;
    /** App 下发的设置快照：插件兜底展示提醒时据此判断静默/提前量。整体替换，不逐字段更新。 */
    private volatile SessionPreferences prefs = SessionPreferences.DEFAULT;

    public Session(Config cfg, HttpApi api, Transport transport, Store store, Scheduler sched,
                   Log log, Applier applier, Queue queue) {
        this.cfg = cfg;
        this.api = api;
        this.transport = transport;
        this.store = store;
        this.sched = sched;
        this.log = log;
        this.applier = applier;
        this.queue = queue;
        this.cursor = store.getLong(K_CURSOR, 0);
        this.access = store.getString(K_ACCESS, null);
        this.accessExp = store.getLong(K_ACCESS_EXP, 0);
        // §5.5：插件只持设备凭证。旧版本把账号级 refresh_token 明文落在 prefs.json，
        // 它的权限比设备凭证大（能换 access、能导全量数据），留着会让「撤销」形同虚设。
        // 升级后首次启动直接清掉，不迁移、不留副本。
        if (store.getString(K_REFRESH, null) != null) {
            store.put(K_REFRESH, null);
            store.put(K_REFRESH_EXP, null);
            store.saveIfDirty();
            log.w("session", "已清除旧版遗留的 refresh_token：插件不再持有账号级凭证");
        }
        this.refreshToken = null;
        this.credential = Secret.open(store.getString(K_CREDENTIAL, null));
        this.credentialExp = store.getLong(K_CREDENTIAL_EXP, 0);
        this.appToken = store.getString(K_APP_TOKEN, null);
        api.setServer(store.getString(K_SERVER, cfg.server));
        transport.addListener(new Transport.Listener() {
            @Override
            public void onState(Transport.State state, String detail) {
                if (state == Transport.State.ONLINE) {
                    sched.run(new Runnable() {
                        @Override
                        public void run() {
                            onOnline();
                        }
                    });
                } else if (state == Transport.State.OFFLINE) {
                    sched.run(new Runnable() {
                        @Override
                        public void run() {
                            onOffline(detail);
                        }
                    });
                }
            }

            @Override
            public void onMessage(final String topic, final byte[] payload) {
                // 注意：必须写 Session.this，否则这里会无限递归到监听器自己的 onMessage。
                sched.run(new Runnable() {
                    @Override
                    public void run() {
                        Session.this.onMessage(topic, payload);
                    }
                });
            }

            @Override
            public void onError(String detail) {
                lastError = detail == null ? "" : detail;
                fireStatus();
                // 撤销后 broker 会先于 HTTP 拒绝：MQTT 认证失败本身不带 409，主动问一次服务端。
                // 节流 30 秒，避免网络抖动时把「认证失败」放大成请求风暴。
                if (looksLikeAuthFailure(detail) && System.currentTimeMillis() - lastAuthProbeAt > 30_000L) {
                    lastAuthProbeAt = System.currentTimeMillis();
                    sched.run(new Runnable() {
                        @Override
                        public void run() {
                            if (!revoked && hasCredential()) refreshWithCredential();
                        }
                    });
                }
            }
        });
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /** 注入 App 桥（provider）。必须在 start() 之前调用才能走「凭证优先」路径。 */
    public void setAuthorizer(Authorizer authorizer) {
        this.authorizer = authorizer;
    }

    /** 当前是否持有设备凭证（持有则完全不需要账号密码/refresh token）。 */
    public boolean hasCredential() {
        return credential != null && !credential.isEmpty();
    }

    /** 配置重载：只换配置对象，连接由调用方 kick() 重新建立。 */
    public void setConfig(Config cfg) {
        this.cfg = cfg;
    }

    // ------------------------------------------------------------ 生命周期

    public void start() {
        if (revoked) {
            // 终态下唯一的出口：App 重新启用会签发新凭证，这里问一次就能拿到。
            if (!loadAuthorization()) {
                lastError = "已在 App 中撤销推送权限，重新启用后才会恢复";
                log.w("session", lastError);
                fireStatus();
                return;
            }
            leaveRevoked();
        }
        if (!cfg.hasServer() && !hasCredential() && !loadAuthorization()) {
            lastError = "还没授权：请在待办 App 的设置里启用输入法通道";
            log.w("session", lastError);
            fireStatus();
            return;
        }
        if (!cfg.autoConnect && !hasCredential()) {
            lastError = "auto_connect=false，等待手动连接";
            fireStatus();
            return;
        }
        running = true;
        log.i("session", "启动：server=" + cfg.server + " device=" + deviceId());
        sched.run(new Runnable() {
            @Override
            public void run() {
                attempt();
            }
        });
        sched.every(new Runnable() {
            @Override
            public void run() {
                safetyTick();
            }
        }, SAFETY_TICK_MS, SAFETY_TICK_MS);
    }

    /**
     * §7.2：每 30 秒判一次「该不该兜底 pull」，判断本身不发请求。
     *
     * 别只看 {@code online}：MQTT 连不上（broker 拒绝 / 1883 被挡 / 服务器没开）时，
     * HTTP 拉取往往还是好的。早先这里 `!online` 直接 return，后果是推送一断，
     * 数据就永久停在最后一次 pull —— 用户看到「明明有数据，状态却一直说正在连接」。
     */
    private void safetyTick() {
        if (!running || revoked) return;
        long now = System.currentTimeMillis();
        long interval = online
                ? (uiVisible ? 30_000L : SAFETY_PULL_MS)
                : (uiVisible ? 60_000L : OFFLINE_PULL_MS);
        if (now - lastPullAt < interval) return;
        pullNow(online ? "safety" : "offline-safety");
    }

    /** 面板打开/关闭时由 Ui 告知：可见期间缩短兜底间隔（§7.2）。 */
    public void setUiVisible(boolean visible) {
        this.uiVisible = visible;
    }

    /** 面板上的「重新授权」：清终态后重新走一次授权与连接。 */
    public void reauthorize() {
        if (!revoked) {
            kick();
            return;
        }
        sched.run(new Runnable() {
            @Override
            public void run() {
                if (!loadAuthorization()) {
                    lastError = "App 里还没重新启用输入法通道";
                    log.w("session", lastError);
                    fireStatus();
                    return;
                }
                leaveRevoked();
                running = true;
                attempt();
            }
        });
    }

    private void leaveRevoked() {
        revoked = false;
        lastError = "";
        log.i("session", "已离开撤销终态，重新授权成功");
    }

    /** Paho 的「Not authorized」= CONNACK rc=5；不同版本措辞不同，两种都认。 */
    private static boolean looksLikeAuthFailure(String detail) {
        if (detail == null || detail.isEmpty()) return false;
        String s = detail.toLowerCase(java.util.Locale.ROOT);
        return s.contains("not authorized") || s.contains("code=5") || s.contains("not_authorized");
    }

    private boolean isRevokedError(HttpApi.ApiException e) {
        return e != null && ("device_revoked".equals(e.code) || e.status == 409);
    }

    /**
     * 撤销终态：清凭证与 device_id、停连接与定时任务。
     * 重试没有意义 —— 服务端对这台设备的注册/签发/续期一律 409。
     */
    private void enterRevoked(String detail) {
        if (revoked) return;
        revoked = true;
        running = false;
        online = false;
        cancelReconnect();
        clearCredential();
        access = null;
        accessExp = 0;
        refreshToken = null;
        device = null;
        store.put(K_DEVICE_ID, null);
        store.put(K_TICKET, null);
        store.put(K_ACCESS, null);
        store.put(K_ACCESS_EXP, null);
        store.put(K_REFRESH, null);
        store.put(K_REFRESH_EXP, null);
        store.saveIfDirty();
        lastError = "已在 App 中撤销推送权限";
        try {
            transport.disconnect();
        } catch (Throwable ignored) {
        }
        notifyCredentialInvalid();
        fireStatus();
        log.w("session", "设备已被撤销，进入终态：" + detail);
    }

    public boolean isRevoked() {
        return revoked;
    }

    public void stop() {
        running = false;
        online = false;
        cancelReconnect();
        try {
            transport.disconnect();
        } catch (Throwable ignored) {
        }
        store.put(K_CURSOR, Long.valueOf(cursor));
        store.saveIfDirty();
        fireStatus();
    }

    /** 立刻拉一次（面板按钮 / 手动同步）。 */
    public void syncNow() {
        sched.run(new Runnable() {
            @Override
            public void run() {
                if (!running) {
                    running = true;
                    attempt();
                    return;
                }
                pullNow("manual");
            }
        });
    }

    /** 立刻重连（切网、手动重连、面板按钮）；多次触发合并成一次。 */
    public void kick() {
        if (!running) {
            running = true;
        }
        reconnectDelay = 2000L;
        if (!kickPending.compareAndSet(false, true)) return;
        log.i("session", "手动重连");
        sched.run(new Runnable() {
            @Override
            public void run() {
                kickPending.set(false);
                try {
                    transport.disconnect();
                } catch (Throwable ignored) {
                }
                online = false;
                cancelReconnect();
                attempt();
            }
        });
    }

    /** 剪贴板上行：best-effort，失败不重试（服务端默认也不落库）。 */
    public void sendClip(final String text, final String fp) {
        if (!cfg.clipEnabled) {
            log.w("session", "剪贴板上行跳过：config 里 clip_enabled=false");
            return;
        }
        if (text == null || text.isEmpty()) {
            log.w("session", "剪贴板上行跳过：文本为空");
            return;
        }
        sched.run(new Runnable() {
            @Override
            public void run() {
                // 必须走 ensureAuth（设备凭证优先）：插件常态是「只有设备凭证、没有账号 token」，
                // 早先这里调 ensureToken，只看 access/refresh，于是上行永远被判「还没登录」。
                if (!ensureAuth() || !ensureDevice()) {
                    log.w("session", "剪贴板上行跳过：授权/设备未就绪");
                    fireStatus();
                    return;
                }
                try {
                    // 优先用设备票据上行：服务端把票据里的设备当「来源」，不会回声给它。
                    // 用户 token 没有来源身份，只能退化成「不传 device_id」（服务端发给所有在线设备）。
                    HttpApi.Device dev = device;
                    Map<String, Object> out;
                    if (dev != null && dev.ticket != null && !dev.ticket.isEmpty()) {
                        out = api.clipAsDevice(dev.deviceId, dev.ticket, text, fp, null);
                    } else {
                        out = api.clip(access, null, text, fp, null);
                    }
                    log.i("session", "剪贴板上行 delivered=" + Json.lng(out, "delivered", 0)
                            + " stored=" + Json.bool(out, "stored", false));
                } catch (HttpApi.ApiException e) {
                    if (e.status == 401) {
                        access = null;
                        store.put(K_ACCESS, null);
                        store.saveIfDirty();
                    }
                    lastError = "剪贴板上行失败：" + e.getMessage();
                    log.w("session", lastError);
                }
            }
        });
    }

    /** 当前设备号（没注册成功时可能是空）。 */
    public String deviceIdText() {
        HttpApi.Device d = device;
        if (d != null) return d.deviceId;
        String id = deviceId();
        return id == null ? "" : id;
    }

    /** 自检：给自己推一条通知，验证「服务端 → nudge → pull → 通知」整条链。 */
    public void selfTestPush() {
        selfTestPush(7);
    }

    /** 自检推送：带等级，用来验证「等级只影响提醒方式，不影响送达」。 */
    public void selfTestPush(final int level) {
        sched.run(new Runnable() {
            @Override
            public void run() {
                try {
                    // 服务端不允许设备票据调 /push（tests/test_dsh_push.py 有断言守住这条
                    // 边界），而插件常态只有设备凭证。所以优先用 App 代为申请并转发的应用
                    // 令牌（Bearer）；没有再退回账号 token（老部署/CLI 调试才有）。
                    if (!ensureDevice()) {
                        fireStatus();
                        return;
                    }
                    Map<String, Object> payload = Json.obj(
                            "title", "dsh-kit 自检 L" + Levels.clamp(level),
                            "body", "收到这条说明 nudge → pull → 通知 都通了",
                            "level", Integer.valueOf(Levels.clamp(level)));
                    String token = appToken;
                    if (token != null && !token.isEmpty()) {
                        api.push(token, deviceId(), "notify", payload, null);
                    } else if (ensureToken()) {
                        api.push(access, deviceId(), "notify", payload, null);
                    } else {
                        fireStatus();
                        return;
                    }
                    log.i("session", "自检推送已发出");
                } catch (HttpApi.ApiException e) {
                    if (e.status == 401 || e.status == 403) {
                        // 令牌被吊销或无效：清本地，下次 dsh_authorize 会重新取。
                        // 若 App 那边也还留着，下次仍会下发同一条 —— 那时由 App 负责同步清理。
                        appToken = null;
                        store.put(K_APP_TOKEN, null);
                        store.saveIfDirty();
                    }
                    lastError = "自检推送失败：" + e.getMessage();
                    fireStatus();
                }
            }
        });
    }

    // ------------------------------------------------------------ 连接

    private void attempt() {
        if (revoked) return;
        if (!running || online) return;
        if (!attempting.compareAndSet(false, true)) return;
        try {
            if (!ensureAuth()) {
                failStreak++;
                scheduleReconnect();
                return;
            }
            if (!ensureDevice()) {
                failStreak++;
                scheduleReconnect();
                return;
            }
            final HttpApi.Device d = device;
            if (d == null) {
                scheduleReconnect();
                return;
            }
            lastError = "";
            fireStatus();
            transport.connect(new Transport.Credentials() {
                @Override
                public String host() {
                    return d.host;
                }

                @Override
                public int port() {
                    return d.port;
                }

                @Override
                public boolean tls() {
                    return d.tls;
                }

                @Override
                public String clientId() {
                    return d.deviceId;
                }

                @Override
                public String username() {
                    return d.username;
                }

                @Override
                public String password() {
                    return d.ticket;
                }

                @Override
                public String topicIn() {
                    return d.topicIn;
                }

                @Override
                public int keepAlive() {
                    return cfg.keepAlive;
                }
            });
        } catch (Throwable t) {
            lastError = t.getClass().getSimpleName() + ": " + t.getMessage();
            log.e("session/attempt", t);
            failStreak++;
            scheduleReconnect();
        } finally {
            attempting.set(false);
        }
    }

    private void onOnline() {
        if (!running) return;
        if (online) {
            // connect/disconnect 交错时 Paho 可能回调两次，第二次只记一行，别重复订阅/拉取
            log.i("session", "忽略重复的 MQTT 连接回调");
            return;
        }
        online = true;
        reconnectDelay = 2000L;
        failStreak = 0;
        lastError = "";
        log.i("session", "MQTT 已连接 " + (device == null ? "" : device.host + ":" + device.port));
        fireStatus();
        reportState(true, "");
        pullNow("connected");
    }

    private void onOffline(String detail) {
        if (!online && !running) return;
        online = false;
        if (detail != null && !detail.isEmpty()) lastError = detail;
        log.w("session", "MQTT 断开：" + detail);
        // 被 broker 拒绝（rc=5 / Not authorized）也要计入失败次数。
        // 否则会死在「restoreTicket() 每次都拿回那张已被作废的票据」的循环里：
        // 连接失败发生在异步回调，attempt() 的 catch 走不到，failStreak 永远是 0，
        // 「连续失败 3 次强制完整续期」这条自愈路径根本不会触发。
        if (looksLikeAuthFailure(detail)) failStreak++;
        fireStatus();
        reportState(false, detail == null ? "" : detail);
        scheduleReconnect();
    }

    private void reportState(boolean connected, String error) {
        Authorizer a = authorizer;
        if (a == null) return;
        try {
            a.report(connected, error);
        } catch (Throwable t) {
            log.w("session", "回写通道状态失败：" + t.getMessage());
        }
    }

    private void scheduleReconnect() {
        // 终态下不再排队重连：撤销是永久的，重试只会每 60 秒打一次服务端。
        if (revoked || !running || online) return;
        if (!reconnectPending.compareAndSet(false, true)) return;
        // §5.2：delay = min(base * 2^n, 60s) * (0.7 + random*0.6)
        // jitter 是为了让「服务端重启后所有设备同时重连」摊开，避免每次故障都踩同一个尖峰
        long base = reconnectDelay;
        reconnectDelay = Math.min(reconnectDelay * 2, 60_000L);
        long delay = (long) (base * (0.7 + Math.random() * 0.6));
        log.i("session", "将在 " + delay + "ms 后重连");
        reconnectFuture = sched.delayFuture(new Runnable() {
            @Override
            public void run() {
                reconnectPending.set(false);
                attempt();
            }
        }, delay);
    }

    /** 作废排队中的退避重连（手动重连、停止时调用）。 */
    private void cancelReconnect() {
        ScheduledFuture<?> f = reconnectFuture;
        reconnectFuture = null;
        if (f != null) f.cancel(false);
        reconnectPending.set(false);
    }

    /** 鉴权只有一条路：设备凭证；没有就向 App 要一次授权（§5.5 起不再走账号密码）。 */
    private boolean ensureAuth() {
        if (hasCredential()) return true;
        if (loadAuthorization()) return true;
        return ensureToken();
    }

    /** 取授权失败后隔多久再敲一次 App 的门（多半是还在冷启动）。 */
    private static final long AUTH_RETRY_DELAY_MS = 400L;

    /**
     * 从 App（provider）取授权信息；成功返回 true。
     *
     * provider 那边会区分失败原因（见 {@code TodoClient.Failure}），拿不到时返回带
     * {@code _failure} 的 map。这里据此：
     * 1. 值得重试的（App 没就绪 / 超时）立刻再敲一次——这次调用本身就是唤醒；
     * 2. 其它原因直接如实报，不再把「App 没响应」说成「未授权」。
     */
    private boolean loadAuthorization() {
        Authorizer a = authorizer;
        if (a == null) return false;
        Map<String, Object> info = fetchAuthorization(a);
        if (info == null) return false;
        String failure = Json.str(info, "_failure", "");
        if (isRetryableFailure(failure)) {
            // 第一次失败通常是待办 App 正在冷启动：ContentProvider 调用已经把它拉起来了，
            // 隔一下再问一次，比干等下一轮重连（几十秒起）快得多。
            log.w("session", "取授权没成功（" + failure + "），重试一次");
            try {
                Thread.sleep(AUTH_RETRY_DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            info = fetchAuthorization(a);
            if (info == null) return false;
            failure = Json.str(info, "_failure", "");
        }
        if (!failure.isEmpty()) {
            // 以前一律打「未授权」：用户明明授权过也看到这句，根本不知道该去点哪里。
            lastError = describeAuthFailure(failure);
            log.w("session", lastError);
            return false;
        }
        String server = Json.str(info, "server", "");
        if (!server.isEmpty()) {
            api.setServer(server);
            store.put(K_SERVER, server);
        }
        String id = Json.str(info, "device_id", "");
        if (!id.isEmpty()) store.put(K_DEVICE_ID, id);
        String cred = Json.str(info, "credential", "");
        if (!cred.isEmpty()) {
            saveCredential(cred, Json.lng(info, "credential_expires_at", 0));
        }
        // 应用令牌走同一趟授权：走到这里说明 fetch 成功（失败已提前 return），
        // 因此「拿到空串」就是 App 明确表示没有/已吊销 —— 必须清本地，
        // 否则插件会继续拿着一条服务端已作废的令牌去推送。
        String appTok = Json.str(info, K_APP_TOKEN, "");
        if (!appTok.isEmpty()) {
            if (!appTok.equals(appToken)) {
                appToken = appTok;
                store.put(K_APP_TOKEN, appTok);
                store.saveIfDirty();
            }
        } else if (appToken != null) {
            appToken = null;
            store.put(K_APP_TOKEN, null);
            store.saveIfDirty();
            log.i("session", "应用令牌已失效（App 侧未下发），不再用于推送");
        }
        prefs = SessionPreferences.of(
                Json.bool(info, "notifications", true),
                Json.bool(info, "dnd_enabled", false),
                Json.str(info, "dnd_start", "22:00"),
                Json.str(info, "dnd_end", "08:00"),
                Json.integer(info, "reminder_lead", 0));
        store.saveIfDirty();
        return hasCredential();
    }

    private Map<String, Object> fetchAuthorization(Authorizer a) {
        try {
            return a.fetch();
        } catch (Throwable t) {
            lastError = "读取输入法授权失败：" + t.getMessage();
            log.w("session", lastError);
            return null;
        }
    }

    /** 只有「App 还没就绪」值得马上重试；被拒/没授权重试也没用。 */
    private static boolean isRetryableFailure(String failure) {
        return "NO_PROVIDER".equals(failure) || "TIMEOUT".equals(failure);
    }

    private static String describeAuthFailure(String failure) {
        if ("TIMEOUT".equals(failure)) return "待办 App 响应超时（已重试）";
        if ("NO_PROVIDER".equals(failure)) return "待办 App 未就绪（已重试）";
        if ("REJECTED".equals(failure)) return "待办 App 拒绝调用（版本不匹配？）";
        return "待办 App 未授权输入法通道";
    }

    private void saveCredential(String value, long expiresAt) {
        credential = value;
        credentialExp = expiresAt;
        store.put(K_CREDENTIAL, value == null || value.isEmpty() ? null : Secret.seal(value));
        store.put(K_CREDENTIAL_EXP, Long.valueOf(expiresAt));
        store.saveIfDirty();
        Authorizer a = authorizer;
        if (a != null && value != null && !value.isEmpty()) {
            try {
                a.update(value, expiresAt);
            } catch (Throwable t) {
                log.w("session", "回写凭证失败：" + t.getMessage());
            }
        }
    }

    private void clearCredential() {
        credential = null;
        credentialExp = 0;
        store.put(K_CREDENTIAL, null);
        store.put(K_CREDENTIAL_EXP, null);
        store.saveIfDirty();
    }

    /**
     * 兜底鉴权：只用于「既没有设备凭证、也读不到 App 授权」的历史路径。
     * §5.5 起废弃 `cfg.autoLogin()`（账号密码明文保存、且比设备凭证权限大），
     * 这里不再主动登录，只报一次错，让上层去 App 重新授权。
     */
    private boolean ensureToken() {
        long now = System.currentTimeMillis();
        if (access != null && accessExp - now > TOKEN_MARGIN_MS) return true;
        lastError = "没有可用凭据，请在待办 App 中授权输入法通道";
        log.w("session", lastError);
        return false;
    }

    /**
     * §5.1：票据持久化。device_id + 票据 + 过期时刻 + broker 端点整段加密存 prefs。
     *
     * 目的只有一个：正常冷启动（票据还没过期）不要再打一次 HTTP 续期。MQTT 只在 CONNECT
     * 时校验票据，连接存续期间不受影响，所以 60 分钟的票足以覆盖常规重连。
     */
    private void saveTicket(HttpApi.Device d) {
        if (d == null || d.ticket == null || d.ticket.isEmpty()) return;
        Map<String, Object> m = Json.obj(
                "device_id", d.deviceId,
                "ticket", Secret.seal(d.ticket),
                "exp", Long.valueOf(d.ticketExpiresAt),
                "host", d.host,
                "port", Integer.valueOf(d.port),
                "tls", Boolean.valueOf(d.tls),
                "username", d.username,
                "topic_in", d.topicIn,
                "topic_out", d.topicOut);
        store.put(K_TICKET, m);
        store.saveIfDirty();
    }

    /** 从 prefs 恢复上次的票据；票还剩 60 秒以上才算可用。 */
    @SuppressWarnings("unchecked")
    private boolean restoreTicket() {
        Object raw = store.snapshot().get(K_TICKET);
        if (!(raw instanceof Map)) return false;
        Map<String, Object> m = (Map<String, Object>) raw;
        long exp = Json.lng(m, "exp", 0);
        if (exp - System.currentTimeMillis() <= TICKET_MARGIN_MS) return false;
        String ticket = Secret.open(Json.str(m, "ticket", ""));
        String id = Json.str(m, "device_id", "");
        String host = Json.str(m, "host", "");
        if (ticket == null || ticket.isEmpty() || id.isEmpty() || host.isEmpty()) return false;
        device = new HttpApi.Device(id, ticket, exp, host,
                Json.integer(m, "port", 1883), Json.bool(m, "tls", false),
                Json.str(m, "username", ""), Json.str(m, "topic_in", ""),
                Json.str(m, "topic_out", ""));
        log.i("session", "复用上次的票据（" + (exp - System.currentTimeMillis()) / 1000 + "s 后过期），跳过续期");
        return true;
    }

    private void clearTicket() {
        store.put(K_TICKET, null);
        store.saveIfDirty();
    }

    /** 只持久化 access，**不落盘 refresh_token**：账号级凭证不进插件目录（§5.5）。 */
    private void saveTokens(HttpApi.Tokens t) {
        access = t.access;
        accessExp = t.accessExpiresAt;
        refreshToken = null;
        store.put(K_ACCESS, t.access);
        store.put(K_ACCESS_EXP, Long.valueOf(t.accessExpiresAt));
        store.saveIfDirty();
    }

    private boolean ensureDevice() {
        HttpApi.Device d = device;
        long now = System.currentTimeMillis();
        if (d == null && failStreak < FAIL_FORCE_REFRESH) restoreTicket();
        d = device;
        // 连续失败到阈值时不再信本地票：票可能已被服务端提前作废，续一次拿到确定的答案
        if (failStreak < FAIL_FORCE_REFRESH && d != null && d.ticketExpiresAt - now > TICKET_MARGIN_MS) {
            return true;
        }

        // 凭证优先：不需要账号密码，也不占用账号 refresh token。
        if (hasCredential()) {
            if (refreshWithCredential()) return true;
            // 续期失败时先照旧找 App 换一张新凭证（本地这张可能只是旧了）。
            if (loadAuthorization() && refreshWithCredential()) return true;
            // 还没成，但本地凭证仍在 = 网络/服务端问题，不是凭证失效。
            // 早先这里无条件改成「凭证已失效，请去 App 重新授权」，可那时 App 往往也连不上
            // （包可见性），用户被指去一个根本走不通的入口，越修越懵。
            // 只有 refreshWithCredential() 收到 401/invalid_credential 才会真的 clearCredential()。
            if (hasCredential()) {
                log.w("session", "设备续期没成功，但凭证还在，按网络问题重试：" + lastError);
                return false;
            }
            lastError = "设备凭证已失效，请在待办 App 中重新授权输入法通道";
            log.w("session", lastError);
            return false;
        }

        try {
            d = api.registerDevice(access, deviceId(), cfg.deviceName, "ime");
            device = d;
            store.put(K_DEVICE_ID, d.deviceId);
            store.saveIfDirty();
            saveTicket(d);
            log.i("session", "设备就绪（账号票据）：" + d.deviceId + " broker=" + d.host + ":" + d.port);
            return true;
        } catch (HttpApi.ApiException e) {
            if (e.status == 401) {
                access = null;
                accessExp = 0;
                store.put(K_ACCESS, null);
                store.saveIfDirty();
            } else if ("device_revoked".equals(e.code)) {
                // 同一台设备被吊销：换 id 重注册只会在服务端再撞一次 409，直接进终态。
                enterRevoked(e.getMessage());
                return false;
            } else if (e.status == 404 || e.status == 409
                    || "device_not_found".equals(e.code)) {
                // 旧设备被吊销/不属于本账号：换一个新的 device_id 再来
                log.w("session", "设备注册被拒(" + e.code + ")，换新 device_id");
                device = null;
                store.put(K_DEVICE_ID, null);
                clearTicket();
                store.saveIfDirty();
            }
            lastError = "设备注册失败：" + e.getMessage();
            log.w("session", lastError);
            return false;
        }
    }

    /** 用设备凭证换票据；成功则轮换并持久化新凭证。 */
    private boolean refreshWithCredential() {
        String id = deviceId();
        if (id == null || id.isEmpty()) {
            lastError = "缺少 device_id，无法续期";
            return false;
        }
        try {
            HttpApi.Credential c = api.refreshDevice(id, credential);
            saveCredential(c.credential, c.credentialExpiresAt);
            device = c.endpoint;
            store.put(K_DEVICE_ID, c.deviceId);
            store.saveIfDirty();
            saveTicket(c.endpoint);
            log.i("session", "设备续期成功：" + c.deviceId + " broker="
                    + c.endpoint.host + ":" + c.endpoint.port);
            return true;
        } catch (HttpApi.ApiException e) {
            if (isRevokedError(e)) {
                enterRevoked(e.getMessage());
                return false;
            }
            if (e.status == 401 || "invalid_credential".equals(e.code)) {
                clearCredential();
                notifyCredentialInvalid();
            }
            lastError = "设备续期失败：" + e.getMessage();
            log.w("session", lastError);
            return false;
        } catch (Throwable t) {
            lastError = "设备续期异常：" + t.getMessage();
            log.e("session/credential", t);
            return false;
        }
    }

    /** 告诉 App 本机凭证已失效：App 清掉映射，下次 dsh_authorize 重新签发。 */
    private void notifyCredentialInvalid() {
        Authorizer a = authorizer;
        if (a == null) return;
        try {
            a.update("", 0L);
            log.i("session", "已通知 App 凭证失效，等待重新授权");
        } catch (Throwable t) {
            log.w("session", "通知 App 凭证失效失败：" + t.getMessage());
        }
    }

    private String deviceId() {
        String id = store.getString(K_DEVICE_ID, null);
        if (id != null && !id.isEmpty()) return id;
        if (cfg.deviceId != null && !cfg.deviceId.isEmpty()) return cfg.deviceId;
        return null; // 交给服务端生成，注册成功后落库
    }

    // ------------------------------------------------------------ 入站消息

    private void onMessage(String topic, byte[] payload) {
        if (payload == null) return;
        log.d("session", "入站消息 " + payload.length + "B topic=" + topic);
        String raw;
        try {
            raw = new String(payload, "UTF-8");
        } catch (Throwable t) {
            return;
        }
        Protocol.Nudge nudge = Protocol.parseNudge(raw);
        if (nudge != null) {
            lastNudgeAt = System.currentTimeMillis();
            log.i("session", "收到 nudge " + nudge);
            Authorizer a = authorizer;
            if (a != null) {
                try {
                    a.nudge();
                } catch (Throwable t) {
                    log.w("session", "唤醒 App 失败：" + t.getMessage());
                }
            }
            pullNow("nudge");
            return;
        }
        // 数据变更信号：插件自己不跑 op 同步，转给 App 让它立即 pull。
        if (raw.indexOf("\"t\":\"sync\"") >= 0) {
            long seq = 0L;
            StringBuilder ws = new StringBuilder();
            try {
                Map<String, Object> obj = Json.asObject(Json.parse(raw));
                seq = Json.lng(obj, "seq", 0L);
                for (Object item : Json.asArray(obj.get("ws"))) {
                    if (!(item instanceof String) || ((String) item).isEmpty()) continue;
                    if (ws.length() > 0) ws.append(',');
                    ws.append((String) item);
                }
            } catch (Throwable t) {
                log.w("session", "解析 sync 信号失败：" + t.getMessage());
            }
            log.i("session", "收到数据变更信号 seq=" + seq + " ws=" + ws);
            Authorizer a = authorizer;
            if (a != null) {
                try {
                    a.sync(seq, ws.toString());
                } catch (Throwable t) {
                    log.w("session", "转发同步信号失败：" + t.getMessage());
                }
            }
            return;
        }
        Protocol.Clip clip = Protocol.parseClip(raw);
        if (clip != null) {
            boolean ok = false;
            try {
                ok = applier != null && applier.apply("clip", clip.id, clip.payloadJson, true);
            } catch (Throwable t) {
                log.e("session/clip", t);
            }
            log.i("session", "直传剪贴板 " + (ok ? "已应用" : "未处理") + " id=" + clip.id);
            return;
        }
        log.w("session", "未知消息，忽略（" + raw.length() + "B）");
    }

    /**
     * 重放队列里没 done 的消息（§7.3）。覆盖的是「落盘成功、还没展示就被杀」
     * 这个窗口：acked 但没展示会丢，展示但没 ack 只会重投，所以先落盘、后 ack。
     */
    private void replayPending() {
        if (queue == null) return;
        java.util.List<Queue.Entry> pending = queue.pending();
        if (pending.isEmpty()) return;
        log.i("session", "队列重放 " + pending.size() + " 条未完成消息");
        long cutoff = System.currentTimeMillis() - REPLAY_MAX_AGE_MS;
        for (Queue.Entry e : pending) {
            // 落盘很久还没处理掉的，多半是憋过一次故障；补弹会一次性炸出十几条旧通知，
            // 直接标完成、只留档。用户要的是「现在的提醒」，不是「过去的全部」。
            if (e.at > 0 && e.at < cutoff) {
                log.w("session", "重放过期 seq=" + e.seq + "（" + e.msgId + "），只留档不弹");
                if (queue != null) queue.markDone(e.msgId, false);
                continue;
            }
            boolean applied = false;
            try {
                applied = applier == null || applier.apply(e.kind, e.msgId, e.payload, false);
            } catch (Throwable t) {
                log.e("session/replay", t);
            }
            if (!applied) {
                log.w("session", "重放未处理 seq=" + e.seq + "，留在队列里下次再试");
                break;
            }
            if (queue != null) queue.markDone(e.msgId, false);
            synchronized (replayAcks) {
                if (e.seq > 0) replayAcks.add(Long.valueOf(e.seq));
            }
        }
    }

    private void pullNow(String reason) {
        if (pulling) {
            log.i("session", "pull(" + reason + ") 跳过：上一轮还在跑");
            return;
        }
        if (device == null) {
            log.w("session", "pull(" + reason + ") 跳过：设备未就绪");
            return;
        }
        log.i("session", "pull(" + reason + ") since=" + cursor);
        pulling = true;
        try {
            boolean deviceTicket = device.ticket != null && !device.ticket.isEmpty();
            if (!deviceTicket && !ensureToken()) return;
            replayPending();
            for (int page = 0; page < MAX_PAGES; page++) {
                HttpApi.Page result;
                try {
                    result = deviceTicket
                            ? api.pullAsDevice(device.deviceId, device.ticket, cursor, PAGE_SIZE)
                            : api.pull(access, device.deviceId, cursor, PAGE_SIZE);
                } catch (HttpApi.ApiException e) {
                    if (e.status != 401) throw e;
                    if (deviceTicket) {
                        // 设备票据过期：下一轮 attempt 会用凭证换新票据。
                        device = null;
                        throw e;
                    }
                    access = null; // 令牌过期：换一张再来一次
                    if (!ensureToken()) throw e;
                    result = api.pull(access, device.deviceId, cursor, PAGE_SIZE);
                }
                if (result.messages.isEmpty()) {
                    // 服务端库重建/重编号后 seq 会回退：游标比最新 seq 还大就永远拉不到新消息，
                    // 重置一次从头补（服务端对已 ack 的 msg_id 幂等）。
                    if (result.latestSeq > 0 && result.latestSeq < cursor) {
                        log.w("session", "服务端消息 seq 回退（latest=" + result.latestSeq
                                + " < 游标 " + cursor + "），重置游标");
                        resetCursor();
                        continue;
                    }
                    if (result.nextSeq > cursor) setCursor(result.nextSeq);
                    break;
                }
                List<Long> ackSeqs = new ArrayList<Long>();
                long maxSeq = cursor;
                // 本页有任何一条没落盘就不能推进游标。
                // 服务端 fetch_pending 同时要求「未 ack」和「seq > since_seq」，游标一旦越过，
                // 那条消息就再也取不回来 —— 这里丢的是永久数据，不是延迟。
                boolean pageComplete = true;
                for (HttpApi.Message m : result.messages) {
                    // §7.3：先落盘、再处理、最后 ack。「ack 了却没存下来」是主通道唯一不能出的错。
                    if (queue != null && !queue.append(m.seq, m.msgId, m.kind, m.payloadJson)) {
                        log.w("session", "队列写入失败，seq=" + m.seq
                                + "（不 ack，本轮不推进游标，稍后整页重投）");
                        pageComplete = false;
                        break;
                    }
                    if (m.seq > maxSeq) maxSeq = m.seq;
                    boolean applied = false;
                    try {
                        applied = applier == null || applier.apply(m.kind, m.msgId, m.payloadJson, false);
                    } catch (Throwable t) {
                        log.e("session/apply", t);
                    }
                    if (applied) {
                        // 通知会自己写 done（带真实 shown）；剪贴板等类型不写，这里兜一次。
                        // 兜底必须写 shown=false —— 早先写死 true，会让队列记录谎称
                        // 「展示过」，掩盖真正没弹出来的问题。
                        if (queue != null) queue.markDone(m.msgId, false);
                        ackSeqs.add(Long.valueOf(m.seq));
                    }
                }
                pulledCount += result.messages.size();
                // 顺序：先 ack 再推进游标。ack 幂等，崩在中间最多重复投递，不会丢。
                synchronized (replayAcks) {
                    if (!replayAcks.isEmpty()) ackSeqs.addAll(replayAcks);
                }
                if (!ackSeqs.isEmpty()) {
                    ackedCount += deviceTicket
                            ? api.ackAsDevice(device.deviceId, device.ticket, ackSeqs)
                            : api.ack(access, device.deviceId, ackSeqs);
                    synchronized (replayAcks) {
                        replayAcks.clear();
                    }
                }
                if (pageComplete) {
                    setCursor(Math.max(result.nextSeq, maxSeq));
                } else {
                    // 本页有消息没落盘：游标停在本页之前，下一轮从这条起重投。
                    // 已 ack 的几条服务端不会再发，未落盘那条的 seq 仍 > cursor，能取到。
                    log.w("session", "本页未完整落盘，游标保持在 " + cursor + "，稍后重投");
                    break;
                }
                if (!result.hasMore) break;
            }
            lastPullAt = System.currentTimeMillis();
            log.i("session", "pull 完成 cursor=" + cursor + " 累计拉取=" + pulledCount
                    + " 确认=" + ackedCount);
        } catch (HttpApi.ApiException e) {
            if (e.status == 401) {
                if (device != null && device.ticket != null && !device.ticket.isEmpty()) {
                    device = null; // 设备票据过期，下一轮换新票
                } else {
                    access = null;
                    store.put(K_ACCESS, null);
                    store.saveIfDirty();
                }
            }
            lastError = "拉取失败：" + e.getMessage();
            log.w("session", "pull(" + reason + ") " + lastError);
            // 0/5xx 是网络或服务端抖动；401 是账号/设备票据过期——都要断开重连，
            // 由 attempt() 里的 ensureDevice 换新票。只记错误不重连会让通道永久卡住。
            if (online && (e.status == 0 || e.status >= 500 || e.status == 401)) {
                try {
                    transport.disconnect();
                } catch (Throwable ignored) {
                }
                online = false;
                scheduleReconnect();
            }
        } catch (Throwable t) {
            lastError = "拉取异常：" + t.getMessage();
            log.e("session/pull", t);
        } finally {
            pulling = false;
            fireStatus();
        }
    }

    private void setCursor(long value) {
        if (value <= cursor) return;
        cursor = value;
        store.put(K_CURSOR, Long.valueOf(value));
        store.saveIfDirty();
    }

    /** 服务端 seq 回退时强行把游标打回 0（setCursor 只会前进）。 */
    private void resetCursor() {
        cursor = 0;
        store.put(K_CURSOR, Long.valueOf(0));
        store.saveIfDirty();
    }

    // ------------------------------------------------------------ 状态

    /**
     * §7.7 降级点自我诊断：主通道要能说清「我现在为什么不可靠」。
     * 只区分用户能采取不同动作的几种原因——「未连接」三个字什么也说明不了。
     */
    private String diagnose() {
        if (revoked) return "revoked";
        if (!hasCredential()) return "auth_failed";
        long now = System.currentTimeMillis();
        if (credentialExp > 0 && credentialExp <= now) return "credential_expired";
        if (!running) return "stopped";
        if (online) return "ok";
        // 推送没连上 ≠ 通道死了：HTTP 拉取刚成功过，数据就是新鲜的。
        // 这时该说「降级」，否则用户看到业务数据却被告知「正在连接」，只会以为是插件坏了。
        if (lastPullAt > 0 && now - lastPullAt < PULL_FRESH_MS) return "pull_only";
        String e = lastError == null ? "" : lastError.toLowerCase();
        if (e.contains("refused") || e.contains("连接被拒绝") || e.contains("econnrefused")) {
            return "broker_refused";
        }
        if (e.contains("timeout") || e.contains("timed out") || e.contains("unreachable")
                || e.contains("network") || e.contains("网络")
                // ConnectException / UnknownHost 也算网络不可达。早先只匹配 timeout/network，
                // 于是最常见的那条「设备续期失败：ConnectException」一路落到 default，
                // 被显示成「正在连接…」——明明连不上，界面却说在连。
                || e.contains("connectexception") || e.contains("failed to connect")
                || e.contains("unknownhost") || e.contains("unable to resolve")) {
            return "network_unreachable";
        }
        // 有具体错误就照实说，别拿「正在连接」盖掉：那会让人以为插件根本没在动。
        if (!e.isEmpty()) return "error";
        return "connecting";
    }

    /** 状态条只有一行，把 lastError 截短。 */
    private String shortError() {
        String e = lastError == null ? "" : lastError.trim();
        if (e.isEmpty()) return "连接异常（详情见日志）";
        return e.length() <= 26 ? e : e.substring(0, 26) + "…";
    }

    /** 面板顶部那行结论：用户看一眼就知道该做什么。 */
    private String diagnoseText() {
        switch (diagnose()) {
            case "revoked": return "已撤销：打开待办 App 重新授权";
            case "auth_failed": return "未授权：打开待办 App 开启输入法通道";
            case "credential_expired": return "凭证过期：打开待办 App 重新授权";
            case "stopped": return "已停止";
            case "ok": return "主通道正常（插件）";
            case "pull_only": return "推送未连：数据靠拉取更新";
            case "broker_refused": return "服务端拒绝了连接：检查地址与端口";
            case "network_unreachable": return "网络不可达：检查手机网络";
            case "error": return shortError();
            default: return "正在连接…";
        }
    }

    /** 当前插件实现的协议版本；只增不改，新能力走新字段（§3.0.1）。 */
    public static final int PROTOCOL = 1;

    /**
     * dex 发布版本（major.minor.patch），独立于 App 版本和协议号 PROTOCOL。
     * 仓库根运行 python3 tools/bump-version.py ime patch|minor|major 显式升级；构建不改号。
     * 放在 core 层，JVM 测试才能编译（Kit 依赖 Android，core 不能反向依赖它）。
     */
    public static final String PLUGIN_VERSION = "0.3.34";

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("server", api.server().isEmpty() ? cfg.server : api.server());
        out.put("username", cfg.username);
        out.put("device_id", device == null ? (deviceId() == null ? "" : deviceId()) : device.deviceId);
        out.put("broker", device == null ? "" : (device.host + ":" + device.port));
        out.put("topic_in", device == null ? "" : device.topicIn);
        out.put("cursor", Long.valueOf(cursor));
        out.put("pulled", Long.valueOf(pulledCount));
        out.put("applied", Long.valueOf(appliedCount));
        out.put("acked", Long.valueOf(ackedCount));
        out.put("last_nudge_at", Long.valueOf(lastNudgeAt));
        out.put("last_pull_at", Long.valueOf(lastPullAt));
        out.put("last_error", lastError);
        out.put("ticket_expires_at", Long.valueOf(device == null ? 0 : device.ticketExpiresAt));
        out.put("auth", hasCredential() ? "credential" : "token");
        out.put("credential_expires_at", Long.valueOf(credentialExp));
        out.put("im_authorized", Boolean.valueOf(hasCredential()));
        // 终态：面板据此显示「已在 App 中撤销推送权限」并给出重新授权入口。
        out.put("revoked", Boolean.valueOf(revoked));
        // §3.0.1 版本协商：App 据此判断插件是偏旧还是偏新，决定提示哪一侧升级。
        out.put("version", PLUGIN_VERSION);
        out.put("protocol", Integer.valueOf(PROTOCOL));
        // §3.0.1 协议只增不改：`connected` 是给判活方用的布尔值，`state` 留给界面的四态文案。
        // 之前只有 state，导致 App 的 ping 解析器读不到 connected，永远判「插件没连」。
        out.put("connected", Boolean.valueOf(online));
        // 推送断了但拉取还新鲜时是 degraded，不是 offline——两者对用户是不同结论。
        String reason = diagnose();
        out.put("state", revoked ? "revoked"
                : (!running ? "stopped"
                : (online ? "online"
                : ("pull_only".equals(reason) ? "degraded" : "offline"))));
        out.put("reason", reason);
        out.put("reason_text", diagnoseText());
        return out;
    }

    /** App 的设置快照（插件兜底时用）。 */
    public boolean notificationsEnabled() {
        return prefs.notificationsEnabled();
    }

    public boolean dndEnabled() {
        return prefs.dndEnabled();
    }

    public int reminderLead() {
        return prefs.reminderLead();
    }

    /** 免打扰判定（支持跨天）。实现见 {@link SessionPreferences#inDnd(long)}。 */
    public boolean inDnd(long nowMs) {
        return prefs.inDnd(nowMs);
    }

    public void noteApplied() {
        appliedCount++;
    }

    public Config config() {
        return cfg;
    }

    public String topicIn() {
        HttpApi.Device d = device;
        return d == null ? "" : d.topicIn;
    }

    private void fireStatus() {
        // §7.7：状态抖（重连时 online 反复翻转）不该刷日志——结论变了就记，
        // 没变就 5 分钟最多一行摘要。
        try {
            String line = diagnose() + "|" + online + "|" + revoked;
            long now = System.currentTimeMillis();
            if (!line.equals(lastStateLine) || now - lastStateLogAt >= 5L * 60_000L) {
                boolean changed = !line.equals(lastStateLine);
                lastStateLine = line;
                lastStateLogAt = now;
                log.i("diag", (changed ? "通道状态变化 → " : "通道状态摘要 → ")
                        + diagnoseText() + "（" + diagnose() + ", online=" + online + "）");
            }
        } catch (Throwable ignored) {
        }
        Listener l = listener;
        if (l != null) {
            try {
                l.onSessionChanged(status());
            } catch (Throwable t) {
                log.e("session/listener", t);
            }
        }
        // §6.7 事件驱动：连接状态变了就主动告诉 App 一次。
        // 这不是心跳——只在「结论变化」时才发，App 进程不在就没人接收、也不会被拉起，
        // 由 App 自己 5 分钟的兜底 ping 补漏。作用是让「插件回来了 App 多久知道」
        // 不依赖 ping：ping 是广播，反而会把 idle 的输入法进程唤醒，
        // 越勤越费电，方向与「主通道省资源」相反。
        StateNotifier n = stateNotifier;
        if (n != null) {
            String line2 = diagnose() + "|" + online + "|" + revoked;
            if (!line2.equals(lastNotifiedLine)) {
                lastNotifiedLine = line2;
                try {
                    n.stateChanged(online, revoked);
                } catch (Throwable t) {
                    log.e("session/notify", t);
                }
            }
        }
    }

    /** 状态变化的对外通道（由 Kit 用广播实现）。 */
    public interface StateNotifier {
        void stateChanged(boolean online, boolean revoked);
    }

    public void setStateNotifier(StateNotifier n) {
        this.stateNotifier = n;
    }
}
