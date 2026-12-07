package cn.plainledger;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.KeyguardManager;
import android.content.*;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.hardware.HardwareBuffer;
import android.os.*;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.method.DigitsKeyListener;
import android.view.*;
import android.view.accessibility.*;
import android.widget.*;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class AutoBillService extends AccessibilityService {
 private static volatile boolean connected;
 private static volatile AutoBillService live;
 public static boolean isConnected() { return connected; }
 private static final long SCAN_DELAY_MS = 150L;
 private final Handler mainHandler = new Handler(Looper.getMainLooper());
 private HandlerThread worker;
 private Handler workerHandler;
 private PageMatchEngine engine = PageMatchEngine.empty();
 private final PaymentScanSession session = new PaymentScanSession();
 private final PaymentWindowOwnership ownership = new PaymentWindowOwnership();
 private volatile View overlay;
 private String overlayId = "";
 private boolean ocrBusy;
 private long lastOcr;
 // Scan scheduling and observation state share the session lock.
 private ScanTarget scanTarget;
 private long scanDueAt = -1;
 private int emptyTextScans;
 private int skipWindow = -1;
 // Only the worker reads window trees or updates their diagnostics.
 private int[] statistics = new int[5];
 private int roots, readErrors;
 private long lastImageHash, imageHashAt;
 private ScanTarget imageTarget;
 private final Runnable scanTask = this::runScanPass;
 private boolean screenOffRegistered;
 private final BroadcastReceiver screenOff = new BroadcastReceiver() {
  @Override public void onReceive(Context context, Intent intent) {
   if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) mainHandler.post(AutoBillService.this::dismiss);
  }
 };
 private SharedPreferences prefs() { return getSharedPreferences("auto_bill", 0); }
 private long now() { return SystemClock.elapsedRealtime(); }

 private final SharedPreferences.OnSharedPreferenceChangeListener changes = (p, key) -> {
  if ("enabled".equals(key)) {
   AutoBillKeepAlive.update(this);
   if (!p.getBoolean("enabled", false)) { stopWatching(); dismiss(); status("应用内识别已暂停"); }
   else status("服务已连接，等待受支持的支付页面");
  }
  if ("draft_opened".equals(key) || "draft".equals(key) || "draft_queue".equals(key)) mainHandler.post(this::dismissStaleOverlay);
  if ("ocr".equals(key) && p.getBoolean("ocr", false) && workerHandler != null) workerHandler.post(() -> LocalOcr.warmUp(this));
  if ("test_request".equals(key)) mainHandler.postDelayed(() -> {
   if (connected && prefs().getBoolean("enabled", false)) recognize(1234, "测试", true, "弹窗测试");
  }, 3000);
 };
 @Override protected void onServiceConnected() {
  super.onServiceConnected();
  try (InputStream in = getAssets().open("auto_bill_rules.json")) {
   ByteArrayOutputStream json = new ByteArrayOutputStream();
   byte[] buffer = new byte[4096];
   for (int n; (n = in.read(buffer)) != -1;) json.write(buffer, 0, n);
   engine = PageMatchEngine.fromJson(new String(json.toByteArray(), StandardCharsets.UTF_8));
  } catch (IOException | RuntimeException ignored) { engine = PageMatchEngine.empty(); }
  if (worker == null) {
   worker = new HandlerThread("AutoBillWorker", android.os.Process.THREAD_PRIORITY_BACKGROUND);
   worker.start();
   workerHandler = new Handler(worker.getLooper());
  }
  AccessibilityServiceInfo configuration = getServiceInfo();
  configuration.packageNames = engine.supportedPackages().toArray(new String[0]);
  configuration.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
    | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
    | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
  setServiceInfo(configuration);
  connected = true; live = this;
  prefs().registerOnSharedPreferenceChangeListener(changes);
  if (!screenOffRegistered) {
   IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
   if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOff, filter, Context.RECEIVER_NOT_EXPORTED);
   else registerReceiver(screenOff, filter);
   screenOffRegistered = true;
  }
  AutoBillKeepAlive.update(this);
  if (prefs().getBoolean("ocr", false)) workerHandler.post(() -> LocalOcr.warmUp(this));
  status(prefs().getBoolean("enabled", false) ? "服务已连接，等待受支持的支付页面" : "系统服务已连接，但应用内识别已暂停");
 }
 private void status(String text) {
  if (!text.equals(prefs().getString("status", "")))
   prefs().edit().putString("status", text).putLong("status_at", System.currentTimeMillis()).apply();
 }
 private void stopWatching() {
  engine.reset();
  synchronized (session) {
   cancelScan();
   scanTarget = null;
   emptyTextScans = 0;
   skipWindow = -1;
   session.stop();
   ownership.clear();
  }
 }

 @Override public void onAccessibilityEvent(AccessibilityEvent event) {
  if (event == null || !prefs().getBoolean("enabled", false) || !interactive()) return;
  String pkg = String.valueOf(event.getPackageName());
  if (!engine.supportedPackages().contains(pkg)) { stopWatching(); return; }
  int type = event.getEventType();
  int window = event.getWindowId();
  long time = now();

  if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
   String cls = event.getClassName() == null ? "" : String.valueOf(event.getClassName());
   PageMatchEngine.MatchResult match = engine.match(pkg, cls, time);
   synchronized (session) {
    ownership.observe(window, pkg, time);
    session.observe(pkg, match.skip ? "" : cls, window, time);
    if (match.skip && match.pageType <= 0) {
     skipWindow = window;
     if (scanTarget != null && scanTarget.window == window) {
      scanTarget = null;
      emptyTextScans = 0;
      cancelScan();
     }
     return;
    }
    if (!match.skip) skipWindow = -1;
    if (!PageMatchEngine.isConsumablePage(match.pageType)) {
     if (match.pageType == 0 || match.pageType == 207) {
      scanTarget = null;
      emptyTextScans = 0;
      cancelScan();
     }
     return;
    }
    session.window(window);
    long token = session.token();
    if (scanTarget == null || scanTarget.token != token || scanTarget.pageType != match.pageType
      || scanTarget.window != window) {
     scanTarget = new ScanTarget(pkg, match.pageType, window, token);
     emptyTextScans = 0;
    }
    rememberEventText(event, window, time);
    long delay = match.skip ? 220L : (match.immediate ? 0L : SCAN_DELAY_MS);
    scheduleScan(delay);
   }
   return;
  }

  if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
   int pageType = engine.currentPageType();
   synchronized (session) {
    if (skipWindow >= 0 && window == skipWindow) return;
    if (window != skipWindow) skipWindow = -1;
    if (!PageMatchEngine.isConsumablePage(pageType) || !pkg.equals(session.pkg())) return;
    ownership.observe(window, pkg, time);
    session.observe(pkg, "", window, time);
    session.window(window);
    long token = session.token();
    if (scanTarget == null || scanTarget.token != token || scanTarget.pageType != pageType
      || scanTarget.window != window) {
     scanTarget = new ScanTarget(pkg, pageType, window, token);
     emptyTextScans = 0;
    }
    rememberEventText(event, window, time);
    scheduleScan(pageType == 501 ? 0L : SCAN_DELAY_MS);
   }
  }
 }
 private void rememberEventText(AccessibilityEvent event, int window, long time) {
  if (event.isPassword()) return;
  StringBuilder text = new StringBuilder();
  for (CharSequence t : event.getText()) appendBounded(text, t);
  appendBounded(text, event.getContentDescription());
  session.remember(window, text.toString(), time);
 }
 private void cancelScan() {
  scanDueAt = -1;
  if (workerHandler != null) workerHandler.removeCallbacks(scanTask);
 }
 private void scheduleScan(long delay) {
  long due = SystemClock.uptimeMillis() + delay;
  if (delay > 0 && scanDueAt > 0 && scanDueAt <= due) return;
  workerHandler.removeCallbacks(scanTask);
  scanDueAt = due;
  workerHandler.postAtTime(scanTask, due);
 }
 private boolean interactive() { return interactive(this); }
 private static boolean interactive(Context c) {
  return c.getSystemService(PowerManager.class).isInteractive()
    && !c.getSystemService(KeyguardManager.class).isKeyguardLocked();
 }
 private static final class ScanTarget {
  final String pkg;
  final int pageType, window;
  final long token;
  ScanTarget(String pkg, int pageType, int window, long token) {
   this.pkg = pkg;
   this.pageType = pageType;
   this.window = window;
   this.token = token;
  }
  boolean matches(Foreground f) { return pkg.equals(f.pkg) && (window < 0 || f.window == window); }
 }
 private static final class Foreground { String pkg = ""; int window = -1; boolean ime, fromEvent; Rect bounds; }
 private Foreground foreground() {
  Foreground f = new Foreground();
  try { identifyRoot(f, getRootInActiveWindow()); } catch (RuntimeException ignored) {}
  List<AccessibilityWindowInfo> windows = windows();
  try {
   AccessibilityWindowInfo front = null;
   int priority = 0;
   for (AccessibilityWindowInfo w : windows) try {
    int type = w.getType();
    if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) f.ime = true;
    if (type == AccessibilityWindowInfo.TYPE_APPLICATION) {
     int rank = windowRank(w);
     if (rank > priority) { front = w; priority = rank; }
    }
   } catch (RuntimeException ignored) {}
   if (front != null) {
    Rect rect = new Rect();
    front.getBoundsInScreen(rect);
    if (!rect.isEmpty()) f.bounds = rect;
    if (f.pkg.isEmpty() || f.window != front.getId()) {
     f.pkg = "";
     f.window = front.getId();
     identifyRoot(f, front.getRoot());
    }
   }
  } catch (RuntimeException ignored) {
  } finally { for (AccessibilityWindowInfo w : windows) w.recycle(); }
  if (f.pkg.isEmpty() && f.window >= 0) synchronized (session) {
   f.pkg = ownership.owner(f.window, now());
   f.fromEvent = !f.pkg.isEmpty();
  }
  return f;
 }
 private static void identifyRoot(Foreground f, AccessibilityNodeInfo root) {
  if (root == null) return;
  try {
   CharSequence pkg = root.getPackageName();
   int window = root.getWindowId();
   if (pkg != null && (f.window < 0 || f.window == window)) {
    f.pkg = pkg.toString();
    f.window = window;
   }
  } finally { root.recycle(); }
 }
 private List<AccessibilityWindowInfo> windows() {
  try { return getWindows(); }
  catch (RuntimeException ignored) { return Collections.emptyList(); }
 }
 private static int windowRank(AccessibilityWindowInfo w) { return w.isFocused() ? 2 : w.isActive() ? 1 : 0; }
 private boolean sameTarget(ScanTarget target) {
  return connected && scanTarget == target && session.accepts(target.token, target.pkg, now());
 }
 private boolean observing(ScanTarget target) { return sameTarget(target); }
 private boolean current(ScanTarget target) {
  if (!prefs().getBoolean("enabled", false) || !interactive() || engine.currentPageType() != target.pageType) return false;
  synchronized (session) { return observing(target); }
 }

 private void runScanPass() {
  ScanTarget target;
  synchronized (session) {
   if (scanDueAt < 0 || SystemClock.uptimeMillis() < scanDueAt) return;
   scanDueAt = -1;
   target = scanTarget;
  }
  if (target == null || !PageMatchEngine.isConsumablePage(target.pageType) || !current(target)) return;
  Foreground f = foreground();
  PageText text = readSurface(target, f, true);
  if (text == null) return;
  int pageType = target.pageType;
  PaymentParser.ParsedBill bill = PaymentParser.parse(pageType, target.pkg, text.lines);
  if (bill == null && pageType >= 201 && pageType <= 300) {
   Foreground refreshed = foreground();
   if (refreshed.window != f.window) return;
   text = readSurface(target, refreshed, true);
   if (text == null) return;
   bill = PaymentParser.parse(pageType, target.pkg, text.lines);
  }
  if (bill != null) {
   deliverBill(target, bill, text.lines, "页面文字");
   return;
  }
  PaymentParser.Result fallback = PaymentScanSession.resolve(text.snapshots, text.recent);
  if (fallback.amount > 0) {
   if (!text.snapshots.isEmpty() && PaymentParser.inspect(text.snapshots.get(0)).amount == fallback.amount) {
    deliverBill(target, amountOnly(fallback.amount, target.pkg), text.lines, "页面文字");
    return;
   }
   for (int i = text.recent.size() - 1; i >= 0; i--) {
    String eventText = text.recent.get(i);
    if (PaymentParser.parse(eventText) == fallback.amount) {
     deliverBill(target, amountOnly(fallback.amount, target.pkg), Collections.singletonList(eventText), "页面文字");
     return;
    }
   }
  }
  boolean ocrEligible = prefs().getBoolean("ocr", false)
    && PaymentScanSession.ocrAllowed(text.snapshots, text.recent, session.activity());
  boolean hasMeaningfulText = (statistics[2] + statistics[3] > 0)
    && !PaymentScanSession.chromeOnly(text.snapshots) && !ocrEligible;
  if (hasMeaningfulText) {
   synchronized (session) {
    if (!observing(target)) return;
    emptyTextScans = 0;
    session.pageHandled(pageType, (PaymentParser.ParsedBill) null, text.lines);
   }
   status("已读取支付页面，尚未找到可确认的金额");
   return;
  }
  synchronized (session) {
   if (!observing(target)) return;
   emptyTextScans++;
   status(readErrors > 0 ? "窗口读取异常，等待页面更新" : ocrEligible ? "页面无可读文字，等待本地 OCR" : "页面无可读文字");
   if (ocrEligible) {
    if (emptyTextScans >= 2) {
     List<String> snapshots = text.snapshots;
     mainHandler.post(() -> offerOcr(target, snapshots));
    } else if (scanDueAt < 0) {
     // A static receipt may emit just one matched event.
     scheduleScan(SCAN_DELAY_MS);
    }
   }
  }
 }
 private static final class PageText {
  final List<String> lines, snapshots, recent;
  PageText(List<String> lines, List<String> recent) {
   this.lines = lines;
   this.snapshots = lines.isEmpty() ? Collections.emptyList() : Collections.singletonList(String.join("\n", lines));
   this.recent = recent;
  }
 }
 private PageText readSurface(ScanTarget target, Foreground f, boolean diagnostic) {
  if (!target.matches(f) || !current(target)) return null;
  List<String> lines = collectOrderedLines(f, target.pkg);
  PageText text;
  boolean sensitive;
  synchronized (session) {
   if (!observing(target)) return null;
   text = new PageText(lines, session.recent(f.window, now()));
   session.confirmPaymentSurface(text.snapshots, text.recent, statistics[4] > 0);
   sensitive = statistics[4] > 0 || session.sensitiveActivity();
   if (sensitive) emptyTextScans = 0;
  }
  if (diagnostic) saveDiagnostic(f);
  if (sensitive) {
   status("登录、密码或验证界面已跳过识别");
   return null;
  }
  return text;
 }
 private List<String> collectOrderedLines(Foreground f, String pkg) {
  statistics = new int[5]; roots = 0; readErrors = 0;
  List<String> lines = Collections.emptyList();
  try { lines = readRoot(getRootInActiveWindow(), pkg, f.window); }
  catch (RuntimeException ignored) { readErrors++; }
  if (lines.size() >= 3 || statistics[4] > 0) return lines;
  List<AccessibilityWindowInfo> windows = windows();
  try {
   for (int rank = 2; rank >= 0; rank--) {
    for (AccessibilityWindowInfo w : windows) try {
     if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION || windowRank(w) != rank) continue;
     int window = w.getId();
     if (f.window >= 0 && window != f.window) continue;
     List<String> candidate = readRoot(w.getRoot(), pkg, window);
     if (candidate.size() >= lines.size()) lines = candidate;
     if (lines.size() >= 3 || statistics[4] > 0) return lines;
    } catch (RuntimeException ignored) { readErrors++; }
   }
  } finally { for (AccessibilityWindowInfo w : windows) w.recycle(); }
  return lines;
 }
 private List<String> readRoot(AccessibilityNodeInfo root, String pkg, int window) {
  if (root == null) return Collections.emptyList();
  try {
   if (!pkg.equals(String.valueOf(root.getPackageName())) || window >= 0 && root.getWindowId() != window)
    return Collections.emptyList();
   roots++;
   StringBuilder text = new StringBuilder();
   int[] count = new int[5];
   collect(root, text, 0, count);
   for (int i = 0; i < count.length; i++) statistics[i] += count[i];
   List<String> lines = new ArrayList<>();
   for (String line : text.toString().split("\\r?\\n")) if (!line.trim().isEmpty()) lines.add(line);
   return lines;
  } finally { root.recycle(); }
 }
 static void collect(AccessibilityNodeInfo n, StringBuilder out, int depth, int[] count) {
  if (depth > 40 || count[0]++ >= 1600 || out.length() >= 30000) return;
  try {
   if (n.isPassword()) { if (n.isVisibleToUser()) count[4]++; return; }
  } catch (RuntimeException ignored) { return; }
  try { if (n.isVisibleToUser()) count[1]++; } catch (RuntimeException ignored) {}
  CharSequence text = null;
  try {
   text = n.getText();
   if (text != null) { count[2] += text.length(); appendBounded(out, text); }
  } catch (RuntimeException ignored) {}
  try {
   CharSequence description = n.getContentDescription();
   if (description != null && !TextUtils.equals(description, text)) {
    count[3] += description.length();
    appendBounded(out, description);
   }
  } catch (RuntimeException ignored) {}
  int children;
  try { children = n.getChildCount(); } catch (RuntimeException ignored) { return; }
  for (int i = 0; i < children && count[0] < 1600 && out.length() < 30000; i++) {
   AccessibilityNodeInfo child = null;
   try {
    child = n.getChild(i);
    if (child != null) collect(child, out, depth + 1, count);
   } catch (RuntimeException ignored) {
   } finally { if (child != null) child.recycle(); }
  }
 }
 private static void appendBounded(StringBuilder text, CharSequence value) {
  if (value == null || text.length() >= 30000) return;
  int limit = Math.min(value.length(), 29999 - text.length());
  text.append(value, 0, limit).append('\n');
 }
 private static PaymentParser.ParsedBill amountOnly(long amount, String pkg) {
  return new PaymentParser.ParsedBill(amount, PaymentParser.EXPENSE, PaymentParser.sourceForPackage(pkg), "", "", 0, false, "");
 }
 private void deliverBill(ScanTarget target, PaymentParser.ParsedBill bill, List<String> lines, String channel) {
  synchronized (session) {
   if (!observing(target) || session.sensitiveActivity()) return;
   emptyTextScans = 0;
   if (session.pageHandled(target.pageType, bill, lines)) return;
  }
  mainHandler.post(() -> {
   if (!current(target)) return;
   Foreground liveFront = foreground();
   if (!liveFront.pkg.isEmpty() && !target.pkg.equals(liveFront.pkg)) return;
   if (session.sensitiveActivity() || session.pageHandled(target.pageType, bill, lines)) return;
   if (recognizeParsed(bill, false, channel)) {
    synchronized (session) {
     if (sameTarget(target)) session.markHandled(target.pageType, bill, lines);
    }
   }
  });
 }
 private void saveDiagnostic(Foreground f) {
  try {
   JSONObject d = new JSONObject(); d.put("windows", roots); d.put("nodes", statistics[0]); d.put("visible", statistics[1]);
   d.put("textChars", statistics[2]); d.put("descriptionChars", statistics[3]); d.put("readErrors", readErrors);
   d.put("passwordNodesSkipped", statistics[4]); d.put("package", session.pkg()); d.put("activity", session.activity());
   d.put("capabilities", getServiceInfo().getCapabilities()); d.put("serviceFlags", getServiceInfo().flags);
   d.put("sdk", Build.VERSION.SDK_INT); d.put("foregroundPackage", f.pkg); d.put("window", f.window); d.put("foregroundFromEvent", f.fromEvent); d.put("watching", session.active(now()));
   prefs().edit().putString("diagnostic", d.toString()).apply();
  } catch (Exception ignored) {}
 }
 private void ocrSkipped(String reason) { prefs().edit().putString("capture_status", reason).apply(); status(reason); }
 private boolean ocrCurrent(ScanTarget target) {
  return current(target) && prefs().getBoolean("ocr", false) && !session.sensitiveActivity();
 }
 private void offerOcr(ScanTarget target, List<String> snapshots) {
  if (!ocrCurrent(target)) return;
  if (Build.VERSION.SDK_INT < 30) { ocrSkipped("系统版本不支持无障碍截图"); return; }
  Foreground liveFront = foreground();
  if (!target.matches(liveFront)) return;
  if (liveFront.ime) { ocrSkipped("检测到输入法窗口，等待输入法关闭"); return; }
  long wait = 1500L - (now() - lastOcr);
  if (ocrBusy || wait > 0) {
   synchronized (session) {
    if (observing(target) && scanDueAt < 0) scheduleScan(Math.max(300L, wait));
   }
   return;
  }
  capture(target, liveFront.window, liveFront.bounds, snapshots);
 }
 private PageText readOcrSurface(ScanTarget target, int window) {
  if (!ocrCurrent(target)) return null;
  Foreground f = foreground();
  if (f.ime || f.window != window) return null;
  PageText text = readSurface(target, f, false);
  return text != null && PaymentScanSession.ocrAllowed(text.snapshots, text.recent, session.activity()) ? text : null;
 }
 private void capture(ScanTarget target, int window, Rect windowBounds, List<String> captured) {
  Handler background = workerHandler;
  if (background == null || !ocrCurrent(target)) { finishCapture(); return; }
  ocrBusy = true; lastOcr = now(); status("正在本机识别支付截图，图片不保存、不上传");
  try {
   TakeScreenshotCallback callback = new TakeScreenshotCallback() {
    public void onSuccess(ScreenshotResult result) {
     if (!background.post(() -> processScreenshot(background, target, window, windowBounds, captured, result))) {
      result.getHardwareBuffer().close();
      finishCapture();
     }
    }
    public void onFailure(int code) {
     if (ocrCurrent(target)) {
      ocrSkipped(code == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW ? "当前窗口禁止截图，请手动记账"
        : "系统截图失败（代码 " + code + "），等待页面更新");
     }
     finishCapture();
    }
   };
   if (Build.VERSION.SDK_INT >= 34 && window >= 0) takeScreenshotOfWindow(window, getMainExecutor(), callback);
   else takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), callback);
  } catch (RuntimeException error) { ocrSkipped("未取得系统截图能力，等待页面更新"); finishCapture(); }
 }
 private void processScreenshot(Handler background, ScanTarget target, int window, Rect windowBounds, List<String> captured, ScreenshotResult result) {
  Bitmap image = null;
  boolean submitted = false;
  try {
   try (HardwareBuffer buffer = result.getHardwareBuffer()) {
    if (readOcrSurface(target, window) == null) return;
    Bitmap hardware = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
    if (hardware == null) throw new IllegalStateException();
    Bitmap software;
    try {
     software = hardware.copy(Bitmap.Config.ARGB_8888, false);
    } finally { hardware.recycle(); }
    if (software == null || software == hardware) throw new IllegalStateException();
    image = software;
   }
   if (Build.VERSION.SDK_INT < 34 && windowBounds != null && !windowBounds.isEmpty()) {
    Rect crop = new Rect(windowBounds);
    int width = image.getWidth(), height = image.getHeight();
    if (crop.intersect(0, 0, width, height) && (crop.width() < width || crop.height() < height)) {
     Bitmap original = image;
     image = Bitmap.createBitmap(original, crop.left, crop.top, crop.width(), crop.height());
     if (image != original) original.recycle();
    }
   }
   if (!checkImage(target, image) || !ocrCurrent(target)) return;
   LocalOcr.read(this, image, new LocalOcr.Callback() {
    public void done(String text, long elapsed) {
     if (!background.post(() -> {
      try { finishOcr(target, window, captured, text, elapsed); }
      finally { mainHandler.post(AutoBillService.this::finishCapture); }
     })) mainHandler.post(AutoBillService.this::finishCapture);
    }
    public void failed(String reason) {
     background.post(() -> { imageTarget = null; if (ocrCurrent(target)) status(reason); });
     mainHandler.post(AutoBillService.this::finishCapture);
    }
   });
   submitted = true;
  } catch (RuntimeException error) {
   if (ocrCurrent(target)) ocrSkipped("截图转换失败，等待页面更新");
  } finally {
   if (!submitted) {
    if (image != null && !image.isRecycled()) image.recycle();
    mainHandler.post(this::finishCapture);
   }
  }
 }
 private boolean checkImage(ScanTarget target, Bitmap image) {
  Bitmap sample = Bitmap.createScaledBitmap(image, 64, 128, true);
  long hash = 0;
  boolean nonBlack = false;
  try {
   for (int y = 7; y < 118; y++) for (int x = 0; x < 64; x++) {
    int pixel = sample.getPixel(x, y);
    hash = 31 * hash + (pixel & 0x00F8F8F8);
    if (Color.red(pixel) > 32 || Color.green(pixel) > 32 || Color.blue(pixel) > 32) nonBlack = true;
   }
  } finally { if (sample != image) sample.recycle(); }
  if (!nonBlack) {
   ocrSkipped("系统截图返回空白画面，等待页面更新");
   return false;
  }
  prefs().edit().putString("capture_status", "已取得非空白截图，仅内存处理").apply();
  long time = now();
  if (target == imageTarget && hash == lastImageHash && time - imageHashAt < 3000) return false;
  imageTarget = target; lastImageHash = hash; imageHashAt = time;
  return true;
 }
 private void finishOcr(ScanTarget target, int window, List<String> captured, String ocrText, long elapsed) {
  if (PaymentScanSession.isAuthText(ocrText)) { status("登录、密码或验证界面已跳过识别"); return; }
  PageText text = readOcrSurface(target, window);
  if (text == null) return;
  prefs().edit().putLong("ocr_ms", elapsed).apply();
  PaymentParser.ParsedBill fromPage = PaymentParser.parse(target.pageType, target.pkg, text.lines);
  if (fromPage != null) {
   deliverBill(target, fromPage, text.lines, "页面文字");
   return;
  }
  List<String> ocrLines = PaymentParser.ocrLines(ocrText);
  PaymentParser.ParsedBill scenarioBill = PaymentParser.parse(target.pageType, target.pkg, ocrLines);
  if (scenarioBill != null) {
   if (PaymentScanSession.acceptsOcr(scenarioBill.amountCents, captured, text.snapshots, text.recent, session.activity())) {
    List<String> fingerprint = text.lines.isEmpty() ? ocrLines : text.lines;
    deliverBill(target, scenarioBill, fingerprint, "本地 OCR");
   } else status("页面文字已变化，已丢弃过期 OCR 结果");
   return;
  }
  PaymentParser.Result parsed = PaymentParser.inspectOcr(ocrText);
  if (parsed.amount <= 0) status("本地 OCR 已完成：" + parsed.status);
  else if (PaymentScanSession.acceptsOcr(parsed.amount, captured, text.snapshots, text.recent, session.activity())) {
   List<String> fingerprint = text.lines.isEmpty() ? Collections.singletonList(ocrText.trim()) : text.lines;
   deliverBill(target, amountOnly(parsed.amount, target.pkg), fingerprint, "本地 OCR");
  } else status("页面文字已变化，已丢弃过期 OCR 结果");
 }
 private void finishCapture() { ocrBusy = false; }

 private boolean recognize(long amount, String source, boolean test, String channel) {
  return recognize(amount, source, test, channel, null, null, null, 0, 0);
 }
 private boolean recognizeParsed(PaymentParser.ParsedBill bill, boolean test, String channel) {
  return recognize(bill.amountCents, bill.source, test, channel, bill.merchant, bill.payMethod, bill.direction,
    bill.occurredAtMs, bill.serviceFeeCents);
 }
 private boolean recognize(long amount, String source, boolean test, String channel,
   String merchant, String payMethod, String direction, long occurredAtMs, long serviceFeeCents) {
  try {
   AutoBillDrafts.Offer offer = AutoBillDrafts.offer(this, amount, source, channel, test, merchant, payMethod,
     direction, occurredAtMs, serviceFeeCents);
   if (offer == null) return false;
   if (offer.draft.optBoolean("quickConfirmed")) return true;
   if (test && !offer.draft.optBoolean("test")) return false;
   status(offer.queued ? "新账单已进入待核对队列，共 " + offer.pendingCount + " 笔" : "已通过" + channel + "识别，等待核对");
   if (!interactive()) return true;
   if (overlay != null) return true;
   show(offer.draft, offer.pendingCount);
   return true;
  } catch (Exception e) {
   status(e instanceof IllegalStateException && e.getMessage() != null
     ? e.getMessage() : "识别成功，但草稿准备失败，请检查待核对队列");
   return false;
  }
 }
 public static void notification(Context c, long amount, String source) {
  AutoBillService service = live;
  if (service != null) {
   service.mainHandler.post(() -> {
    if (live == service && service.prefs().getBoolean("enabled", false)) service.recognize(amount, source, false, "支付通知");
   });
   return;
  }
  try {
   AutoBillDrafts.Offer offer = AutoBillDrafts.offer(c, amount, source, "支付通知", false);
   if (offer != null && !offer.draft.optBoolean("quickConfirmed")) {
    AutoBillDrafts.status(c, "通知已识别，账单待核对，打开简账查看");
    openDraftWithFallback(c, new Handler(Looper.getMainLooper()), AutoBillDrafts.identity(offer.draft),
      offer.draft, offer.pendingCount);
   }
  } catch (Exception e) {
   AutoBillDrafts.status(c, e instanceof IllegalStateException && e.getMessage() != null
     ? e.getMessage() : "通知已识别，请打开简账核对");
  }
 }
 private static void openDraftWithFallback(Context c, Handler handler, String id, JSONObject draft, int pendingCount) {
  if (interactive(c)) {
   try {
    AutoBillDrafts.bringToFront(c, id);
    AutoBillDrafts.open(c);
   } catch (RuntimeException e) {
    AutoBillDrafts.status(c, e instanceof IllegalStateException && e.getMessage() != null
      ? e.getMessage() : "请通过通知打开简账核对");
   }
  }
  handler.postDelayed(() -> {
   if (!MainActivity.isForeground() && !id.equals(c.getSharedPreferences("auto_bill", 0).getString("draft_opened", ""))
     && AutoBillDrafts.contains(c, id)) AutoBillReviewNotification.notifyUrgentFallback(c, draft, pendingCount);
  }, 200L);
 }
 private void dismissStaleOverlay() {
  if (overlay != null && (!prefs().getBoolean("enabled", false) || overlayId.equals(prefs().getString("draft_opened", ""))
    || !AutoBillDrafts.contains(this, overlayId))) dismiss();
 }
 private void showNextPendingOverlay() {
  if (!interactive() || overlay != null) return;
  String pending = AutoBillDrafts.peekNextUnconfirmed(this);
  if ("null".equals(pending)) return;
  JSONObject next;
  try {
   next = new JSONObject(pending);
  } catch (JSONException ignored) { return; }
  int pendingCount = next.optBoolean("test") ? 0 : 1;
  String id = AutoBillDrafts.identity(next);
  try {
   JSONArray queue = new JSONArray(prefs().getString("draft_queue", "[]"));
   for (int i = 0; i < queue.length(); i++) {
    JSONObject draft = queue.optJSONObject(i);
    if (draft != null && !draft.optBoolean("test") && !draft.optBoolean("quickConfirmed")
      && !id.equals(AutoBillDrafts.identity(draft))) pendingCount++;
   }
  } catch (JSONException ignored) {}
  show(next, pendingCount);
 }
 private void show(JSONObject draft, int pendingCount) {
  if (!interactive()) return;
  dismiss();
  long amountCents = draft.optLong("amount");
  String source = draft.optString("source"), id = AutoBillDrafts.identity(draft);
  String direction = draft.optString("direction", PaymentParser.EXPENSE);
  boolean test = draft.optBoolean("test"), income = PaymentParser.INCOME.equals(direction);
  boolean isTransfer = PaymentParser.TRANSFER.equals(direction);
  int ink = MainActivity.uiColor(this, "ink", Color.rgb(33, 78, 67));
  int primary = MainActivity.uiColor(this, "primary", Color.rgb(33, 78, 67));
  int soft = MainActivity.uiColor(this, "soft", Color.LTGRAY);
  float radius = MainActivity.uiRadius(this);
  LinearLayout box = new LinearLayout(this);
  box.setOrientation(LinearLayout.VERTICAL);
  box.setPadding(dp(20), dp(16), dp(20), dp(12));
  box.setBackground(rounded(MainActivity.uiColor(this, "paper", Color.WHITE), radius));
  box.setFocusableInTouchMode(true);
  box.requestFocus();

  TextView title = new TextView(this);
  String flow = income ? "收入" : isTransfer ? "转账" : "支出";
  title.setText(test ? "测试弹窗" : "识别到" + source + flow);
  title.setTextColor(ink);
  title.setTextSize(18);
  box.addView(title);
  if (draft.optBoolean("possibleDuplicate")) {
   TextView duplicate = new TextView(this);
   duplicate.setText("2 分钟内已有同额账单，可能重复");
   duplicate.setTextColor(ink);
   duplicate.setBackground(rounded(soft, radius));
   duplicate.setPadding(dp(10), dp(5), dp(10), dp(5));
   box.addView(duplicate);
  }

  EditText amount = new EditText(this);
  amount.setSingleLine(true);
  amount.setHint("金额（元）");
  amount.setTextColor(ink);
  amount.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
  amount.setKeyListener(DigitsKeyListener.getInstance(Locale.ROOT, false, true));
  amount.setText(BigDecimal.valueOf(amountCents, 2).toPlainString());
  box.addView(amount, new LinearLayout.LayoutParams(-1, -2));
  EditText note = new EditText(this);
  note.setSingleLine(true);
  note.setHint("备注");
  note.setTextColor(ink);
  note.setFilters(new InputFilter[]{new InputFilter.LengthFilter(120)});
  String merchant = draft.optString("merchant");
  String defaultNote = merchant.isEmpty() ? source + "支付" : source + " · " + merchant;
  note.setText(draft.isNull("note") ? (test ? "自动记账测试（虚构金额）" : defaultNote) : draft.optString("note"));
  box.addView(note, new LinearLayout.LayoutParams(-1, -2));

  RadioGroup chips = categoryChips(income, draft.optString("category"), ink, primary, soft, radius);
  addChipRow(box, chips);
  String existingAccount = draft.optString("account");
  Map<String, String> accountOptions = isTransfer ? Collections.emptyMap() : overlayAccounts();
  RadioGroup accounts;
  if (accountOptions.isEmpty()) accounts = null;
  else {
   String selected = accountOptions.containsKey(existingAccount) ? existingAccount
     : resolveOverlayAccount(draft.optString("payMethod"), source);
   accounts = choiceChips(accountOptions, selected, "", ink, primary, soft, radius);
   TextView label = new TextView(this);
   label.setText("账户");
   label.setTextColor(ink);
   box.addView(label);
   addChipRow(box, accounts);
  }

  LinearLayout actions = new LinearLayout(this);
  box.addView(actions, new LinearLayout.LayoutParams(-1, -2));
  if (!test && !isTransfer) {
   Button quick = action(actions, "直接记录", primary, Color.WHITE);
   quick.setOnClickListener(v -> {
    long cents = validatedEditedCents(amount);
    if (cents <= 0) return;
    String selectedCategory = checkedChip(chips, ""), selectedAccountId = checkedChip(accounts, existingAccount);
    boolean saved;
    try {
     saved = AutoBillDrafts.confirmQuickSave(this, id, cents, note.getText().toString(), selectedCategory,
       direction, selectedAccountId);
    } catch (IllegalStateException e) { toast(e.getMessage()); return; }
    dismiss();
    AutoBillReviewNotification.cancelUrgent(this);
    showNextPendingOverlay();
    toast(saved ? "已记录，打开简账自动同步" : "这笔草稿已处理");
   });
  }
  action(actions, "完整核对", isTransfer ? primary : soft, isTransfer ? Color.WHITE : ink).setOnClickListener(v -> {
   long edited = validatedEditedCents(amount);
   if (edited <= 0) return;
   String selectedCategory = checkedChip(chips, ""), selectedAccountId = checkedChip(accounts, existingAccount);
   try {
    AutoBillDrafts.updateDraftFields(this, id, edited, note.getText().toString(), selectedCategory, selectedAccountId);
   } catch (IllegalStateException e) { toast(e.getMessage()); return; }
   dismiss();
   openDraftWithFallback(this, mainHandler, id, draft, pendingCount);
  });
  action(actions, "忽略", soft, ink).setOnClickListener(v -> {
   try { AutoBillDrafts.discard(this, id); }
   catch (IllegalStateException e) { toast(e.getMessage()); return; }
   AutoBillReviewNotification.cancelUrgent(this);
   dismiss();
   showNextPendingOverlay();
  });

  WindowManager.LayoutParams lp = new WindowManager.LayoutParams(-1, -2, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.RGBA_8888);
  lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN;
  lp.gravity = Gravity.BOTTOM;
  try {
   ((WindowManager)getSystemService(WINDOW_SERVICE)).addView(box, lp);
   overlayId = id;
   overlay = box;
  } catch (RuntimeException ignored) { openDraftWithFallback(this, mainHandler, id, draft, pendingCount); }
 }
 private void addChipRow(LinearLayout box, RadioGroup chips) {
  HorizontalScrollView scroll = new HorizontalScrollView(this);
  scroll.setHorizontalScrollBarEnabled(false);
  scroll.addView(chips);
  box.addView(scroll, new LinearLayout.LayoutParams(-1, -2));
  scroll.post(() -> {
   View checked = chips.findViewById(chips.getCheckedRadioButtonId());
   if (checked != null) scroll.scrollTo(checked.getLeft(), 0);
  });
 }
 private Map<String, String> overlayAccounts() {
  Map<String, String> accounts = new LinkedHashMap<>();
  try {
   JSONArray cache = new JSONArray(AutoBillDrafts.getCachedAccountsJson(this));
   for (int i = 0; i < cache.length(); i++) {
    JSONObject account = cache.optJSONObject(i);
    if (account == null) continue;
    String id = account.optString("id"), name = account.optString("name");
    if (!id.isEmpty() && !name.trim().isEmpty()) accounts.put(id, name);
   }
  } catch (JSONException ignored) {}
  return accounts;
 }
 private String resolveOverlayAccount(String payMethod, String source) {
  Map<String, String> accounts = overlayAccounts();
  String matched = matchOverlayAccount(accounts, payMethod);
  if (matched.isEmpty()) matched = matchOverlayAccount(accounts, source);
  if (matched.isEmpty() && !accounts.isEmpty()) matched = accounts.keySet().iterator().next();
  return matched;
 }
 private static String matchOverlayAccount(Map<String, String> accounts, String rawHint) {
  String hint = rawHint == null ? "" : rawHint.trim().toLowerCase(Locale.ROOT);
  if (hint.isEmpty()) return "";
  String keyword = accountKeyword(hint), namedMatch = "", keywordMatch = "";
  int matchedLength = 0;
  for (Map.Entry<String, String> account : accounts.entrySet()) {
   String id = account.getKey(), name = account.getValue().trim().toLowerCase(Locale.ROOT);
   if (hint.equals(name) || hint.equalsIgnoreCase(id)) return id;
   String accountKey = accountKeyword(name);
   if (accountKey.isEmpty()) accountKey = accountKeyword(id.toLowerCase(Locale.ROOT));
   boolean matchesKeyword = !keyword.isEmpty() && keyword.equals(accountKey);
   if (matchesKeyword && keywordMatch.isEmpty()) keywordMatch = id;
   if ((keyword.isEmpty() || accountKey.isEmpty() || matchesKeyword) && name.length() > matchedLength
     && (hint.contains(name) || name.contains(hint))) {
    namedMatch = id;
    matchedLength = name.length();
   }
  }
  return namedMatch.isEmpty() ? keywordMatch : namedMatch;
 }
 private static String accountKeyword(String hint) {
  if (hint.equals("bank") || hint.contains("银行") || hint.contains("信用卡") || hint.contains("储蓄卡")
    || hint.contains("借记卡") || hint.contains("贷记卡")) return "bank";
  if (hint.equals("wechat") || hint.contains("微信") || hint.contains("零钱")) return "wechat";
  if (hint.equals("alipay") || hint.contains("支付宝") || hint.contains("余额宝")) return "alipay";
  return "";
 }
 private RadioGroup categoryChips(boolean income, String selected, int ink, int primary, int soft, float radius) {
  String type = income ? PaymentParser.INCOME : PaymentParser.EXPENSE;
  String preferred = income ? "收款" : "餐饮";
  Map<String, String> categories = new LinkedHashMap<>();
  try {
   JSONArray cache = new JSONArray(AutoBillDrafts.getCachedCategoriesJson(this));
   for (int i = 0; i < cache.length(); i++) {
    JSONObject category = cache.optJSONObject(i);
    if (category == null || !type.equals(category.optString("type")) || !category.optString("parentId").isEmpty()) continue;
    String id = category.optString("id"), name = category.optString("name");
    if (!id.isEmpty() && !name.isEmpty()) categories.put(id, name);
   }
  } catch (JSONException ignored) {}
  if (categories.isEmpty()) {
   String[] defaults = income ? new String[]{"收款", "红包", "工资", "其它"} : new String[]{"餐饮", "购物", "交通", "其它"};
   for (String name : defaults) categories.put(name, name);
  }
  return choiceChips(categories, selected, preferred, ink, primary, soft, radius);
 }
 private RadioGroup choiceChips(Map<String, String> options, String selected, String preferred, int ink, int primary,
   int soft, float radius) {
  RadioGroup chips = new RadioGroup(this);
  chips.setOrientation(LinearLayout.HORIZONTAL);
  int defaultId = View.NO_ID, preferredId = View.NO_ID, selectedId = View.NO_ID;
  int[][] states = {{android.R.attr.state_checked}, {}};
  ColorStateList colors = new ColorStateList(states, new int[]{Color.WHITE, ink});
  for (Map.Entry<String, String> option : options.entrySet()) {
   RadioButton chip = new RadioButton(this);
   chip.setId(View.generateViewId());
   chip.setTag(option.getKey());
   chip.setText(option.getValue());
   chip.setSingleLine(true);
   chip.setTextColor(colors);
   chip.setButtonDrawable(null);
   chip.setPadding(dp(12), 0, dp(12), 0);
   chip.setMinHeight(dp(40));
   StateListDrawable background = new StateListDrawable();
   background.addState(states[0], rounded(primary, radius));
   background.addState(states[1], rounded(soft, radius));
   chip.setBackground(background);
   RadioGroup.LayoutParams lp = new RadioGroup.LayoutParams(-2, -2);
   lp.setMarginEnd(dp(6));
   chips.addView(chip, lp);
   if (defaultId == View.NO_ID) defaultId = chip.getId();
   if (preferred.equals(option.getValue())) preferredId = chip.getId();
   if (selected.equals(option.getKey())) selectedId = chip.getId();
  }
  chips.check(selectedId != View.NO_ID ? selectedId : preferredId != View.NO_ID ? preferredId : defaultId);
  return chips;
 }
 private static String checkedChip(RadioGroup chips, String fallback) {
  if (chips == null) return fallback;
  RadioButton checked = chips.findViewById(chips.getCheckedRadioButtonId());
  return checked == null ? fallback : (String)checked.getTag();
 }
 private static long validatedEditedCents(EditText amount) {
  long cents = editedCents(amount.getText().toString().trim());
  if (cents <= 0) {
   amount.setError("请输入大于 0 的金额，最多两位小数");
   amount.requestFocus();
  }
  return cents;
 }
 private static long editedCents(String value) {
  if (!value.matches("[0-9]{1,9}(?:\\.[0-9]{0,2})?|\\.[0-9]{1,2}")) return 0;
  return new BigDecimal(value).movePointRight(2).longValueExact();
 }
 private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
 private static GradientDrawable rounded(int color, float radius) {
  GradientDrawable bg = new GradientDrawable();
  bg.setColor(color);
  bg.setCornerRadius(radius);
  return bg;
 }
 private Button action(LinearLayout row, String label, int background, int textColor) {
  Button button = new Button(this);
  button.setText(label);
  button.setTextColor(textColor);
  button.setBackgroundTintList(ColorStateList.valueOf(background));
  row.addView(button, new LinearLayout.LayoutParams(0, -2, 1));
  return button;
 }
 private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show(); }
 private void dismiss() {
  if (overlay == null) return;
  try { ((WindowManager)getSystemService(WINDOW_SERVICE)).removeView(overlay); }
  catch (IllegalArgumentException ignored) {}
  overlay = null;
  overlayId = "";
 }
 @Override public void onInterrupt() { stopWatching(); dismiss(); status("无障碍服务被中断"); }
 @Override public void onDestroy() {
  connected = false;
  live = null;
  prefs().unregisterOnSharedPreferenceChangeListener(changes);
  if (screenOffRegistered) {
   unregisterReceiver(screenOff);
   screenOffRegistered = false;
  }
  stopWatching();
  if (worker != null) worker.quitSafely();
  mainHandler.removeCallbacksAndMessages(null);
  dismiss();
  super.onDestroy();
 }
}
