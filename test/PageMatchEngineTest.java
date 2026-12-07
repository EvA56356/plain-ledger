import cn.plainledger.PageMatchEngine;
import cn.plainledger.PageMatchEngine.MatchResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

public class PageMatchEngineTest {
 private static final String WECHAT = "com.tencent.mm";
 private static final String ALIPAY = "com.eg.android.AlipayGphone";
 private static final String TAOBAO = "com.taobao.taobao";
 private static final String UNIONPAY = "com.unionpay";
 private static final String PDD = "com.xunmeng.pinduoduo";
 private static final String ORDER_HANDLER = "com.tencent.mm.plugin.wallet_index.ui.OrderHandlerUI";
 private static final String MSP_CASHIER = "com.alipay.android.msp.ui.views.MspContainerActivity";
 private static int checks;

 public static void main(String[] args) throws Exception {
  priorityAndDebounce();
  String path = args.length == 0 ? "android/assets/auto_bill_rules.json" : args[0];
  PageMatchEngine engine = PageMatchEngine.fromJson(new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8));
  check(engine.supportedPackages().size() == 13, "The asset lists all 13 payment packages");
  check(!engine.supportedPackages().contains("alipaySkip") && !engine.supportedPackages().contains("normalSkip"), "Pseudo-packages stay out of the allowlist");

  MatchResult union = engine.match(UNIONPAY, "com.unionpay.uppay.PayActivity", 1000);
  check(union.pageType == 501 && union.immediate && union.paySource == 1 && !union.skip, "UnionPay sets its source and scans immediately");
  alipaySkip(engine);
  MatchResult dialog = engine.match(WECHAT, "android.app.Dialog", 1150);
  check(dialog.skip && dialog.pageType == -1 && dialog.paySource == 1 && engine.currentPageType() == 501, "A normal dialog preserves the page and source");
  check(engine.match("unknown.pkg", "android.widget.FrameLayout", 1151).skip, "normalSkip also applies to an unmatched package");

  MatchResult taobao = engine.match(TAOBAO, MSP_CASHIER, 1200);
  check(taobao.pageType == 301 && taobao.paySource == 1 && !taobao.skip, "Taobao's cashier uses the 501-to-301 transition");
  check(engine.match(TAOBAO, "com.taobao.android.sku.widget.SkuDialogFragment", 1250).skip && engine.currentPageType() == 301, "Taobao SKU dialog skips without clobbering cashier context");
  MatchResult taobaoReturn = engine.match(TAOBAO, "com.taobao.OrderDetail", 1300);
  check(taobaoReturn.pageType == 351 && taobaoReturn.paySource == 0, "The eligible Taobao prefix maps 301 to 351");
  check(engine.match(TAOBAO, "com.taobao.OrderDetail", 1301).pageType == 351, "Repeated events keep the entered page route");
  engine.reset();
  engine.match(UNIONPAY, "com.unionpay.uppay.PayActivity", 1302);
  check(engine.match(TAOBAO, "com.taobao.OtherActivity", 1303).pageType == 551, "Taobao's 501 prefix variant routes independently of 351");
  engine.reset();
  MatchResult directCashier = engine.match(TAOBAO, MSP_CASHIER, 1304);
  check(directCashier.pageType == 301 && directCashier.paySource == 1 && !directCashier.skip
      && PageMatchEngine.isConsumablePage(directCashier.pageType), "An initial Taobao cashier event starts a scan");
  check(engine.match(TAOBAO, "com.taobao.OrderDetail", 1305).pageType == 351, "Direct cashier entry establishes the Taobao order context");
  engine.reset();
  check(engine.match("com.tmall.wireless", MSP_CASHIER, 1306).pageType == 401, "Tmall enters its own cashier");
  check(engine.match("com.tmall.wireless", "com.tmall.wireless.OrderActivity", 1307).pageType == 451, "Tmall order page follows its cashier");

  engine.reset();
  MatchResult chat = engine.match(WECHAT, "com.tencent.mm.ui.chatting.ChattingUI", 1400);
  check(chat.pageType == 207 && chat.paySource == 2 && !PageMatchEngine.isConsumablePage(chat.pageType), "WeChat chat sets context without starting a scan");
  check(engine.match(WECHAT, "r.a", 1401).skip && engine.currentPageType() == 207, "WeChat's short obfuscated dialog preserves context");
  MatchResult firstHop = engine.match(WECHAT, ORDER_HANDLER, 1500);
  check(firstHop.skip && firstHop.pageType == 202 && WECHAT.equals(firstHop.pkg) && ORDER_HANDLER.equals(firstHop.className), "OrderHandlerUI suppresses the first hop");
  check(engine.currentPageType() == 202, "Subsequent content changes can use the debounced Activity route");
  MatchResult nextHop = engine.match(WECHAT, ORDER_HANDLER, 1700);
  check(!nextHop.skip && nextHop.pageType == 202 && nextHop.paySource == 0, "The next event passes and WeChat resets the source");
  check(!engine.match(WECHAT, ORDER_HANDLER, 1701).skip, "Repeated events leave the first-hop counter exhausted");
  check(engine.match(WECHAT, "com.tencent.mm.plugin.appbrand.ui.AppBrandPluginUI4", 1710).paySource == 2, "A source-only mini program route sets the WeChat context");
  MatchResult red = engine.match(WECHAT, "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyBeforeDetailUI", 1750);
  check(red.pageType == 253 && red.immediate && red.paySource == 0, "The red packet detail is immediate and resets the WeChat source");
  check(engine.match(WECHAT, ORDER_HANDLER, 1800).skip && !engine.match(WECHAT, ORDER_HANDLER, 2001).skip, "OrderHandlerUI re-arms after another page and releases after 200 ms");

