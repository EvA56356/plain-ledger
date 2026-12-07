package cn.plainledger;
import android.content.*;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.*;

/** Local draft queue shared by page, OCR, and notification recognition. */
public final class AutoBillDrafts {
 private static final int PENDING_CAPACITY=20;
 private static final int QUICK_CAPACITY=200;
 private static final int TOTAL_CAPACITY=PENDING_CAPACITY+QUICK_CAPACITY;
 private static final long CROSS_CHANNEL_WINDOW_MS=3000L;
 private static final long SOFT_DUP_WINDOW_MS=120000L;
 public static final class Offer {
  public final JSONObject draft;public final boolean fresh,queued;public final int pendingCount;
  Offer(JSONObject d,boolean f,boolean q,int count){draft=d;fresh=f;queued=q;pendingCount=count;}
 }
 public static synchronized Offer offer(Context c,long amount,String source,String channel,boolean test)throws Exception{
  return offer(c,amount,source,channel,test,null,null,null,0);
 }
 public static synchronized Offer offer(Context c,long amount,String source,String channel,boolean test,
   String merchant,String payMethod,String direction,long occurredAtMs)throws Exception{
  return offer(c,amount,source,channel,test,merchant,payMethod,direction,occurredAtMs,0);
 }
 public static synchronized Offer offer(Context c,long amount,String source,String channel,boolean test,
   String merchant,String payMethod,String direction,long occurredAtMs,long serviceFeeCents)throws Exception{
  if(!validAmount(amount))throw new IllegalArgumentException();
  SharedPreferences p=c.getSharedPreferences("auto_bill",0);long now=System.currentTimeMillis();List<JSONObject> drafts=read(p);
  // An unopened synthetic test must never occupy a real payment's place or capacity.
  if(!test){
   String opened=p.getString("draft_opened","");
   drafts.removeIf(d->d.optBoolean("test")&&!identity(d).equals(opened));
  }
  int quickCount=0;
  for(JSONObject old:drafts)if(old.optBoolean("quickConfirmed"))quickCount++;
  int unconfirmedCount=drafts.size()-quickCount;
  if(test){
   for(JSONObject old:drafts)if(!old.optBoolean("test"))return new Offer(old,false,false,unconfirmedCount);
  }
  JSONObject latest=null;
  for(JSONObject old:drafts){
   long created=old.optLong("created");
   if(old.optLong("amount")==amount&&Objects.equals(source,old.optString("source",null))&&test==old.optBoolean("test")
     &&within(now,created,SOFT_DUP_WINDOW_MS)&&(latest==null||created>=latest.optLong("created")))latest=old;
  }
  if(latest!=null&&within(now,latest.optLong("created"),CROSS_CHANNEL_WINDOW_MS)){
   String oldChannel=latest.optString("channel",null);
   if(hasText(channel)&&hasText(oldChannel)&&!Objects.equals(channel,oldChannel)
     &&compatible(latest.optString("merchant"),PaymentParser.sanitizeLabel(merchant))
     &&(latest.optBoolean("directionDefaulted")||compatible(latest.optString("direction"),direction))){
    JSONObject merged=latest.optJSONObject("mergedChannels");
    if(merged==null)merged=new JSONObject();
    // A second delivery through any already seen channel can be another real payment.
    if(!merged.has(channel)){
     latest.put("mergedChannels",merged.put(channel,true));
     fillMetadata(latest,merchant,payMethod,direction,occurredAtMs,serviceFeeCents);
     commit(write(p,drafts));
     return new Offer(latest,false,false,unconfirmedCount);
    }
   }
  }
  String key="recent_"+source+"_"+amount;
  boolean possibleDuplicate=latest!=null||(!test&&within(now,p.getLong(key,0),SOFT_DUP_WINDOW_MS));
  if(unconfirmedCount>=PENDING_CAPACITY)throw new IllegalStateException("待核对账单已达 20 笔，请先核对或忽略已有账单");
  if(quickCount>=QUICK_CAPACITY)throw new IllegalStateException("待同步账单已达上限，请打开简账自动同步");
  JSONObject d=new JSONObject().put("id",UUID.randomUUID().toString()).put("amount",amount).put("source",source)
   .put("channel",channel).put("test",test).put("created",now).put("possibleDuplicate",possibleDuplicate)
   .put("quickConfirmed",false);
  fillMetadata(d,merchant,payMethod,direction,occurredAtMs,serviceFeeCents);
  boolean fresh=drafts.isEmpty();drafts.add(d);SharedPreferences.Editor edit=write(p,drafts);
  // Bound the persisted fingerprint set. Tests never suppress real bills.
  for(Map.Entry<String,?> entry:p.getAll().entrySet())if(entry.getKey().startsWith("recent_")&&entry.getValue() instanceof Long
    &&!within(now,(Long)entry.getValue(),SOFT_DUP_WINDOW_MS))edit.remove(entry.getKey());
  if(!test)edit.putLong(key,now);
  commit(edit);notifyPending(c,drafts);return new Offer(d,fresh,!fresh,unconfirmedCount+(test?0:1));
 }
 private static boolean within(long now,long before,long window){return before>0&&now>=before&&now-before<=window;}
 private static boolean validAmount(long amount){return amount>0&&amount<=99999999999L;}
 private static boolean hasText(String value){return value!=null&&!value.trim().isEmpty();}
 private static boolean compatible(String existing,String incoming){return !hasText(existing)||!hasText(incoming)||Objects.equals(existing.trim(),incoming.trim());}
 private static void fillMetadata(JSONObject d,String merchant,String payMethod,String direction,long occurredAtMs,
   long serviceFeeCents)throws JSONException{
  merchant=PaymentParser.sanitizeLabel(merchant);
  payMethod=PaymentParser.sanitizeLabel(payMethod);
  if(hasText(merchant)&&!hasText(d.optString("merchant")))d.put("merchant",merchant);
  if(hasText(payMethod)&&!hasText(d.optString("payMethod")))d.put("payMethod",payMethod);
  // A confirmed direction belongs to the user's review, even if a legacy default marker remains.
  if(!d.optBoolean("quickConfirmed")){
   if(hasText(direction)&&(!d.has("direction")||d.optBoolean("directionDefaulted"))){
    d.put("direction",direction);d.remove("directionDefaulted");
   }
   if(!d.has("direction"))d.put("direction","expense").put("directionDefaulted",true);
  }
  if(occurredAtMs>0&&(!d.has("occurredAt")||d.optBoolean("occurredAtDefaulted"))){
   d.put("occurredAt",occurredAtMs);d.remove("occurredAtDefaulted");
  }
  if(!d.has("occurredAt"))d.put("occurredAt",d.optLong("created")).put("occurredAtDefaulted",true);
  if(serviceFeeCents>0&&!d.has("serviceFee"))d.put("serviceFee",serviceFeeCents);
 }
 /** Peeking never consumes a draft. Waiting for an editor must not expire a pending review. */
 public static synchronized String peek(Context c){
  SharedPreferences p=c.getSharedPreferences("auto_bill",0);List<JSONObject> drafts=read(p);if(drafts.isEmpty())return "null";
  // Also recover a queued head left by an older component removing the legacy draft key.
  String head=drafts.get(0).toString();
  if(!head.equals(p.getString("draft","null")))commit(write(p,drafts));
  for(JSONObject draft:drafts)if(draft.optBoolean("quickConfirmed"))return draft.toString();
  return head;
 }
 public static synchronized String peekNextUnconfirmed(Context c){
  for(JSONObject draft:read(c.getSharedPreferences("auto_bill",0)))
   if(!draft.optBoolean("quickConfirmed"))return draft.toString();
  return "null";
 }
 public static synchronized boolean bringToFront(Context c,String id){
  SharedPreferences p=c.getSharedPreferences("auto_bill",0);List<JSONObject> drafts=read(p);
  int index=indexOf(drafts,id);if(index<0)return false;
  String opened=p.getString("draft_opened","");
  if(index==0&&(opened.isEmpty()||id.equals(opened)))return true;
  if(index>0)drafts.add(0,drafts.remove(index));
  SharedPreferences.Editor edit=write(p,drafts);
  if(!id.equals(opened))edit.remove("draft_opened");
  commit(edit);return true;
 }
 public static synchronized boolean confirmQuickSave(Context c,String id,long amount,String note,String category,String direction){
  return confirmQuickSave(c,id,amount,note,category,direction,null);
 }
 public static synchronized boolean confirmQuickSave(Context c,String id,long amount,String note,String category,String direction,String account){
  if(!validAmount(amount))return false;
  SharedPreferences p=c.getSharedPreferences("auto_bill",0);List<JSONObject> drafts=read(p);
  int index=indexOf(drafts,id);if(index<0)return false;
  JSONObject d=drafts.get(index);
  try{
   d.put("amount",amount).put("note",note==null?"":note).put("category",category==null?"":category)
    .put("direction",hasText(direction)?direction:d.optString("direction","expense")).put("quickConfirmed",true);
   if(hasText(account))d.put("account",account);
   d.remove("directionDefaulted");
  }catch(JSONException e){throw new IllegalStateException(e);}
  commit(write(p,drafts));notifyPending(c,drafts);return true;
 }
 public static synchronized boolean updateDraftFields(Context c,String id,long amount,String note){
  return updateDraftFields(c,id,amount,note,null,null);
 }
 public static synchronized boolean updateDraftFields(Context c,String id,long amount,String note,String category,String account){
  SharedPreferences p=c.getSharedPreferences("auto_bill",0);List<JSONObject> drafts=read(p);
  int index=indexOf(drafts,id);if(index<0)return false;
  JSONObject d=drafts.get(index);
  try{
   if(validAmount(amount))d.put("amount",amount);
   if(note!=null)d.put("note",note);
   if(category!=null)d.put("category",category);
   if(account!=null)d.put("account",account);
  }catch(JSONException e){throw new IllegalStateException(e);}
  commit(write(p,drafts));return true;
 }
 public static synchronized boolean clearQuickConfirmed(Context c,String id){
  SharedPreferences p=c.getSharedPreferences("auto_bill",0);List<JSONObject> drafts=read(p);
  int index=indexOf(drafts,id);if(index<0)return false;
  try{drafts.get(index).put("quickConfirmed",false);}catch(JSONException e){throw new IllegalStateException(e);}
  commit(write(p,drafts));notifyPending(c,drafts);return true;
 }
 public static synchronized void cacheQuickMeta(Context c,String categoriesJson,String accountsJson){
  c.getSharedPreferences("auto_bill",0).edit().putString("quick_categories_json",categoriesJson)
   .putString("quick_accounts_json",accountsJson).apply();
 }
 public static synchronized String getCachedCategoriesJson(Context c){
  return c.getSharedPreferences("auto_bill",0).getString("quick_categories_json","[]");
 }
 public static synchronized String getCachedAccountsJson(Context c){
  return c.getSharedPreferences("auto_bill",0).getString("quick_accounts_json","[]");
 }
 /** A presentation receipt never consumes the payment. Unsaved reviews survive process death. */
 public static synchronized boolean acknowledge(Context c,String id){
  SharedPreferences p=c.getSharedPreferences("auto_bill",0);List<JSONObject> drafts=read(p);
  int index=indexOf(drafts,id);if(index<0)return false;
  if(index==0&&id.equals(p.getString("draft_opened","")))return true;
  if(index>0)drafts.add(0,drafts.remove(index));
  commit(write(p,drafts).putString("draft_opened",id).putString("status","核对窗口已打开，等待手动保存").putLong("status_at",System.currentTimeMillis()));
  return true;
 }
 public static synchronized boolean complete(Context c,String id,boolean saved){return remove(c,id,saved);}
 public static synchronized boolean contains(Context c,String id){return indexOf(read(c.getSharedPreferences("auto_bill",0)),id)>=0;}
 public static synchronized boolean discard(Context c,String id){return remove(c,id,false);}
 private static boolean remove(Context c,String id,boolean saved){
  SharedPreferences p=c.getSharedPreferences("auto_bill",0);List<JSONObject> drafts=read(p);
  int index=indexOf(drafts,id);
  if(index<0||(!saved&&drafts.get(index).optBoolean("quickConfirmed")))return false;
  drafts.remove(index);
  SharedPreferences.Editor edit=write(p,drafts).putString("status",saved?"识别账单已保存，其余待核对账单已保留":"已忽略识别账单，其余待核对账单已保留").putLong("status_at",System.currentTimeMillis());
  if(id.equals(p.getString("draft_opened","")))edit.remove("draft_opened");commit(edit);notifyPending(c,drafts);return true;
 }
 /** Stable entry IDs let a committed save recover from a crash before its preference receipt. */
 public static synchronized void reconcileSaved(Context c,Set<String> entryIds){
  SharedPreferences p=c.getSharedPreferences("auto_bill",0);List<JSONObject> drafts=read(p);
  Set<String> removed=new HashSet<>();for(JSONObject d:drafts)if(entryIds.contains("auto-"+identity(d)))removed.add(identity(d));
  if(removed.isEmpty()){notifyPending(c,drafts);return;}
  drafts.removeIf(d->removed.contains(identity(d)));SharedPreferences.Editor edit=write(p,drafts);
  if(removed.contains(p.getString("draft_opened","")))edit.remove("draft_opened");commit(edit);notifyPending(c,drafts);
 }
 private static void notifyPending(Context c,List<JSONObject> drafts){
  int count=0;for(JSONObject d:drafts)if(!d.optBoolean("test")&&!d.optBoolean("quickConfirmed"))count++;
  AutoBillReviewNotification.update(c,count);
 }
 private static int indexOf(List<JSONObject> drafts,String id){
  for(int i=0;i<drafts.size();i++)if(identity(drafts.get(i)).equals(id))return i;
  return -1;
 }
 static String identity(JSONObject draft){return draft.optString("id",String.valueOf(draft.optLong("created")));}
 private static List<JSONObject> read(SharedPreferences p){
  List<JSONObject> drafts=new ArrayList<>();Set<String> ids=new HashSet<>();
  try{add(drafts,ids,new JSONObject(p.getString("draft","null")));}catch(Exception ignored){}
  try{JSONArray queue=new JSONArray(p.getString("draft_queue","[]"));for(int i=0;i<queue.length()&&drafts.size()<TOTAL_CAPACITY;i++)add(drafts,ids,queue.optJSONObject(i));}catch(Exception ignored){}
  return drafts;
 }
 private static void add(List<JSONObject> drafts,Set<String> ids,JSONObject d){if(d!=null&&validAmount(d.optLong("amount"))&&ids.add(identity(d)))drafts.add(d);}
 private static SharedPreferences.Editor write(SharedPreferences p,List<JSONObject> drafts){
  SharedPreferences.Editor edit=p.edit();if(drafts.isEmpty())edit.remove("draft");else edit.putString("draft",drafts.get(0).toString());
  JSONArray queue=new JSONArray();for(int i=1;i<drafts.size();i++)queue.put(drafts.get(i));return edit.putString("draft_queue",queue.toString());
 }
 private static void commit(SharedPreferences.Editor edit){if(!edit.commit())throw new IllegalStateException("识别草稿无法写入本机存储");}
 public static void status(Context c,String value){c.getSharedPreferences("auto_bill",0).edit().putString("status",value).putLong("status_at",System.currentTimeMillis()).apply();}
 public static void open(Context c){c.startActivity(new Intent(c,MainActivity.class).setAction(c.getPackageName()+".AUTO_BILL").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_SINGLE_TOP|Intent.FLAG_ACTIVITY_CLEAR_TOP));}
}
