package com.dshkit.jvmtest;

import android.app.KeyguardManager;
import android.app.PendingIntent;
import android.content.*;
import android.os.Handler;
import android.os.PowerManager;
import com.dshkit.KitLog;
import com.dshkit.mod.*;
import java.util.*;

/** Tests production TodoNotice with deterministic time and Android service doubles. */
public final class TodoNoticeTest {
    private static final long PERIOD = 600_000L;
    private static int passed;
    private static final String CANCEL = "cancel:" + TodoNotice.TAG;
    private static final String SHOW = "show:" + TodoNotice.TAG;

    private static void check(String name, boolean ok) {
        if (!ok) throw new AssertionError(name);
        passed++;
        System.out.println("PASS " + name);
    }

    private static final class Prefs implements SharedPreferences {
        final Map<String, Boolean> values = new HashMap<>();
        final Set<OnSharedPreferenceChangeListener> listeners = new HashSet<>();
        public boolean getBoolean(String key, boolean fallback) { return values.getOrDefault(key, fallback); }
        public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { listeners.add(l); }
        public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { listeners.remove(l); }
        public Editor edit() {
            return new Editor() {
                String key; boolean value;
                public Editor putBoolean(String k, boolean v) { key=k; value=v; return this; }
                public void apply() {
                    Boolean old=values.put(key, value);
                    if (old == null || old != value) {
                        for (OnSharedPreferenceChangeListener l : new ArrayList<>(listeners))
                            l.onSharedPreferenceChanged(Prefs.this, key);
                    }
                }
            };
        }
    }
    private static final class Device extends Context {
        final Prefs prefs = new Prefs();
        final PowerManager power = new PowerManager();
        final KeyguardManager keyguard = new KeyguardManager();
        boolean missingPower, missingKeyguard, registerFail;
        int receivers;
        public SharedPreferences getSharedPreferences(String n, int m) { return prefs; }
        public Object getSystemService(String n) {
            if (POWER_SERVICE.equals(n)) return missingPower ? null : power;
            if (KEYGUARD_SERVICE.equals(n)) return missingKeyguard ? null : keyguard;
            return null;
        }
        public Intent registerReceiver(BroadcastReceiver r, IntentFilter f) {
            if (registerFail) throw new IllegalStateException();
            receivers++; return null;
        }
        public void unregisterReceiver(BroadcastReceiver r) { receivers--; }
    }
    private static TodoNotice notice(Device d, NotifySink sink, boolean primary) {
        return new TodoNotice(d, sink, new KitLog(), new TodoOverlay(primary));
    }
    private static void pair(String name, NotifySink sink) {
        check(name, sink.events.equals(Arrays.asList(CANCEL, SHOW)));
        sink.events.clear();
    }