  engine.reset();
  String newPage = "com.xunmeng.pinduoduo.activity.NewPageActivity";
  MatchResult direct = engine.match(PDD, newPage, 2100);
  check(direct.skip && direct.pageType == -1 && engine.currentPageType() == 0, "Opening PDD NewPageActivity directly cannot trigger a refund");
  check(engine.match(PDD, "com.xunmeng.pinduoduo.app_pay.core.PayActivity", 2200).pageType == 1301, "PDD cashier establishes the refund context");
  check(engine.match(PDD, "android.widget.FrameLayout", 2201).skip && engine.currentPageType() == 1301, "A skipped widget preserves the PDD cashier context");
  MatchResult refund = engine.match(PDD, newPage, 2202);
  check(refund.pageType == 1302 && !refund.skip && !refund.immediate, "NewPageActivity after a PDD cashier opens the refund parser");
  check(engine.match(PDD, newPage, 2203).pageType == 1302, "The PDD refund remains current through repeat events");
  check(engine.match(PDD, "com.xunmeng.pinduoduo.home.HomeActivity", 2300).pageType == 0
      && engine.match(PDD, newPage, 2301).skip, "PDD navigation discards the cashier context");
  check(PageMatchEngine.isConsumablePage(1302) && !PageMatchEngine.isConsumablePage(-1)
      && !PageMatchEngine.isConsumablePage(0), "The consumable-page predicate excludes empty and skipped results");
  check(PageMatchEngine.empty().supportedPackages().isEmpty() && PageMatchEngine.empty().match(WECHAT, ORDER_HANDLER, 0).pageType == 0, "An empty engine has no routes");
  System.out.println(checks + " page matching checks passed");
 }

 private static void priorityAndDebounce() {
  PageMatchEngine engine = PageMatchEngine.fromJson("{\"demo\":{"
      + "\"equals\":{\"DemoExact\":{\"pageType\":11},\"Hop\":{\"pageType\":14,\"skipCount\":2,\"diffTime\":200}},"
      + "\"startsWith\":[{\"content\":\"Demo\",\"pageType\":12},{\"content\":\"DemoPrefix\",\"pageType\":16}],"
      + "\"pattern\":[{\"content\":\"Demo.*\",\"pageType\":13},{\"content\":\"Escaped\\\\.[A-Z]+\",\"pageType\":15}]}}"
  );
  check(engine.match("demo", "DemoExact", 1).pageType == 11, "Exact precedes prefix and pattern");
  check(engine.match("demo", "DemoPrefix", 2).pageType == 12, "The first eligible prefix wins before patterns");
  check(engine.match("demo", "Escaped.ACTIVITY", 3).pageType == 15, "Pattern rules parse JSON escapes and match the whole class");
  check(engine.match("demo", "EscapedXACTIVITY", 4).pageType == 0, "An escaped dot matches a literal dot");
  check(engine.match("demo", "Hop", 10).skip && engine.match("demo", "Hop", 210).skip
      && !engine.match("demo", "Hop", 211).skip, "The debounce interval includes exactly 200 ms");
  engine.reset();
  check(engine.match("demo", "Hop", 500).skip && !engine.match("demo", "Hop", 701).skip, "Expiration releases a hop even with skips remaining");
 }

 private static void alipaySkip(PageMatchEngine engine) {
  String[] authenticationClasses = {
      "com.alipay.mobile.verifyidentity.ui.helper.DialogActivity",
      "com.alipay.mobile.verifyidentity.module.fingerprint.FingerprintCheckActivity",
      "com.alipay.mobile.verifyidentity.module.password.pay.ui.PayPwdDialogActivity",
      "com.alipay.mobile.verifyidentity.ui.VIPayProgressDialog",
      "com.alipay.android.phone.seauthenticator.iotauth.view.FpAuthDialog",
      "com.alipay.android.phone.seauthenticator.iotauth.fingerprint.FpAuthDialog",
      "com.alipay.android.phone.seauthenticator.iotauth.fingerprint.FpFullViewCompatDialog",
      "com.alipay.android.phone.seauthenticator.iotauth.face.FaceAuthDialog",
      "com.alipay.android.phone.seauthenticator.iotauth.face.FaceAuthActivity",
      "com.alipay.mobile.verifyidentity.ui.helper.APGenericProgressDialog",
      "com.alipay.android.msp.ui.widget.MiniProgressDialog",
      "com.alipay.zoloz.toyger.workspace.GarfieldActivity",
      "com.alipay.zoloz.toyger.widget.GenenalDialog",
      "com.alipay.zoloz.toyger.widget.b"
  };
  for (int i = 0; i < authenticationClasses.length; i++) {
   MatchResult skip = engine.match(ALIPAY, authenticationClasses[i], 1100 + i);
   check(skip.skip && skip.pageType == -1 && !skip.immediate && skip.paySource == 1 && engine.currentPageType() == 501,
       "Alipay skip preserves context for " + authenticationClasses[i]);
  }
 }

 private static void check(boolean condition, String message) {
  checks++;
  if (!condition) throw new AssertionError(message);
 }
}
