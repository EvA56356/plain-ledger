package cn.plainledger;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** In-memory observation lifetime. Never persists screen text. */
final class PaymentScanSession {
 static final long WATCH_MS = 15000, EVENT_MS = 1500;
 private String pkg = "", activity = "";
 private long generation, deadline;
 private int window = -1, activityWindow = -1;
 private boolean sensitiveSurface;
 private String lastPresentedFingerprint;
 private long lastPresentedAmount;
 private static final Pattern BLOCKED = Pattern.compile("支付失败|付款失败|交易失败|等待支付|待支付|按住说话|切换到按住说话|发送给朋友");
 private static final Pattern PAYMENT_HINT = Pattern.compile("支付|付款|交易成功|实付|收银|收款|转账|红包|提现|账单详情|[¥￥]");
 private static final Pattern SUCCESS = Pattern.compile("支付成功|付款成功|交易成功");
 private static final Pattern AUTH_PROMPT = Pattern.compile(
     "输入\\s*(?:[0-9０-９一二三四五六七八九十]+\\s*位\\s*)?(?:数字\\s*)?(?:支付密码|密码|验证码|口令)|请验证|正在验证|"
     + "(?m)^\\s*(?:支付密码|验证码|验证身份|身份验证|人脸识别|指纹验证|登录|口令|password|verification code|authenticate|sign in)\\s*$",
     Pattern.CASE_INSENSITIVE);
 private static final Pattern AUTH_ACTIVITY = Pattern.compile("login|password|paypwd|verify|authentication|security|fingerprint|fpauth|face(?:id|auth)", Pattern.CASE_INSENSITIVE);
 private static final Pattern PAYMENT_ACTIVITY = Pattern.compile("pay|wallet|cashier|msp|xriver|remittance|luckymoney", Pattern.CASE_INSENSITIVE);
 private static final Pattern LINE_BREAK = Pattern.compile("\\r?\\n");
 private static final Pattern WEB_CHROME = Pattern.compile("返回(?:上一页)?|更多|关闭|刷新");
 private final ArrayDeque<EventText> events = new ArrayDeque<>();
 private final ArrayDeque<EventText> evidence = new ArrayDeque<>();
 private static final class EventText {
  final int window; final String text; final long time;
  EventText(int w, String t, long n) { window = w; text = t; time = n; }
 }
 static boolean supported(String p) {
  return !PaymentParser.sourceForPackage(p).isEmpty();
 }
 void observe(String p, String nextActivity, long now) {
  observe(p, nextActivity, -1, now);
 }
 synchronized void observe(String p, String nextActivity, int observedWindow, long now) {
  if (!pkg.equals(p) || (!nextActivity.isEmpty() && !activity.equals(nextActivity))) {
   generation++; events.clear(); evidence.clear(); window = -1;
   lastPresentedFingerprint = null;
   sensitiveSurface = false;
   if (!pkg.equals(p)) { activity = ""; activityWindow = -1; }
  } else if (!active(now)) {
   // A later observation cannot revive a callback from an expired watch.
   generation++; events.clear(); evidence.clear();
   sensitiveSurface = false;
  }
  pkg = p;
  if (!nextActivity.isEmpty()) { activity = nextActivity; activityWindow = observedWindow; }
  deadline = now + WATCH_MS;
 }
 synchronized boolean remember(int window, String text, long now) {
  prune(now);
  if (text.trim().isEmpty()) return false;
  // Keep strong evidence apart from animated child fragments: an eight-event ring
  // can otherwise lose a receipt in under 300 ms during a 35 ms event storm.
  boolean blocked = BLOCKED.matcher(text).find();
  PaymentParser.Result parsed = SUCCESS.matcher(text).find() ? PaymentParser.inspect(text) : null;
  blocked |= parsed != null && parsed.status.contains("多个金额");
  if (blocked || parsed != null && parsed.amount > 0) {
   if (blocked) events.removeIf(e -> e.window == window);
   evidence.removeIf(e -> e.window == window);
   while (evidence.size() >= 4) evidence.removeFirst();
   evidence.addLast(new EventText(window, text, now)); return true;
  }
  for (EventText e : events) if (e.window == window && e.text.equals(text)) return false;
  while (events.size() >= 8) events.removeFirst();
  events.addLast(new EventText(window, text, now)); return false;
 }
 synchronized List<String> recent(int window, long now) {
  prune(now);
  return remembered(window);
 }
 private List<String> remembered(int window) {
  List<String> out = new ArrayList<>();
  for (EventText e : events) if (window < 0 || e.window == window) out.add(e.text);
  for (EventText e : evidence) if (window < 0 || e.window == window) out.add(e.text);
  return out;
 }
 private void prune(long now) {
  while (!events.isEmpty() && now - events.peekFirst().time > EVENT_MS) events.removeFirst();
  while (!evidence.isEmpty() && now - evidence.peekFirst().time > EVENT_MS) evidence.removeFirst();
 }
 synchronized void window(int value) {
  if (value < 0) return;
  boolean replaced = window >= 0 && window != value;
  if (replaced) {
   generation++;
   lastPresentedFingerprint = null;
   sensitiveSurface = false;
   // The window event may arrive before this scan; keep only the new window's evidence.
   events.removeIf(e -> e.window != value);
   evidence.removeIf(e -> e.window != value);
  }
  if (!activity.isEmpty() && (activityWindow >= 0 ? activityWindow != value : replaced)) {
   // Scope each Activity hint to the window that produced it.
   activity = ""; activityWindow = -1; sensitiveSurface = false;
  }
  window = value;
 }
 synchronized void stop() {
  generation++; pkg = ""; activity = ""; window = -1; activityWindow = -1;
  sensitiveSurface = false; deadline = 0; events.clear(); evidence.clear(); lastPresentedFingerprint = null;
 }
 synchronized boolean active(long now) { return !pkg.isEmpty() && now <= deadline; }
 synchronized boolean accepts(long token, String p, long now) { return generation == token && pkg.equals(p) && active(now); }
 synchronized long token() { return generation; }
 synchronized String pkg() { return pkg; }
 synchronized String activity() { return activity; }
 synchronized boolean sensitiveActivity() { return sensitiveSurface || AUTH_ACTIVITY.matcher(activity).find(); }
 static boolean isAuthText(String text) { return text != null && AUTH_PROMPT.matcher(text).find(); }
 synchronized void confirmPaymentSurface(List<String> live, List<String> recent, boolean passwordVisible) {
  sensitiveSurface = passwordVisible || (live.isEmpty() ? recent : live).stream().anyMatch(PaymentScanSession::isAuthText);
 }

