package cn.plainledger;

import android.app.Activity;
import android.app.AppOpsManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.os.Process;
import android.provider.Settings;
import org.json.JSONObject;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.LinkedHashMap;
import java.util.Map;

import static cn.plainledger.AutoBillReviewNotification.URGENT_CHANNEL_ID;

/** Reads local permission state and opens settings for the user. Never clicks system UI. */
public final class RomPermissionHelper {
 private enum Rom { HYPER_OS, MIUI, VIVO, HUAWEI, COLOR_OS, OTHER }

 private RomPermissionHelper(){}

 public static JSONObject inspect(Context c){
  Rom rom=rom();
  PowerManager power=c.getSystemService(PowerManager.class);
  NotificationManager notifications=c.getSystemService(NotificationManager.class);
  boolean notificationsEnabled=notifications!=null&&notifications.areNotificationsEnabled();
  String channelState=urgentChannelState(notifications,notificationsEnabled);
  Map<String,Object> result=new LinkedHashMap<>();
  result.put("manufacturer",Build.MANUFACTURER);
  result.put("brand",Build.BRAND);
  result.put("romName",romName(rom));
  result.put("isHyperOs",rom==Rom.HYPER_OS);
  result.put("isMiuiOrHyperOs",rom==Rom.HYPER_OS||rom==Rom.MIUI);
  result.put("isVivo",rom==Rom.VIVO);
  result.put("isHuaweiOrHonor",rom==Rom.HUAWEI);
  result.put("isColorOs",rom==Rom.COLOR_OS);
  result.put("bgPopupAllowed",bgPopupState(c,rom));
  result.put("batteryOptimizationIgnored",power!=null&&power.isIgnoringBatteryOptimizations(c.getPackageName()));
  result.put("notificationsEnabled",notificationsEnabled);
  result.put("urgentChannelState",channelState);
  result.put("urgentChannelHeadsUpReady","ready".equals(channelState));
  result.put("canDrawOverlays",Settings.canDrawOverlays(c));
  return new JSONObject(result);
 }

 private static String romName(Rom rom){
  switch(rom){
   case HYPER_OS:return "HyperOS";
   case MIUI:return "MIUI";
   case VIVO:return "OriginOS/FuntouchOS";
   case HUAWEI:return "HarmonyOS/EMUI";
   case COLOR_OS:return "ColorOS";
   default:return "Android";
  }
 }

 private static Rom rom(){
  String hyper=systemProperty("ro.mi.os.version.name");
  if(hyper!=null&&!hyper.trim().isEmpty())return Rom.HYPER_OS;
  String miui=systemProperty("ro.miui.ui.version.name");
  if(miui!=null&&!miui.trim().isEmpty())return Rom.MIUI;
  if(matchesBrand("xiaomi","redmi","poco","blackshark"))return Rom.MIUI;
  if(matchesBrand("vivo","iqoo"))return Rom.VIVO;
  if(matchesBrand("huawei","honor"))return Rom.HUAWEI;
  if(matchesBrand("oppo","realme","oneplus"))return Rom.COLOR_OS;
  return Rom.OTHER;
 }

 private static String systemProperty(String key){
  try{
   Class<?> props=Class.forName("android.os.SystemProperties");
   Object value=props.getDeclaredMethod("get",String.class,String.class).invoke(null,key,"");
   return value==null?"":String.valueOf(value);
  }catch(ReflectiveOperationException|RuntimeException ignored){return "";}
 }

 private static boolean matchesBrand(String... brands){
  for(String brand:brands)if(brand.equalsIgnoreCase(Build.MANUFACTURER)||brand.equalsIgnoreCase(Build.BRAND))return true;
  return false;
 }

