package cn.plainledger;

import android.app.*;
import android.content.*;
import android.media.AudioAttributes;
import android.os.Build;
import android.provider.Settings;
import org.json.JSONObject;
import java.util.concurrent.atomic.AtomicInteger;

/** A recoverable review entry point; notification text never exposes payment details. */
final class AutoBillReviewNotification {
 static final String EXTRA_DRAFT_ID="auto_bill_draft_id";
 static final String URGENT_CHANNEL_ID="auto_bill_review_urgent";
 private static final String PREF_URGENT_ID="urgent_notification_id";
 private static final int ID=3802;
 private static final int URGENT_BASE_ID=3803;
 private static final AtomicInteger URGENT_SEQ=new AtomicInteger(0);
 static void update(Context context,int count){
  post(context,null,count,false);
 }
 static void notifyUrgentFallback(Context context,JSONObject draft,int count){
  if(count>0)post(context,draft,count,true);
 }
 static void cancelUrgent(Context context){
  try{
   NotificationManager manager=context.getSystemService(NotificationManager.class);
   SharedPreferences prefs=context.getSharedPreferences("auto_bill",0);
   int savedId=prefs.getInt(PREF_URGENT_ID,URGENT_BASE_ID);
   if(manager!=null){manager.cancel(URGENT_BASE_ID);manager.cancel(savedId);}
  }catch(RuntimeException ignored){}
 }
 static void ensureUrgentChannel(Context context){
  if(Build.VERSION.SDK_INT<26)return;
  NotificationManager manager=context.getSystemService(NotificationManager.class);
  if(manager==null||manager.getNotificationChannel(URGENT_CHANNEL_ID)!=null)return;
  NotificationChannel channel=new NotificationChannel(URGENT_CHANNEL_ID,"自动记账弹出提醒",NotificationManager.IMPORTANCE_HIGH);
  channel.enableLights(false);
  channel.enableVibration(false);
  channel.setSound(Settings.System.DEFAULT_NOTIFICATION_URI,new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build());
  manager.createNotificationChannel(channel);
 }
 private static void post(Context context,JSONObject draft,int count,boolean urgent){
  try{
   NotificationManager manager=context.getSystemService(NotificationManager.class);
   if(manager==null)return;
   SharedPreferences prefs=context.getSharedPreferences("auto_bill",0);
   int prevUrgent=prefs.getInt(PREF_URGENT_ID,URGENT_BASE_ID);
   if(count<=0){manager.cancel(ID);manager.cancel(URGENT_BASE_ID);manager.cancel(prevUrgent);return;}
   if(Build.VERSION.SDK_INT>=33&&context.checkSelfPermission("android.permission.POST_NOTIFICATIONS")!=android.content.pm.PackageManager.PERMISSION_GRANTED)return;
   if(!manager.areNotificationsEnabled())return;
   String channel=urgent?URGENT_CHANNEL_ID:"auto_bill_review";
   if(urgent)ensureUrgentChannel(context);
   else manager.createNotificationChannel(new NotificationChannel(channel,"待核对账单",NotificationManager.IMPORTANCE_DEFAULT));
   int id;
   if(urgent){
    manager.cancel(prevUrgent);
    id=URGENT_BASE_ID+((Math.max(0,prevUrgent-URGENT_BASE_ID)+URGENT_SEQ.incrementAndGet())&0x3fff)+1;
    prefs.edit().putInt(PREF_URGENT_ID,id).apply();
   }else{
    id=ID;
   }
   Intent open=new Intent(context,MainActivity.class).setAction(context.getPackageName()+".AUTO_BILL").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_SINGLE_TOP|Intent.FLAG_ACTIVITY_CLEAR_TOP);
   if(draft!=null)open.putExtra(EXTRA_DRAFT_ID,AutoBillDrafts.identity(draft));
   PendingIntent tap=PendingIntent.getActivity(context,id,open,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
   int icon=context.getResources().getIdentifier("ic_launcher","drawable",context.getPackageName());
   Notification.Builder builder=new Notification.Builder(context,channel).setSmallIcon(icon)
    .setContentTitle(urgent?"简账 · 识别到新账单待核对":"简账 · 有账单待核对")
    .setContentText("待核对 "+count+(urgent?" 笔 · 点击立即核对":" 笔 · 点击打开简账"))
    .setVisibility(Notification.VISIBILITY_PRIVATE).setContentIntent(tap).setOnlyAlertOnce(!urgent)
    .setAutoCancel(urgent).setCategory(Notification.CATEGORY_REMINDER);
   if(urgent){
    builder.setWhen(System.currentTimeMillis()).setShowWhen(true).setSound(Settings.System.DEFAULT_NOTIFICATION_URI);
   }
   manager.notify(id,builder.build());
  }catch(RuntimeException ignored){/* Permission or provider failures never prevent saving a draft. */}
 }
}
