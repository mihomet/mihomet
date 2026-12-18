#!/usr/bin/env python3
"""Compile the actual receiver with Android API seams; result callback reenters it.
Run under the shared build lock. This verifies dispatch ordering, not Android routing.
"""
from pathlib import Path
import subprocess,tempfile
stubs={
'android/content/Intent.java':'''package android.content;
import java.util.HashMap;
public class Intent { private final HashMap<String,Object> values=new HashMap<>();
public Intent(){} public Intent(String action){} public Intent setPackage(String p){return this;}
public Intent putExtra(String k,Object v){values.put(k,v);return this;}
public String getStringExtra(String k){return (String)values.get(k);}
public int getIntExtra(String k,int d){Object v=values.get(k);return v==null?d:(Integer)v;}}
''',
'android/content/BroadcastReceiver.java':'''package android.content;
public abstract class BroadcastReceiver { public static class PendingResult { public void finish(){} }
public PendingResult goAsync(){return new PendingResult();} public abstract void onReceive(Context c,Intent i);}
''',
'android/content/Context.java':'''package android.content; public abstract class Context {public abstract void sendBroadcast(Intent i);}
''',
'android/os/Process.java':'''package android.os; public class Process {public static int myUid(){return 12345;}}
''',
'DispatchControl.java':'''import android.content.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.mihomet.coreintegration.probe.ProofReceiver;
public class DispatchControl {
 public static void main(String[] args) throws Exception {
  ProofReceiver receiver=new ProofReceiver(); CountDownLatch done=new CountDownLatch(2);
  AtomicInteger count=new AtomicInteger();
  Context context=new Context(){public void sendBroadcast(Intent result){
   int n=count.incrementAndGet();
   if(!"invalid_input".equals(result.getStringExtra("failureKind")))throw new AssertionError("wrong control result");
   if(n==1) receiver.onReceive(this,new Intent().putExtra("requestId","second"));
   done.countDown();
  }};
  receiver.onReceive(context,new Intent().putExtra("requestId","first"));
  if(!done.await(3,TimeUnit.SECONDS) || count.get()!=2)throw new AssertionError("Result callback's next request was dropped; count="+count);
  System.out.println("PASS: actual receiver accepts next request during result delivery");
 }
}
'''}
with tempfile.TemporaryDirectory() as d:
 root=Path(d)
 for name,text in stubs.items():
  p=root/name;p.parent.mkdir(parents=True,exist_ok=True);p.write_text(text)
 source=Path('scripts/core-android-integration/helper/ProofReceiver.java').resolve()
 jdk=Path('/home/misha/.jdks/jdk-21/bin')
 subprocess.run([jdk/'javac','--release','8','-d',root,*root.rglob('*.java'),source],check=True)
 subprocess.run([jdk/'java','-cp',root,'DispatchControl'],check=True)