 synchronized void markHandled(int pageType, PaymentParser.ParsedBill bill, List<String> lines) {
  markHandled(pageType, bill.amountCents, bill.merchant, lines);
 }

 synchronized void markHandled(int pageType, long amountCents, String merchant, List<String> lines) {
  lastPresentedAmount = amountCents;
  lastPresentedFingerprint = fingerprint(pageType, amountCents, merchant, lines);
 }

 synchronized boolean pageHandled(int pageType, PaymentParser.ParsedBill bill, List<String> lines) {
  if (bill != null) return pageHandled(pageType, bill.amountCents, bill.merchant, lines);
  if (lastPresentedFingerprint != null && (!lastPresentedFingerprint.startsWith(pageType + "|")
      || !lines.isEmpty() && !lastPresentedFingerprint.endsWith("|" + contentDigest(lines)))) {
   lastPresentedFingerprint = null;
  }
  return false;
 }

 synchronized boolean pageHandled(int pageType, long amountCents, String merchant, List<String> lines) {
  if (lastPresentedFingerprint == null) return false;
  if (lastPresentedFingerprint.equals(fingerprint(pageType, amountCents, merchant, lines))) return true;
  lastPresentedFingerprint = null;
  return false;
 }

 synchronized void markHandled(long amount, List<String> live) {
  markHandled(0, amount, "", receiptContent(live, remembered(window), amount));
 }

 synchronized boolean pageHandled(List<String> live, List<String> recent) {
  if (lastPresentedFingerprint == null) return false;
  List<String> visible = live.isEmpty() ? recent : live;
  if (visible.isEmpty()) return false;
  if (blocking(visible)) { lastPresentedFingerprint = null; return false; }
  PaymentParser.Result current = resolve(live, recent);
  if (current.amount > 0) visible = receiptContent(live, recent, current.amount);
  return pageHandled(0, current.amount > 0 ? current.amount : lastPresentedAmount, "", visible);
 }

