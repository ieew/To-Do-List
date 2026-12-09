package com.dshkit.jvmtest;

import com.dshkit.core.Config;
import com.dshkit.core.Fingerprint;
import com.dshkit.core.HttpApi;
import com.dshkit.core.Json;
import com.dshkit.core.Log;
import com.dshkit.core.MqttTransport;
import com.dshkit.core.Protocol;
import com.dshkit.core.Scheduler;
import com.dshkit.core.Session;
import com.dshkit.core.Store;

import java.io.File;
import java.io.FileWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 端到端：真服务端 + 真 broker，跑完整「登录 → 注册设备 → 连 MQTT → nudge → pull → 应用 → ack」，
 * 再验证重连与剪贴板双向（两台设备互传）。不碰 Android，所以能在这台手机的 Ubuntu 里跑。
 *
 * 用法：`tools/e2e.sh`（自己起服务端），或手动：
 *   java -cp build/jvm:tools/lib/paho.jar com.dshkit.jvmtest.E2E http://127.0.0.1:8099 alice password123
 */
public final class E2E {

    private static int failed;
    /** 账号令牌：仅用于从外部向设备推送，模拟「别人给这台设备发通知」。 */
    private static String accountAccess;

    static final class CountingApplier implements Session.Applier {
        final List<String> notifyIds = Collections.synchronizedList(new ArrayList<String>());
        final List<String> payloads = Collections.synchronizedList(new ArrayList<String>());
        final List<String> clips = Collections.synchronizedList(new ArrayList<String>());

        @Override
        public boolean apply(String kind, String msgId, String payloadJson, boolean live) {
            if ("notify".equals(kind)) {
                notifyIds.add(msgId);
                payloads.add(payloadJson);
            } else if ("clip".equals(kind)) {
                clips.add(payloadJson);
            }
            return true;
        }
    }

    static final class Client {
        final String tag;
        final Store store;
        final Scheduler sched;
        final MqttTransport transport;
        final Session session;
        final CountingApplier applier;

        Client(String tag, File dir, Config cfg, Log log, HttpApi api, CountingApplier applier,
               Session.Authorizer authorizer) {
            this.tag = tag;
            this.applier = applier;
            this.store = new Store(new File(dir, "prefs-" + tag + ".json"));
            this.sched = new Scheduler("dsh-e2e-" + tag, log);
            this.transport = new MqttTransport(log);
            this.session = new Session(cfg, api, transport, store, sched, log, applier,
                    new com.dshkit.core.Queue(new File(dir, "queue-" + tag), log));
            // §5.5：插件不再用账号密码登录，只接受待办 App 下发的设备凭证。
            // 必须在 start() 之前注入，否则第一轮 attempt 会因「没有可用凭据」直接失败。
            session.setAuthorizer(authorizer);
            session.start();
        }

        void stop() {
            try {
                session.stop();
            } catch (Throwable ignored) {
            }
            sched.shutdown();
            transport.close();
        }
    }

