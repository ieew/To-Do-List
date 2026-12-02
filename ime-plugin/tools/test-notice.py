#!/usr/bin/env python3
"""Compile the real TodoNotice against deterministic JVM doubles; no device required.

Only the APIs used by TodoNotice are modeled. This does not verify Android/ROM
notification ranking or actual device delivery. Generated files stay in build/.
"""
from pathlib import Path
import subprocess
import tempfile

BASE = Path(__file__).resolve().parents[1]
STUBS = {
    "android/content/Context.java": """
package android.content;
public abstract class Context {
 public static final int MODE_PRIVATE=0;
 public static final String NOTIFICATION_SERVICE="notification", POWER_SERVICE="power", KEYGUARD_SERVICE="keyguard";
 public Context getApplicationContext(){return this;}
 public abstract SharedPreferences getSharedPreferences(String n,int m);
 public abstract Object getSystemService(String n);
 public String getPackageName(){return "com.nirenr.trime";}
 public Intent registerReceiver(BroadcastReceiver r,IntentFilter f){return null;}
 public Intent registerReceiver(BroadcastReceiver r,IntentFilter f,int flags){return registerReceiver(r,f);}
 public void unregisterReceiver(BroadcastReceiver r){}
}
""",
    "android/content/SharedPreferences.java": """
package android.content;
public interface SharedPreferences {
 boolean getBoolean(String k,boolean d); Editor edit();
 void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l);
 void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l);
 interface Editor { Editor putBoolean(String k,boolean v); void apply(); }
 interface OnSharedPreferenceChangeListener { void onSharedPreferenceChanged(SharedPreferences p,String k); }
}
""",
    "android/content/BroadcastReceiver.java": """
package android.content;
public abstract class BroadcastReceiver {public abstract void onReceive(Context c,Intent i);}
""",
    "android/content/IntentFilter.java": """
package android.content; public class IntentFilter {public IntentFilter(String a){}}
""",
    "android/content/Intent.java": """
package android.content;
public class Intent {
 public static final int FLAG_ACTIVITY_NEW_TASK=1;
 public Intent(){} public Intent(String a){}
 public Intent setPackage(String p){return this;} public Intent setClassName(String p,String c){return this;}
 public Intent putExtra(String k,String v){return this;} public Intent setData(android.net.Uri u){return this;}
 public Intent addFlags(int f){return this;}
}
""",
    "android/net/Uri.java": """
package android.net; public class Uri {public static Uri parse(String s){return new Uri();}}
""",
    "android/os/Build.java": """
package android.os; public class Build {public static class VERSION {public static int SDK_INT=35;}}
""",
    "android/os/Looper.java": """
package android.os; public class Looper {private static final Looper MAIN=new Looper(); public static Looper getMainLooper(){return MAIN;}}
""",
    "android/os/Handler.java": """
package android.os;
import java.util.*;
public class Handler {
 private static long now;
 private static class Job {Runnable r;long at;Job(Runnable r,long at){this.r=r;this.at=at;}}
 private static final List<Job> jobs=new ArrayList<>();
 public Handler(Looper l){}
 public boolean postDelayed(Runnable r,long ms){jobs.add(new Job(r,now+ms));return true;}
 public void removeCallbacks(Runnable r){jobs.removeIf(j->j.r==r);}
 public static int pending(){return jobs.size();}
 public static void advance(long ms){
  long end=now+ms;
  while(true){Job next=null;for(Job j:jobs) if(j.at<=end && (next==null||j.at<next.at)) next=j;
   if(next==null)break; jobs.remove(next);now=next.at;next.r.run();}
  now=end;
 }
}
""",
    "android/os/PowerManager.java": """
package android.os; public class PowerManager {
 public boolean interactive=true,fail; public boolean isInteractive(){if(fail)throw new IllegalStateException();return interactive;}
}
""",
    "android/app/KeyguardManager.java": """
package android.app; public class KeyguardManager {
 public boolean locked,fail; public boolean isKeyguardLocked(){if(fail)throw new IllegalStateException();return locked;}
}
""",
    "android/app/NotificationManager.java": """
package android.app; public class NotificationManager {
 public android.service.notification.StatusBarNotification[] getActiveNotifications(){return new android.service.notification.StatusBarNotification[0];}
}
""",
    "android/app/PendingIntent.java": """
package android.app; import android.content.*;
public class PendingIntent {
 public static final int FLAG_UPDATE_CURRENT=1, FLAG_IMMUTABLE=2;
 public static boolean fail;
 public static PendingIntent getBroadcast(Context c,int code,Intent i,int f){if(fail)throw new IllegalStateException();return new PendingIntent();}
 public static PendingIntent getActivity(Context c,int code,Intent i,int f){return getBroadcast(c,code,i,f);}
}
""",
    "android/service/notification/StatusBarNotification.java": """
package android.service.notification; public class StatusBarNotification {
 public String getTag(){return "";} public String getPackageName(){return "";}
}
""",
    "android/widget/Toast.java": """
package android.widget; public class Toast {
 public static final int LENGTH_SHORT=0;
 public static Toast makeText(android.content.Context c,String s,int d){return new Toast();}public void show(){}
}
""",
    "com/dshkit/KitLog.java": """
package com.dshkit; public class KitLog {
 public void i(String t,String s){}public void w(String t,String s){}public void e(String t,Throwable e){}
}
""",
    "com/dshkit/mod/TodoOverlay.java": """
package com.dshkit.mod; public class TodoOverlay {
 private final boolean primary;public TodoOverlay(boolean p){primary=p;}public boolean isPrimary(){return primary;}
 public boolean canDraw(){return true;}public void toggle(){}
}
""",
    "com/dshkit/mod/NotifySink.java": """
package com.dshkit.mod; import java.util.*;
public class NotifySink {
 public static final String CH_TODO="todo";
 public final List<String> events=new ArrayList<>(); public boolean allowed=true,showOk=true,throwShow;
 public boolean canNotifyChannel(String ch){if(!CH_TODO.equals(ch))throw new AssertionError("wrong channel");return allowed;}
 public void cancel(String tag){events.add("cancel:"+tag);}
 public boolean showOngoing(String tag,String title,String text,android.app.PendingIntent p){
  events.add("show:"+tag);if(throwShow)throw new IllegalStateException();return showOk;
 }
}
""",
}

build = BASE / "build"
build.mkdir(exist_ok=True)
out = Path(tempfile.mkdtemp(prefix="notice-test-", dir=build))
for name, source in STUBS.items():
    target = out / name
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(source, encoding="utf-8")
sources = sorted(str(p) for p in out.rglob("*.java"))
sources += [str(BASE / "src/java/com/dshkit/mod/TodoNotice.java"),
            str(BASE / "tools/jvmtest/TodoNoticeTest.java")]
print(f"Generated test doubles and classes: {out}", flush=True)
subprocess.run(["javac", "-source", "8", "-target", "8", "-encoding", "UTF-8",
                "-Xlint:-options", "-d", str(out), *sources], check=True)
subprocess.run(["java", "-cp", str(out), "com.dshkit.jvmtest.TodoNoticeTest"], check=True)
