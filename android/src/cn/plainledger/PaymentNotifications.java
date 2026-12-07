package cn.plainledger;
import android.app.Notification;
import android.service.notification.*;
import android.os.Bundle;
import android.os.SystemClock;
import java.util.LinkedHashMap;
import java.util.Map;

/** Optional notification listener: only explicitly supported payment apps and recent arrivals. */
public class PaymentNotifications extends NotificationListenerService {
 private static final long DUPLICATE_WINDOW_MS=10_000L;
 private static final Map<String,RecentNotification> RECENT_KEYS=new LinkedHashMap<>();

 private static final class RecentNotification {
  final String signature;
  final long timeMs;

  RecentNotification(String signature,long timeMs){
   this.signature=signature;
   this.timeMs=timeMs;
  }
 }

 private static synchronized boolean seenNotification(String key,String signature){
  if(key==null||key.isEmpty())return false;
  long now=SystemClock.elapsedRealtime();
  RecentNotification previous=RECENT_KEYS.get(key);
  if(previous!=null&&signature.equals(previous.signature)&&now-previous.timeMs<DUPLICATE_WINDOW_MS)return true;
  RECENT_KEYS.put(key,new RecentNotification(signature,now));
  while(RECENT_KEYS.size()>32)RECENT_KEYS.remove(RECENT_KEYS.keySet().iterator().next());
  return false;
 }
 public static String source(String pkg){
  if(pkg==null)return null;
  switch(pkg){
   case "com.tencent.mm":return "微信";
   case "com.eg.android.AlipayGphone":return "支付宝";
   case "com.sankuai.meituan":
   case "com.sankuai.meituan.takeoutnew":return "美团";
   case "com.unionpay":return "云闪付";
   case "com.jingdong.app.mall":
   case "com.jd.jrapp":return "京东";
   case "com.xunmeng.pinduoduo":return "拼多多";
   case "com.ss.android.ugc.aweme":
   case "com.ss.android.ugc.aweme.lite":
   case "com.ss.android.ugc.live":return "抖音";
   case "com.taobao.taobao":return "淘宝";
   case "com.tmall.wireless":return "天猫";
   default:return null;
  }
 }
 @Override public void onNotificationPosted(StatusBarNotification sbn){
  android.content.SharedPreferences p=getSharedPreferences("auto_bill",0);
  if(!p.getBoolean("enabled",false)||!p.getBoolean("notifications",false))return;
  String origin=source(sbn.getPackageName());if(origin==null||System.currentTimeMillis()-sbn.getPostTime()>300000)return;
  Bundle e=sbn.getNotification().extras;if(e==null)return;StringBuilder text=new StringBuilder();
  for(String key:new String[]{Notification.EXTRA_TITLE,Notification.EXTRA_TEXT,Notification.EXTRA_BIG_TEXT}){CharSequence t=e.getCharSequence(key);if(t!=null&&text.length()<10000)text.append(t).append('\n');}
  long amount=PaymentParser.parseNotification(text.toString());if(amount==0){AutoBillDrafts.status(this,"收到支付应用通知，但未找到明确的支出金额");return;}
  if(seenNotification(sbn.getKey(),amount+"|"+text.toString().hashCode()))return;
  AutoBillService.notification(this,amount,origin);
 }
 @Override public void onNotificationRemoved(StatusBarNotification sbn){
  synchronized(PaymentNotifications.class){RECENT_KEYS.remove(sbn.getKey());}
 }
}