 private static List<String> receiptContent(List<String> live, List<String> recent, long amount) {
  if (amount > 0 && !recent.isEmpty() && allowsRecent(live, choose(live))) {
   for (int i = recent.size() - 1; i >= 0; i--) {
    String snapshot = recent.get(i);
    if (PaymentParser.parse(snapshot) == amount) return Collections.singletonList(snapshot);
   }
  }
  return live;
 }

 private static String fingerprint(int pageType, long amountCents, String merchant, List<String> lines) {
  return pageType + "|" + amountCents + "|" + merchant + "|" + contentDigest(lines);
 }

 private static String contentDigest(List<String> lines) {
  long hash = 0xcbf29ce484222325L;
  for (String line : lines) {
   if (line == null) continue;
   for (int i = 0; i < line.length(); i++) hash = (hash ^ line.charAt(i)) * 0x100000001b3L;
   hash = (hash ^ '\n') * 0x100000001b3L;
  }
  return Long.toHexString(hash);
 }
 static boolean ocrAllowed(List<String> live, List<String> recent, String activity) {
  boolean chrome = chromeOnly(live);
  List<String> evidence = chrome ? recent : live;
  if (AUTH_ACTIVITY.matcher(activity).find() || evidence.stream().anyMatch(PaymentScanSession::isAuthText)
      || contains(evidence, BLOCKED)) return false;
  return chrome && recent.isEmpty() || contains(evidence, PAYMENT_HINT) || PAYMENT_ACTIVITY.matcher(activity).find();
 }
 static boolean acceptsOcr(long amount, List<String> captured, List<String> live, List<String> recent, String activity) {
  if (amount <= 0 || !ocrAllowed(live, recent, activity)) return false;
  PaymentParser.Result current = resolve(live, recent);
  if (current.amount > 0) return current.amount == amount;
  if (blocking(live) || blocking(recent)) return false;
  // In the same WebView/window, navigation need not produce a new Activity identity.
  // Changed readable text needs a current matching amount; otherwise take a fresh image.
  return live.isEmpty() || live.equals(captured);
 }
 static PaymentParser.Result resolve(List<String> live, List<String> recent) {
  PaymentParser.Result result = choose(live);
  // A recent success must never override a readable failure, chat, different amount or navigation.
  if (allowsRecent(live, result)) {
   PaymentParser.Result fallback = choose(recent);
   if (fallback.amount > 0) return fallback;
  }
  return result;
 }
 private static boolean allowsRecent(List<String> live, PaymentParser.Result result) {
  return chromeOnly(live) || result.status.equals("支付成功，但未找到可确认的金额");
 }
 private static PaymentParser.Result choose(List<String> snapshots) {
  PaymentParser.Result result = PaymentParser.inspect(""); Set<Long> values = new HashSet<>();
  for (String text : snapshots) {
   PaymentParser.Result candidate = PaymentParser.inspect(text);
   if (BLOCKED.matcher(text).find() || candidate.status.contains("多个金额")) return new PaymentParser.Result(0, candidate.status);
   if (candidate.amount > 0) { values.add(candidate.amount); result = candidate; }
   else if (result.amount == 0) result = candidate;
  }
  return values.size() > 1 ? new PaymentParser.Result(0, "不同窗口提供多个金额，未自动选择") : result;
 }
 private static boolean blocking(List<String> snapshots) {
  for (String text : snapshots) if (BLOCKED.matcher(text).find() || PaymentParser.inspect(text).status.contains("多个金额")) return true;
  return choose(snapshots).status.contains("多个金额");
 }
 private static boolean contains(List<String> snapshots, Pattern pattern) {
  for (String text : snapshots) if (pattern.matcher(text).find()) return true;
  return false;
 }
 static boolean chromeOnly(List<String> snapshots) {
  for (String text : snapshots) {
   for (String row : LINE_BREAK.split(text)) {
    String trimmed = row.trim();
    if (!trimmed.isEmpty() && !WEB_CHROME.matcher(trimmed).matches()) return false;
   }
  }
  return true;
 }
}