    public static void main(String[] args) {
        Device d = new Device(); NotifySink s = new NotifySink();
        TodoNotice n = notice(d,s,true);
        check("disabled does not schedule", Handler.pending()==0);
        check("enable shows immediately", n.setEnabled(true) && s.events.equals(Arrays.asList(SHOW)));
        s.events.clear();
        Handler.advance(PERIOD-1);
        check("no early cancel at 9:59.999", s.events.isEmpty());
        Handler.advance(1); pair("10 minutes: cancel then same-tag show",s);
        Handler.advance(PERIOD); pair("second period repeats exactly once",s);
        Handler.advance(100);
        n.sync(); n.sync(); n.setEnabled(true); s.events.clear();
        check("sync and repeated enable keep single timer",Handler.pending()==1);
        Handler.advance(PERIOD-100); pair("sync does not postpone deadline",s);

        d.keyguard.locked=true; Handler.advance(PERIOD);
        check("locked screen skipped",s.events.isEmpty());
        d.keyguard.locked=false; d.power.interactive=false; Handler.advance(PERIOD);
        check("screen off skipped even without keyguard",s.events.isEmpty());
        d.power.interactive=true; Handler.advance(PERIOD); pair("unlocked resumes",s);
        d.missingPower=true; Handler.advance(PERIOD);
        check("missing power service skips",s.events.isEmpty());
        d.missingPower=false; d.missingKeyguard=true; Handler.advance(PERIOD);
        check("missing keyguard service skips",s.events.isEmpty());
        d.missingKeyguard=false; d.power.fail=true; Handler.advance(PERIOD);
        check("power query exception skips and keeps timer",s.events.isEmpty() && Handler.pending()==1);
        d.power.fail=false; d.keyguard.fail=true; Handler.advance(PERIOD);
        check("keyguard query exception skips",s.events.isEmpty());
        d.keyguard.fail=false;
        s.allowed=false; Handler.advance(PERIOD);
        check("disabled channel never cancels existing notice",s.events.isEmpty());
        s.allowed=true; PendingIntent.fail=true; Handler.advance(PERIOD);
        check("pending intent failure does not cancel",s.events.isEmpty());
        PendingIntent.fail=false; Handler.advance(PERIOD); pair("preflight failure recovers next period",s);
        s.showOk=false; Handler.advance(PERIOD); pair("failed publish attempts only once",s);
        s.showOk=true; Handler.advance(PERIOD); pair("false publish result retries next period",s);
        s.throwShow=true; Handler.advance(PERIOD); pair("publish exception contained",s);
        s.throwShow=false; Handler.advance(PERIOD); pair("publish exception recovers next period",s);

        n.setEnabled(false); s.events.clear();
        check("disable removes timer",Handler.pending()==0);
        Handler.advance(2*PERIOD); check("disabled notice not resurrected",s.events.isEmpty());
        n.setEnabled(true); s.events.clear();
        Handler.advance(PERIOD); pair("re-enable starts timer again",s);
        n.close(); n.close();
        check("close removes timer",Handler.pending()==0);
        check("close releases preference listener",d.prefs.listeners.isEmpty());
        check("close unregisters click receiver",d.receivers==0);
        check("close clears process receiver flag",System.getProperty("dshkit.toggle.registered")==null);
        check("closed instance rejects re-enable",!n.setEnabled(true));
        n.sync(); d.prefs.edit().putBoolean("notice_on",false).apply();
        d.prefs.edit().putBoolean("notice_on",true).apply(); Handler.advance(PERIOD);
        check("closed sync and preference change cannot restart",Handler.pending()==0 && s.events.isEmpty());

        d = new Device(); s = new NotifySink();
        d.prefs.edit().putBoolean("notice_on",true).apply();
        n=notice(d,s,true); n.sync(); s.events.clear();
        Handler.advance(PERIOD); pair("process restart sync restores timer",s); n.close();

        d = new Device(); s = new NotifySink();
        n=notice(d,s,true);
        NotifySink extraSink=new NotifySink(); TodoNotice extra=notice(d,extraSink,false);
        extra.setEnabled(true); extra.sync();
        check("secondary enable schedules only primary timer",Handler.pending()==1 && d.prefs.listeners.size()==1 && d.receivers==1);
        Handler.advance(PERIOD); pair("primary refreshes after secondary enables",s);
        check("secondary never runs periodic cancel",!extraSink.events.contains(CANCEL));
        extra.setEnabled(false); s.events.clear();
        check("secondary disable cancels primary timer",Handler.pending()==0);
        Handler.advance(PERIOD); check("secondary disable prevents resurrection",s.events.isEmpty());
        extra.close(); check("secondary close leaves primary receiver",d.receivers==1);
        n.close();
        extra=notice(d,extraSink,false); extra.setEnabled(true); extra.sync();
        check("standalone secondary never schedules",Handler.pending()==0); extra.close();

        d=new Device(); d.registerFail=true; s=new NotifySink();
        n=notice(d,s,true); n.setEnabled(true); s.events.clear();
        Handler.advance(PERIOD); pair("Activity fallback still refreshes",s); n.close();
        check("fallback close leaves no tasks or listeners",Handler.pending()==0 && d.prefs.listeners.isEmpty());
        System.out.println("TodoNotice: passed " + passed + ", failed 0");
    }
}