    public static void main(String[] args) throws Exception {
        String base = args.length > 0 ? args[0] : "http://127.0.0.1:8099";
        String user = args.length > 1 ? args[1] : "dsh-e2e";
        String pass = args.length > 2 ? args[2] : "password123";

        File dir = new File(System.getProperty("java.io.tmpdir"), "dsh-e2e-" + System.nanoTime());
        dir.mkdirs();
        Log log = new Log(dir);
        log.i("e2e", "开始 base=" + base + " user=" + user);

        ensureUser(base, user, pass);
        Config cfg = writeConfig(dir, base, user, pass, "e2e-A");

        Session.Authorizer authA = provisionDevice(base, user, pass, "e2e-A", log);
        Client a = new Client("a", dir, cfg, log, new HttpApi(log), new CountingApplier(), authA);
        Client b = null;
        try {
            waitOnline(a.session, 20_000);

            // ---- 通知链路
            // 不用 session.selfTestPush：服务端明确不允许设备票据调 /push
            // （tests/test_dsh_push.py 有断言守这条边界），而插件常态只有设备凭证。
            // 改用账号令牌从外部推给这台设备，等价验证「服务端 → nudge → pull → 应用」。
            pushNotify(base, accountAccess, a.session.deviceIdText(), "dsh-kit 自检 L7", 7);
            waitCount(a.applier.notifyIds, 1, 15_000, "第一条推送");
            check("收到第一条通知", a.applier.notifyIds.size() == 1);
            check("通知正文是 JSON 对象", a.applier.payloads.get(0).contains("dsh-kit 自检"));
            check("L7 等级随消息到达", a.applier.payloads.get(0).contains("\"level\":7"));
            check("L7 归入最高档（悬浮+震动+响铃）",
                    com.dshkit.core.Levels.bucket(7) == com.dshkit.core.Levels.Bucket.ALERT);

            pushNotify(base, accountAccess, a.session.deviceIdText(), "dsh-kit 自检 L0", 0);
            waitCount(a.applier.notifyIds, 2, 15_000, "第二条推送（L0）");
            check("收到第二条通知", a.applier.notifyIds.size() == 2);
            check("L0 也照常送达", a.applier.payloads.get(1).contains("\"level\":0"));
            check("L0 归入静默档（不出声不悬浮）",
                    com.dshkit.core.Levels.bucket(0) == com.dshkit.core.Levels.Bucket.QUIET);

            Map<String, Object> st = a.session.status();
            check("游标已推进", Json.lng(st, "cursor", 0) > 0);
            check("已确认条数 >= 1", Json.lng(st, "acked", 0) >= 1);
            check("设备已注册", !Json.str(st, "device_id", "").isEmpty());

            // ---- 重连
            a.session.kick();
            waitOnline(a.session, 20_000);
            pushNotify(base, accountAccess, a.session.deviceIdText(), "dsh-kit 自检 L6", 6);
            waitCount(a.applier.notifyIds, 3, 15_000, "重连后的推送");
            check("重连后仍能收到", a.applier.notifyIds.size() == 3);
            check("L6 归入震动档（不响铃）",
                    com.dshkit.core.Levels.bucket(6) == com.dshkit.core.Levels.Bucket.VIBRATE);

            // ---- 自检推送：走「App 代申请、provider 转发」的应用令牌。
            // 这条路径在此之前从未被验证过——设备票据被服务端明确拒绝，而插件没有账号 token。
            a.session.selfTestPush(7);
            waitCount(a.applier.notifyIds, 4, 15_000, "自检推送");
            check("应用令牌可调 /push（自检推送到达）", a.applier.notifyIds.size() == 4);

            // ---- 剪贴板：第二台设备
            Config cfgB = writeConfig(dir, base, user, pass, "e2e-B");
            Session.Authorizer authB = provisionDevice(base, user, pass, "e2e-B", log);
            b = new Client("b", dir, cfgB, log, new HttpApi(log), new CountingApplier(), authB);
            waitOnline(b.session, 20_000);

            String clipText = "端到端剪贴板 " + System.nanoTime();
            a.session.sendClip(clipText, Fingerprint.of(clipText));
            waitCount(b.applier.clips, 1, 15_000, "剪贴板到达 B");
            check("B 收到剪贴板", b.applier.clips.size() == 1);
            check("剪贴板正文正确", clipText.equals(Protocol.clipText(b.applier.clips.get(0))));
            check("A 不回声收到自己的剪贴板", a.applier.clips.isEmpty());
        } finally {
            if (b != null) b.stop();
            a.stop();
        }

        System.out.println("\n日志目录：" + dir.getAbsolutePath());
        if (failed > 0) {
            System.out.println("E2E 失败 " + failed + " 项");
            System.exit(1);
        }
        System.out.println("E2E 全绿");
    }

    private static Config writeConfig(File dir, String base, String user, String pass, String name)
            throws Exception {
        File cfgFile = new File(dir, "config-" + name + ".json");
        FileWriter w = new FileWriter(cfgFile);
        w.write("{\"server\":\"" + base + "\",\"username\":\"" + user
                + "\",\"password\":\"" + pass + "\",\"device_name\":\"" + name + "\","
                + "\"auto_connect\":true,\"clip_enabled\":true}");
        w.close();
        return Config.load(cfgFile, null);
    }