 private static String urgentChannelState(NotificationManager notifications,boolean notificationsEnabled){
  if(!notificationsEnabled)return "disabled";
  if(Build.VERSION.SDK_INT<26)return "ready";
  NotificationChannel channel=notifications==null?null:notifications.getNotificationChannel(URGENT_CHANNEL_ID);
  if(channel==null)return "not_created";
  return channel.getImportance()>=NotificationManager.IMPORTANCE_HIGH?"ready":"downgraded";
 }

 private static String bgPopupState(Context c,Rom rom){
  try{
   if(rom==Rom.VIVO)return vivoBgPopupState(c);
   if(rom!=Rom.HYPER_OS&&rom!=Rom.MIUI&&rom!=Rom.HUAWEI)return "unknown";
   AppOpsManager ops=c.getSystemService(AppOpsManager.class);
   if(ops==null)return "unknown";
   int uid=Process.myUid();
   String pkg=c.getPackageName();
   int mode;
   if(rom==Rom.HYPER_OS||rom==Rom.MIUI){
    Method check=AppOpsManager.class.getMethod("checkOpNoThrow",int.class,int.class,String.class);
    mode=(Integer)check.invoke(ops,10021,uid,pkg);
   }else{
    Class<?> huawei=Class.forName("com.huawei.android.app.AppOpsManagerEx");
    Method check=huawei.getMethod("checkHwOpNoThrow",AppOpsManager.class,int.class,int.class,String.class);
    Object target=Modifier.isStatic(check.getModifiers())?null:huawei.getDeclaredConstructor().newInstance();
    mode=(Integer)check.invoke(target,ops,100000,uid,pkg);
   }
   if(mode==AppOpsManager.MODE_ALLOWED)return "granted";
   if(mode==AppOpsManager.MODE_IGNORED||mode==AppOpsManager.MODE_ERRORED||mode==AppOpsManager.MODE_FOREGROUND)return "denied";
  }catch(ReflectiveOperationException|RuntimeException ignored){/* OEM probes can be unavailable on a given build. */}
  return "unknown";
 }

 private static String vivoBgPopupState(Context c){
  Uri uri=Uri.parse("content://com.vivo.permissionmanager.provider.permission/start_bg_activity");
  try(Cursor cursor=c.getContentResolver().query(uri,new String[]{"currentstate"},"pkgname = ?",new String[]{c.getPackageName()},null)){
   if(cursor==null||!cursor.moveToFirst())return "unknown";
   int column=cursor.getColumnIndex("currentstate");
   if(column<0||cursor.isNull(column))return "unknown";
   return cursor.getInt(column)==0?"granted":"denied";
  }
 }

 public static boolean openBgPopupSettings(Context c){
  String pkg=c.getPackageName();
  switch(rom()){
   case HYPER_OS:
   case MIUI:
    if(start(c,new Intent().setComponent(new ComponentName("com.miui.securitycenter","com.miui.permcenter.permissions.PermissionsEditorActivity")).putExtra("extra_pkgname",pkg)))return true;
    if(start(c,new Intent("miui.intent.action.APP_PERM_EDITOR").setComponent(new ComponentName("com.miui.securitycenter","com.miui.permcenter.permissions.AppPermissionsEditorActivity")).putExtra("extra_pkgname",pkg)))return true;
    return openAppDetails(c);
   case VIVO:
    return start(c,new Intent().setClassName("com.vivo.permissionmanager","com.vivo.permissionmanager.activity.PurviewTabActivity").putExtra("packagename",pkg))||openAppDetails(c);
   case HUAWEI:
    return start(c,new Intent().setClassName("com.huawei.systemmanager","com.huawei.permissionmanager.ui.MainActivity").putExtra("packageName",pkg))||openAppDetails(c);
   case COLOR_OS:
    return start(c,new Intent().setClassName("com.coloros.safecenter","com.coloros.privacypermissionsentry.PermissionTopActivity"))||openAppDetails(c);
   default:return openAppDetails(c);
  }
 }

