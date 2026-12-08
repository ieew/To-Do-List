package com.dshkit.core;

/**
 * App 下发的设置快照：插件兜底展示提醒时据此判断静默与提前量。
 *
 * <p>不可变。这 5 项原先各是一个 volatile 字段、由 loadAuthorization 逐个赋值，
 * 读方可能读到「dnd_enabled 已是新值、dnd_start 还是旧值」的中间态。改为整体替换后，
 * 每次读到的都是一个自洽的快照。
 */
public final class SessionPreferences {

    /** 与 App 未下发时的原行为一致：提醒开启、免打扰关闭、22:00-08:00、不提前。 */
    public static final SessionPreferences DEFAULT =
            new SessionPreferences(true, false, "22:00", "08:00", 0);

    private final boolean notificationsEnabled;
    private final boolean dndEnabled;
    private final String dndStart;
    private final String dndEnd;
    private final int reminderLead;

    private SessionPreferences(boolean notificationsEnabled, boolean dndEnabled,
                               String dndStart, String dndEnd, int reminderLead) {
        this.notificationsEnabled = notificationsEnabled;
        this.dndEnabled = dndEnabled;
        // 不把 null 归一成默认值：原实现下 null 会让 minutesOfDay 返回 -1（免打扰判定失效），
        // 归一化会静默改变行为。保持与迁移前逐字一致。
        this.dndStart = dndStart;
        this.dndEnd = dndEnd;
        this.reminderLead = reminderLead;
    }

    public static SessionPreferences of(boolean notificationsEnabled, boolean dndEnabled,
                                        String dndStart, String dndEnd, int reminderLead) {
        return new SessionPreferences(notificationsEnabled, dndEnabled,
                dndStart, dndEnd, reminderLead);
    }

    public boolean notificationsEnabled() {
        return notificationsEnabled;
    }

    public boolean dndEnabled() {
        return dndEnabled;
    }

    public int reminderLead() {
        return reminderLead;
    }

    /** 免打扰判定（支持跨天）。 */
    public boolean inDnd(long nowMs) {
        if (!dndEnabled) return false;
        int start = minutesOfDay(dndStart);
        int end = minutesOfDay(dndEnd);
        if (start < 0 || end < 0 || start == end) return false;
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(nowMs);
        int now = c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE);
        return start < end ? (now >= start && now < end) : (now >= start || now < end);
    }

    private static int minutesOfDay(String hhmm) {
        try {
            String[] parts = hhmm.split(":");
            int h = Integer.parseInt(parts[0].trim());
            int m = Integer.parseInt(parts[1].trim());
            if (h < 0 || h > 23 || m < 0 || m > 59) return -1;
            return h * 60 + m;
        } catch (Throwable t) {
            return -1;
        }
    }
}