    private static void waitOnline(Session session, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if ("online".equals(Json.str(session.status(), "state", ""))) return;
            Thread.sleep(100);
        }
        throw new IllegalStateException("等不到上线：" + Json.write(session.status()));
    }

    private static void waitCount(List<String> list, int want, long timeoutMs, String what)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (list.size() >= want) return;
            Thread.sleep(100);
        }
        throw new IllegalStateException(what + " 超时（收到 " + list.size() + " 条）");
    }

    /**
     * 模拟待办 App 侧：登录 → 注册设备 → 为该设备签发长期凭证，再交给插件。
     *
     * <p>§5.5 起插件不再持有账号密码（账号级凭证权限比设备凭证大，留着会让「撤销」
     * 形同虚设），凭证只能由 App 下发。E2E 因此必须自己走一遍账号侧流程，
     * 不能再用 username/password 直接喂给 Session——那条路在 ensureToken 里已被有意关闭。
     */
    private static Session.Authorizer provisionDevice(String base, String user, String pass,
                                                      String name, Log log) throws Exception {
        // 带纳秒后缀保证唯一：服务端对同一 device_id 重复注册的行为与本测试无关。
        String deviceId = "e2e" + System.nanoTime();
        HttpApi api = new HttpApi(log);
        api.setServer(base);
        HttpApi.Tokens tokens = api.login(user, pass, deviceId);
        accountAccess = tokens.access;
        HttpApi.Device dev = api.registerDevice(tokens.access, deviceId, name, "jvm-e2e");
        Map<String, Object> issued = issueCredential(base, tokens.access, dev.deviceId, log);
        String credential = Json.str(issued, "credential", "");
        if (credential.isEmpty()) throw new IllegalStateException("签发凭证返回里没有 credential");
        // §5.5 原始设计：应用令牌由 App 代插件申请，再经 provider 转发给插件。
        // 插件侧没有任何账号 token，/push 只能靠它（设备票据被服务端明确拒绝）。
        String appToken = createAppToken(base, tokens.access, log);
        return new FakeAuthorizer(base, dev.deviceId, credential,
                Json.lng(issued, "credential_expires_at", 0), appToken);
    }

    /** 账号侧签发设备凭证：POST /v1/dsh/devices/{id}/credential，需要 Bearer access。 */
    private static Map<String, Object> issueCredential(String base, String access, String deviceId,
                                                       Log log) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(
                base + "/v1/dsh/devices/" + deviceId + "/credential").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("Authorization", "Bearer " + access);
        conn.setRequestProperty("Content-Length", "0");
        conn.setDoOutput(true);
        conn.getOutputStream().close();
        int status = conn.getResponseCode();
        String text = readAll(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
        conn.disconnect();
        if (status != 201) {
            throw new IllegalStateException("签发设备凭证失败 HTTP " + status + " " + text);
        }
        log.i("e2e", "已为 " + deviceId + " 签发设备凭证");
        return Json.asObject(Json.parse(text));
    }

    /** 账号侧为应用创建长期推送令牌：POST /v1/dsh/apps（返回一次明文，之后只存 hash）。 */
    private static String createAppToken(String base, String access, Log log) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/v1/dsh/apps").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("Authorization", "Bearer " + access);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        java.io.OutputStream os = conn.getOutputStream();
        os.write(Json.write(Json.obj("name", "e2e-ime", "scope", "notify")).getBytes("UTF-8"));
        os.close();
        int status = conn.getResponseCode();
        String text = readAll(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
        conn.disconnect();
        if (status != 201) throw new IllegalStateException("创建应用令牌失败 HTTP " + status + " " + text);
        String token = Json.str(Json.asObject(Json.parse(text)), "token", "");
        if (token.isEmpty()) throw new IllegalStateException("创建应用令牌返回里没有 token");
        log.i("e2e", "已创建应用令牌 " + token.substring(0, Math.min(12, token.length())) + "…");
        return token;
    }

    private static String readAll(java.io.InputStream in) throws Exception {
        if (in == null) return "";
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return new String(bos.toByteArray(), "UTF-8");
    }

    /** 假 Authorizer：等价于待办 App 的 ContentProvider，只回答「设备凭证是什么」。 */
    static final class FakeAuthorizer implements Session.Authorizer {
        private final String server;
        private final String deviceId;
        private volatile String credential;
        private volatile long expiresAt;
        /** App 代插件申请的应用令牌；空串表示没有（等价于 App 侧已吊销）。 */
        private volatile String appToken;

        FakeAuthorizer(String server, String deviceId, String credential, long expiresAt) {
            this(server, deviceId, credential, expiresAt, "");
        }

        FakeAuthorizer(String server, String deviceId, String credential, long expiresAt,
                       String appToken) {
            this.server = server;
            this.deviceId = deviceId;
            this.credential = credential;
            this.expiresAt = expiresAt;
            this.appToken = appToken;
        }

        @Override
        public Map<String, Object> fetch() {
            return Json.obj(
                    "server", server,
                    "device_id", deviceId,
                    "credential", credential,
                    "credential_expires_at", Long.valueOf(expiresAt),
                    "app_token", appToken);
        }

        @Override
        public void update(String credential, long expiresAt) {
            this.credential = credential;
            this.expiresAt = expiresAt;
        }

        @Override
        public void report(boolean connected, String error) {
        }

        @Override
        public void nudge() {
        }

        @Override
        public void sync(long seq, String workspacesCsv) {
        }
    }

    private static void ensureUser(String base, String user, String pass) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/v1/auth/register")
                .openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(10000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        String body = "{\"username\":\"" + user + "\",\"password\":\"" + pass + "\"}";
        java.io.OutputStream os = conn.getOutputStream();
        os.write(body.getBytes("UTF-8"));
        os.close();
        int status = conn.getResponseCode();
        conn.disconnect();
        if (status != 201 && status != 409) {
            throw new IllegalStateException("建账号失败 HTTP " + status);
        }
    }

    /** 用账号令牌向指定设备推一条通知（服务端允许用户令牌推送，设备票据不允许）。 */
    private static void pushNotify(String base, String access, String deviceId,
                                   String title, int level) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/v1/dsh/push").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("Authorization", "Bearer " + access);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        Map<String, Object> body = Json.obj(
                "kind", "notify",
                "device_id", deviceId,
                "payload", Json.obj(
                        "title", title,
                        "body", "收到这条说明 nudge → pull → 通知 都通了",
                        "level", Integer.valueOf(level)));
        java.io.OutputStream os = conn.getOutputStream();
        os.write(Json.write(body).getBytes("UTF-8"));
        os.close();
        int status = conn.getResponseCode();
        String text = readAll(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
        conn.disconnect();
        if (status != 200) throw new IllegalStateException("推送失败 HTTP " + status + " " + text);
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            System.out.println("  ok   " + name);
        } else {
            failed++;
            System.out.println("  FAIL " + name);
        }
    }
}