 public static boolean openAutoStartSettings(Context c){
  switch(rom()){
   case HYPER_OS:
   case MIUI:
    if(startComponent(c,"com.miui.securitycenter","com.miui.permcenter.autostart.AutoStartManagementActivity"))return true;
    return launchPackage(c,"com.miui.securitycenter")||openAppDetails(c);
   case HUAWEI:
    if(startAnyComponent(c,
      "com.huawei.systemmanager/.startupmgr.ui.StartupNormalAppListActivity",
      "com.huawei.systemmanager/.appcontrol.activity.StartupAppControlActivity",
      "com.huawei.systemmanager/.optimize.process.ProtectActivity"))return true;
    return launchPackage(c,"com.huawei.systemmanager")||openAppDetails(c);
   case COLOR_OS:
    if(startAnyComponent(c,
      "com.coloros.safecenter/.startupapp.StartupAppListActivity",
      "com.coloros.safecenter/.permission.startup.StartupAppListActivity",
      "com.coloros.oppoguardelf/com.coloros.powermanager.fuelgaue.PowerUsageModelActivity"))return true;
    return openAppDetails(c);
   case VIVO:
    if(startAnyComponent(c,
      "com.iqoo.secure/.ui.phoneoptimize.BgStartUpManager",
      "com.vivo.permissionmanager/.activity.BgStartUpManagerActivity"))return true;
    return openAppDetails(c);
   default:
    return openAppDetails(c);
  }
 }

 public static boolean openBatterySettings(Context c){
  Rom rom=rom();
  if(rom==Rom.HYPER_OS||rom==Rom.MIUI){
   Intent powerkeeper=new Intent().setComponent(new ComponentName("com.miui.powerkeeper","com.miui.powerkeeper.ui.HiddenAppsConfigActivity"))
    .putExtra("package_name",c.getPackageName()).putExtra("package_label",appLabel(c));
   if(start(c,powerkeeper))return true;
  }
  return start(c,new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))||openAppDetails(c);
 }

 public static boolean openNotificationSettings(Context c){
  String pkg=c.getPackageName();
  if(Build.VERSION.SDK_INT>=26){
   AutoBillReviewNotification.ensureUrgentChannel(c);
   NotificationManager notifications=c.getSystemService(NotificationManager.class);
   if(notifications!=null&&notifications.getNotificationChannel(URGENT_CHANNEL_ID)!=null){
    if(start(c,new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
      .putExtra(Settings.EXTRA_APP_PACKAGE,pkg).putExtra(Settings.EXTRA_CHANNEL_ID,URGENT_CHANNEL_ID)))return true;
   }
   if(start(c,new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,pkg)))return true;
  }
  return openAppDetails(c);
 }

 private static String appLabel(Context c){
  try{
   PackageManager pm=c.getPackageManager();
   CharSequence label=pm.getApplicationLabel(c.getApplicationInfo());
   return label==null?c.getPackageName():label.toString();
  }catch(RuntimeException ignored){return c.getPackageName();}
 }

 private static boolean startAnyComponent(Context c,String... flattened){
  for(String item:flattened){
   ComponentName cn=ComponentName.unflattenFromString(item);
   if(cn!=null&&start(c,new Intent().setComponent(cn)))return true;
  }
  return false;
 }

 private static boolean startComponent(Context c,String pkg,String cls){
  return start(c,new Intent().setComponent(new ComponentName(pkg,cls)));
 }

 private static boolean launchPackage(Context c,String pkg){
  try{
   Intent launch=c.getPackageManager().getLaunchIntentForPackage(pkg);
   return launch!=null&&start(c,launch);
  }catch(RuntimeException ignored){return false;}
 }

 private static boolean openAppDetails(Context c){
  return start(c,new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.fromParts("package",c.getPackageName(),null)));
 }

 private static boolean start(Context c,Intent settings){
  try{
   if(!(c instanceof Activity))settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
   c.startActivity(settings);
   return true;
  }catch(ActivityNotFoundException|SecurityException ignored){return false;}
 }
}
