import cn.plainledger.PaymentParser;
import cn.plainledger.PaymentParser.ParsedBill;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;

public class PaymentParserTest {
 private static final String WECHAT = "com.tencent.mm", ALIPAY = "com.eg.android.AlipayGphone";
 private static final String UNIONPAY = "com.unionpay", PDD = "com.xunmeng.pinduoduo";
 private static final String EXPENSE = PaymentParser.EXPENSE, INCOME = PaymentParser.INCOME, TRANSFER = PaymentParser.TRANSFER;
 private static int checks;

 static void check(String page,long expected){if(PaymentParser.parse(page)!=expected)throw new AssertionError(page);}
 public static void main(String[] args){
  check("支付成功\n￥12.34",1234);check("付款成功\n实付 9.90元",990);check("支付成功\n￥12.34\n支付金额12.34",1234);
  check("确认付款\n￥12.34",0);check("支付失败\n￥12.34",0);check("退款成功\n支付成功\n￥12.34",0);check("转账\n支付成功\n￥12.34",0);
  check("支付成功\n￥12.34\n￥15.00",0);check("收款成功\n￥12.34",0);check("支付成功\n￥0.00",0);check("支付成功\n￥12.345",0);
  check("支付成功\n实付金额：12.34\n原价￥15.00\n红包￥2.66",1234);
  check("支付成功\n12.34\n申请退款",1234);
  check("交易成功\n实际支付\n￥１２．３４",1234);
  check("支付成功\n实付款\n12.34元\n优惠1.00元",1234);
  check("支付成功\n退款金额￥12.34",0);
  check("支付成功\n实付12.34\n付款金额10.00",0);
  check("支付成功\n￥12.34\n优惠￥1.00",1234);
  check("支付成功\n12345678",0);
  if(!PaymentParser.inspect("支付成功").status.contains("未找到"))throw new AssertionError("Missing diagnostic");
  // Synthetic examples reproduce the four layouts without real merchants, card numbers or order IDs.
  check("支付成功\n¥50.00\n示例餐厅 ¥50.00\n付款方式\n测试账户\n通勤券0.6元\n红包3元\n优惠1元\n外卖券8元",5000);
  check("支付成功\n示例面馆\n¥19.90\n返回商家",1990);
  check("支付成功 ¥21.30\n付款方式\n测试账户\n本单使用信用卡支付成功\n奖励27.24元\n商品¥3.33 原价¥5.90",2130);
  check("示例面馆\n-19.90\n当前状态\n支付成功\n支付时间\n2026年1月1日 12:00:00\n商品 示例餐品\n支付方式 测试账户\n交易单号 DEMO-ORDER",1990);
  check("支付成功 ¥21.30\n支付成功 ¥22.30",0);
  check("-19.90\n支付成功",0);
  check("示例商户\n-19.90\n当前状态 支付失败\n支付时间\n交易单号 DEMO",0);
  check("支付成功\n¥50.00\n¥60.00\n付款方式\n测试账户\n优惠3元",0);
  if(PaymentParser.inspectOcr("支付成功\n*19.90\n返回商家").amount!=1990)throw new AssertionError("OCR currency correction");
  if(PaymentParser.inspectOcr("聊天\n支付成功 19.90元\n按住说话").amount!=0)throw new AssertionError("Chat rejected");
  if(PaymentParser.inspectOcr("¥19.90\n付款方式").amount!=0)throw new AssertionError("Incomplete payment rejected");
  if(PaymentParser.parseNotification("微信支付\n向示例商家付款19.90元")!=1990)throw new AssertionError("Notification expense");
  if(PaymentParser.parseNotification("你有一笔 12.34元 的支出")!=1234)throw new AssertionError("Notification expense amount");
  if(PaymentParser.parseNotification("收款成功 12.34元")!=0)throw new AssertionError("Income excluded");
  if(PaymentParser.parseNotification("退款成功 12.34元")!=0)throw new AssertionError("Refund excluded");
  if(PaymentParser.parseNotification("消费12.34元，余额50.00元")!=0)throw new AssertionError("Ambiguous notification");
  if(PaymentParser.inspectOcr("支付戌功\n¥12.34\n付款方式 测试账户").amount!=1234)throw new AssertionError("OCR success glyph correction");
  check("支付成功\n¥19.90\n随机立减 ¥0.10\n红包2.00元\n付款方式\n测试账户",1990);
  check("支付成功\n¥19.90\n原价¥25.00\n奖励¥1.00\n完成",1990);
  check("支付成功\n¥19.90\n优惠\n1.00\n付款方式",1990);
  check("支付成功\n¥19.90\n¥25.00\n优惠¥5.10",0);
  check("支付成功\n优惠¥1.00\n付款方式",0);
  check("支付成功\n¥19.90\n实付金额18.90\n优惠¥1.00",1890);
  check("支付失败\n¥19.90\n优惠¥1.00\n完成",0);
  if(PaymentParser.inspectOcr("支付成功\n¥19.90\n完成").amount!=1990)throw new AssertionError("Completion button receipt");
  if(PaymentParser.inspectOcr("支付失败\n¥19.90\n完成").amount!=0)throw new AssertionError("Completion is not proof of payment");
  if(PaymentParser.inspectOcr("朋友：支付成功¥19.90\n完成\n按住说话").amount!=0)throw new AssertionError("Completion does not allow chat");
  check("支付成功\n优惠¥1.00，实付金额19.90\n商品金额¥20.90\n付款方式\n测试账户",1990);
  check("支付成功\n19.90\n付款方式\n测试账户\n商品¥3.33",1990);
  check("支付成功\n¥19.90\n优惠 -¥1.00\n付款方式",1990);
  check("示例商户\n-19.90\n当前状态 支付成功\n优惠\n-1.00\n支付时间\n交易单号 DEMO",1990);
  if(PaymentParser.inspectOcr("支付成功\n优惠¥1.00，实付金额19.90\n商品金额¥20.90\n付款方式\n测试账户").amount!=1990)throw new AssertionError("Auxiliary row must not erase paid label");
  if(PaymentParser.inspectOcr("支付成功\n19.90\n付款方式\n测试账户\n商品¥3.33").amount!=1990)throw new AssertionError("Receipt amount must outrank later product price");
  System.out.println("53 payment recognition checks passed");
  notificationPromotions();
  wechat();
  alipay();
  otherApps();
  receiptWindows();
  timestamps();
  labelPrivacy();
  genericAndAmounts();
  System.out.println(checks + " scenario payment recognition checks passed");
 }

 private static void notificationPromotions() {
  require(PaymentParser.parseNotification("消费满12.34元可享折扣") == 0, "A spending threshold leaves the notification amount unset");
  for (String promotion : new String[]{"满 20", "可享折扣", "领券", "优惠券", "免邮", "包邮", "补贴", "最高可领", "低至", "立减1元起"}) {
   require(PaymentParser.parseNotification("消费12.34元，" + promotion) == 0, "Reject a promotional notification containing " + promotion);
  }
  require(PaymentParser.parseNotification("支付成功后可享优惠券¥12.34") == 0, "A conditional success phrase leaves the amount unset");
  require(PaymentParser.parseNotification("向示例商家付款19.90元即可领券") == 0, "A future payment instruction leaves the amount unset");
  require(PaymentParser.parseNotification("已支付¥19.90，满100元可享免邮") == 1990, "An explicit paid amount survives an unrelated threshold");
  require(PaymentParser.parseNotification("已支付¥1,234.56, 优惠券¥5.00") == 123456, "A half-width comma can delimit a completed payment clause");
  require(PaymentParser.parseNotification("向示例商家付款完成19.90元，优惠券¥5.00") == 1990, "A completed payment clause supplies its own amount");
  require(PaymentParser.parseNotification("向示例商家付款19.90元，领券立减5元起") == 1990, "A merchant payment statement supplies its own amount");
 }

 private static void wechat() {
  ParsedBill item = bill(201, WECHAT, 1550, EXPENSE, "零钱明细", "原价,25元", "商品A,支出15.50元",
      "交易时间", "2026年1月2日3点4分5秒", "支付方式", "零钱");
  require(item.merchant.equals("商品A") && item.payMethod.equals("零钱") && item.source.equals("微信")
      && item.confidenceHigh && !item.status.isEmpty(), "WeChat detail extracts fields from their anchors");
  bill(201, WECHAT, 123456, INCOME, "退款-示例订单,收入1,234.56元");
  bill(201, WECHAT, 990, EXPENSE, "示例商店,-9.90元");
  bill(201, WECHAT, 990, INCOME, "示例商店,+9.90元");
  bill(201, WECHAT, 990, INCOME, "退款-示例订单,9.90元");
  bill(201, WECHAT, 990, EXPENSE, "账单详情", "示例商店,9.90元");
  bill(201, WECHAT, 990, EXPENSE, "示例商店", "-9.90", "当前状态", "支付成功", "支付时间", "2026-01-02 03:04");
  for (String context : new String[]{"账单详情", "零钱明细", "当前状态", "交易单号", "支付时间"}) {
   bill(201, WECHAT, 990, EXPENSE, "¥9.90", context);
  }
  noBill(201, WECHAT, "示例商品,9.90元");
  noBill(201, WECHAT, "¥9.90");
  for (String button : new String[]{"加入购物车", "立即购买", "立即抢购", "去结算", "加入清单"}) {
   noBill(201, WECHAT, "账单详情", "示例商品,支出9.90元", "¥9.90", "操作：" + button);
  }
  bill(202, WECHAT, 2800, EXPENSE, "已支付¥28.00", "原价￥50.00", "优惠￥22.00");
  bill(202, WECHAT, 2800, EXPENSE, "¥28.00");
  ParsedBill transfer = bill(203, WECHAT, 1200, TRANSFER, "微信转账", "转账金额", "¥12.00", "已收款", "交易对方", "示例账户");
  require(transfer.merchant.equals("示例账户"), "Transfer details use the adjacent counterpart field");
  noBill(203, WECHAT, "转账金额", "¥12.00", "已收款，待入账");
  noBill(203, WECHAT, "已收款 , 待入账", "-12.00");
  bill(204, WECHAT, 1230, INCOME, "收款", "¥12.30", "付款人", "示例用户");
  bill(205, WECHAT, 880, INCOME, "收款记录", "收款金额：8.80元");
  bill(205, WECHAT, 880, INCOME, "收款记录", "¥8.80");
  bill(205, WECHAT, 880, INCOME, "收款记录", "账单详情", "示例商店,8.80元");
  bill(205, WECHAT, 880, EXPENSE, "收款记录", "账单详情", "示例商店,-8.80元");
  bill(205, WECHAT, 880, INCOME, "今日已收9:08收款8.80");
  bill(205, WECHAT, 930, EXPENSE, "账单详情", "¥9.30");
  bill(205, WECHAT, 930, EXPENSE, "付款成功", "¥9.30");
  bill(205, WECHAT, 930, EXPENSE, "收款记录", "支付方式：零钱", "¥9.30");
  bill(205, WECHAT, 930, EXPENSE, "收款记录", "扣款金额¥9.30");
  bill(205, WECHAT, 880, INCOME, "账单详情", "收款成功", "付款方式：零钱", "¥8.80");
  bill(205, WECHAT, 930, INCOME, "账单详情", "退款成功", "付款方式：零钱", "¥9.30");
  bill(205, WECHAT, 777, TRANSFER, "账单详情", "微信转账", "支付成功", "¥7.77");
  ParsedBill group = bill(206, WECHAT, 2300, EXPENSE, "示例用户发起的群收款", "已支付¥23.00");
  require(group.merchant.equals("示例用户"), "Group collection keeps the organizer name");
  bill(206, WECHAT, 123456, INCOME, "已收到￥1,234.56");
  ParsedBill wallet = bill(251, WECHAT, 4510, INCOME, "转入零钱通-来自微信零钱收入¥45.10", "转入方式", "零钱");
  require(wallet.payMethod.equals("零钱") && wallet.merchant.equals("微信零钱"), "Wallet movement retains the counterparty and method");
  bill(252, WECHAT, 8990, EXPENSE, "零钱通转出-到示例银行支出¥89.90");
  bill(252, WECHAT, 5000, TRANSFER, "提现成功", "¥50.00", "提现到银行卡");
  bill(253, WECHAT, 800, EXPENSE, "红包金额8元，等待对方领取");
  bill(253, WECHAT, 750, EXPENSE, "微信红包支出¥7.50");
  ParsedBill packet = bill(253, WECHAT, 9818, INCOME, "示例用户的红包", "1个红包共98.18元", "发送给朋友");
  require(packet.merchant.equals("示例用户"), "Received red packets keep the sender");
  noBill(253, WECHAT, "示例用户的红包", "2个红包共98.18元", "发送给朋友");
  noBill(253, WECHAT, "2个红包共98.18元", "¥98.18");
  noBill(253, WECHAT, "¥98.18", "领取记录", "已存入零钱");
  for (String claim : new String[]{"你领取了", "已领取", "领取了"}) {
   bill(253, WECHAT, 618, INCOME, "2个红包共98.18元", claim + " ¥6.18");
  }
  bill(253, WECHAT, 618, INCOME, "1个红包共98.18元", "¥6.18", "已存入零钱，可直接消费");
  bill(253, WECHAT, 618, INCOME, "2个红包共98.18元", "¥6.18", "已存入零钱");
  bill(253, WECHAT, 618, INCOME, "你领取了6.18元", "¥9.00", "已存入零钱");
  bill(253, WECHAT, 800, EXPENSE, "你领取了6.18元", "红包金额8元，等待对方领取");
 }

 private static void alipay() {
  ParsedBill simple = bill(101, ALIPAY, 2800, EXPENSE, "账单详情", "示例小店", "28.00元");
  require(simple.merchant.equals("示例小店"), "A three-row Alipay bill keeps its merchant");
  ParsedBill detail = bill(101, ALIPAY, 123456, TRANSFER, "返回", "账单详情", "共2件", "-1,234.56元", "对方账户", "转账到示例账户",
      "付款方式：余额宝", "交易时间", "2026-01-02 03:04:05", "查看原账单", "支出9.99元", "支付失败");
  require(detail.merchant.equals("示例账户") && detail.payMethod.equals("余额宝"), "Full Alipay details strip the transfer prefix and stop at the original bill link");
  bill(101, ALIPAY, 630, INCOME, "账单详情", "收入6.30元", "收款方全称", "示例商户");
  noBill(101, ALIPAY, "返回", "更多", "示例", "交易", "账单详情", "支出18.80元");
  noBill(101, ALIPAY, "支出18.80元");
  bill(102, ALIPAY, 1990, EXPENSE, "支付成功", "¥19.90", "原价¥22.00", "商家优惠¥2.10", "¥3.33");
  bill(102, ALIPAY, 1990, EXPENSE, "支付成功", "原价", "¥30.00", "红包立减¥10.10，实付金额19.90", "商品金额¥30.00");
  bill(102, ALIPAY, 2800, EXPENSE, "支付成功", "28");
  bill(102, ALIPAY, 5000, TRANSFER, "成功转入", "¥50.00", "付款方式", "余额宝");
  bill(102, ALIPAY, 123456, TRANSFER, "成功转入余额宝 1,234.56元");
  noBill(102, ALIPAY, "支付成功", "¥0.00", "¥45.00");
  noBill(102, ALIPAY, "支付成功", "原价¥25.00", "红包¥5.10", "奖励¥1.00");
  ParsedBill withdrawal = bill(103, ALIPAY, 50000, TRANSFER, "提现详情", "提现金额", "500.00元", "服务费：¥0.50");
  require(withdrawal.serviceFeeCents == 50, "The withdrawal parses principal and service fee independently");
  ParsedBill noFee = bill(103, ALIPAY, 30000, TRANSFER, "提现金额300.00元", "服务费", "¥0.00");
  require(noFee.serviceFeeCents == 0, "A zero service fee is a valid withdrawal field");
  bill(103, ALIPAY, 3500, EXPENSE, "账单详情", "支出35元");
  noBill(103, ALIPAY, "提现详情", "提现金额", "500.00元");
  ParsedBill qr = bill(104, ALIPAY, 891, INCOME, "总计", "¥765.00", "今日已收9:08收款8.91", "商家", "示例小店");
  require(qr.occurredAtMs > 0, "Payee QR entries retain their clock time");
  bill(104, ALIPAY, 755, INCOME, "总计", "¥765.00", "¥7.55");
  noBill(104, ALIPAY, "总计：¥765.00", "总计", "¥400.00");
  for (String pending : new String[]{"设置收款金额", "待收款", "等待付款", "等待对方付款"}) {
   noBill(104, ALIPAY, "今日已收9:08收款8.91", "提示：" + pending);
   noBill(204, WECHAT, "收款金额", "¥7.55", pending);
  }
  noBill(104, ALIPAY, "设置收款金额", "¥7.55");
  noBill(205, WECHAT, "收款记录", "¥7.55", "等待对方付款");
  bill(105, ALIPAY, 1003, INCOME, "收款记录", "收款金额", "¥10.03");
  bill(106, ALIPAY, 680, EXPENSE, "支付成功¥6.80", "奖励¥1.00");
 }

 private static void otherApps() {
  bill(501, UNIONPAY, 990, EXPENSE, "支付成功¥9.90", "付款方式", "银联信用卡");
  bill(502, UNIONPAY, 150, EXPENSE, "交易金额", "¥1.50");
  bill(503, UNIONPAY, 990, EXPENSE, "交易金额¥13.00", "消费金额¥9.90");
  bill(504, UNIONPAY, 990, EXPENSE, "交易金额¥13.00", "扣款金额¥9.90");
  bill(501, UNIONPAY, 990, TRANSFER, "转账金额¥9.90");
  bill(502, UNIONPAY, 990, TRANSFER, "还款金额¥9.90");
  bill(503, UNIONPAY, 990, EXPENSE, "支付成功¥9.90");
  bill(504, UNIONPAY, 990, EXPENSE, "付款成功", "¥9.90");
  bill(504, UNIONPAY, 990, TRANSFER, "交易成功", "¥9.90", "交易类型：还款");
  bill(503, UNIONPAY, 990, INCOME, "交易类型：收入", "交易成功¥9.90");
  ParsedBill unionTransfer = bill(503, UNIONPAY, 9001, TRANSFER, "交易类型：转账", "转账金额 ¥90.01", "付款人", "示例用户", "付款卡", "示例卡");
  require(unionTransfer.merchant.equals("示例用户") && unionTransfer.payMethod.equals("示例卡"), "UnionPay transfer metadata is anchored");
  bill(504, UNIONPAY, 1040, TRANSFER, "还款：示例银行 ¥10.40");
  bill(504, UNIONPAY, 1500, INCOME, "收到转账：来自示例用户 ¥15.00");
  ParsedBill signedTransfer = bill(504, UNIONPAY, 1500, TRANSFER, "转账：转给示例用户 -¥15.00");
  require(signedTransfer.merchant.equals("示例用户"), "A signed transfer amount stays out of the merchant field");
  bill(901, "com.sankuai.meituan", 2399, EXPENSE, "订单详情", "示例餐厅", "商品金额¥35.99", "实付金额¥23.99", "优惠¥12.00");
  noBill(901, "com.sankuai.meituan", "订单详情", "退款申请中，请等待", "¥39.90");
  bill(1001, "com.sankuai.meituan.takeoutnew", 1699, EXPENSE, "订单详情", "实付 ¥16.99");
  bill(902, "com.sankuai.meituan", 2034, EXPENSE, "支付成功¥20.34", "美团支付已优惠¥3.00");
  bill(1002, "com.sankuai.meituan.takeoutnew", 3434, EXPENSE, "交易成功¥34.34");
  bill(1101, "com.jingdong.app.mall", 7500, INCOME, "共1笔订单", "已全额退款", "退款金额", "¥75.00");
  ParsedBill jd = bill(1102, "com.jingdong.app.mall", 1040, EXPENSE, "查看订单", "¥10.40", "白条付款");
  require(jd.payMethod.equals("白条付款"), "JD checkout recognizes the payment channel");
  bill(1201, "com.jd.jrapp", 2600, INCOME, "年中账单", "已退款", "¥26.00");
  bill(1201, "com.jd.jrapp", 2630, INCOME, "共1笔订单", "退款金额¥26.30");
  bill(1202, "com.jd.jrapp", 2050, EXPENSE, "支付成功", "¥20.50", "小金库付款");
  bill(1301, PDD, 123456, EXPENSE, "已使用余额支付-￥1,234.56元", "立减¥5.00");
  noBill(1301, PDD, "请确认是否已使用余额支付12元");
  bill(1302, PDD, 3990, INCOME, "退款详情", "退款金额：39.90元", "订单时间", "2026-01-0203:04:05");
  ParsedBill douyin = bill(601, "com.ss.android.ugc.aweme", 1220, EXPENSE, "抖音支付(示例银行卡)付款¥12.20");
  require(douyin.payMethod.equals("示例银行卡"), "Douyin's payment line carries the channel in parentheses");
  bill(701, "com.ss.android.ugc.aweme.lite", 300, EXPENSE, "本单抖音月付付款¥3.00");
  bill(801, "com.ss.android.ugc.live", 1200, EXPENSE, "抖音支付（零钱）付款￥12.00");
  noBill(301, "com.taobao.taobao", "订单详情", "退款中", "退款金额", "¥39.90");
  for (int page : new int[]{301, 351, 401, 451, 551}) {
   String pkg = page == 401 || page == 451 ? "com.tmall.wireless" : "com.taobao.taobao";
   bill(page, pkg, 4990, EXPENSE, "订单详情", "原价¥59.90", "实付金额49.90元", "立减¥10.00");
  }
 }

 private static void receiptWindows() {
  bill(102, ALIPAY, 2800, EXPENSE, "支付成功 ¥50.00", "实付金额 ¥28.00");
  bill(202, WECHAT, 2800, EXPENSE, "支付成功 ¥50.00", "实付款", "¥28.00");
  bill(102, ALIPAY, 2800, EXPENSE, "支付成功", "¥0.00", "原价¥50.00", "实付金额¥28.00");
  bill(102, ALIPAY, 5000, EXPENSE, "支付成功 ¥50.00", "付款成功", "实付金额¥28.00");
  bill(102, ALIPAY, 1000, EXPENSE, "支付成功", "¥10.00", "10元");
  noBill(102, ALIPAY, "支付成功", "¥10.00", "¥20.00");
  noBill(202, WECHAT, "支付成功", "¥10.00", "¥20.00");
  noBill(501, UNIONPAY, "支付成功", "¥10.00", "¥0.00");
  noBill(901, "com.sankuai.meituan", "订单详情", "支付成功", "¥0.00", "¥10.00");
  noBill(252, WECHAT, "提现成功", "¥0.00", "¥10.00");
  for (String boundary : new String[]{"付款方式：零钱", "支付方式", "完成", "返回商家", "回首页", "原价¥25.00", "商品金额"}) {
   bill(102, ALIPAY, 1000, EXPENSE, "支付成功", "¥10.00", boundary, "¥20.00");
   noBill(202, WECHAT, "支付成功", boundary, "¥20.00");
  }
 }

 private static void timestamps() {
  ZoneId zone = ZoneId.systemDefault();
  long withSeconds = LocalDateTime.of(2026, 1, 2, 3, 4, 5).atZone(zone).toInstant().toEpochMilli();
  long withoutSeconds = LocalDateTime.of(2026, 1, 2, 3, 4).atZone(zone).toInstant().toEpochMilli();
  long dec6 = LocalDateTime.of(2026, 12, 6, 9, 8).atZone(zone).toInstant().toEpochMilli();
  for (String date : new String[]{"2026-01-02 03:04:05", "2026-01-0203:04:05", "2026年1月2日3:04:05", "2026年1月2日3点4分5秒"}) {
   require(PaymentParser.parse(202, WECHAT, Arrays.asList("已支付¥2.00", "交易时间", date)).occurredAtMs == withSeconds, "Timestamp in milliseconds for " + date);
  }
  require(PaymentParser.parse(202, WECHAT, Arrays.asList("已支付¥2.00", "支付时间：2026-01-02 03:04")).occurredAtMs == withoutSeconds, "Minute precision timestamp");
  require(PaymentParser.parse(202, WECHAT, Arrays.asList("已支付¥2.00", "支付时间", "2026年12月6日9点8分")).occurredAtMs == dec6, "Chinese minute precision timestamp");
  ParsedBill withdrawal = bill(103, ALIPAY, 5000, TRANSFER, "提现金额¥50.00", "服务费¥0.00",
      "交易时间", "2026-01-02 03:04:05", "转账时间", "2026-01-02 03:04", "提现时间", "2026年12月6日9点8分");
  require(withdrawal.occurredAtMs == dec6, "Withdrawal time takes precedence over transfer and transaction times");
  ParsedBill transfer = bill(203, WECHAT, 5000, TRANSFER, "转账金额¥50.00", "交易时间", "2026-01-02 03:04:05",
      "到账时间", "2026-01-02 03:04", "转账时间", "2026年12月6日9点8分");
  require(transfer.occurredAtMs == dec6, "Transfer time takes precedence over arrival and transaction times");
  ParsedBill arrival = bill(203, WECHAT, 5000, TRANSFER, "转账金额¥50.00", "交易时间", "2026-01-02 03:04:05",
      "到账时间", "2026-01-02 03:04");
  require(arrival.occurredAtMs == withoutSeconds, "Arrival time takes precedence over transaction time for transfers");
  require(PaymentParser.parse(202, WECHAT, Arrays.asList("已支付¥2.00", "下单时间", "2026-02-31 03:04")).occurredAtMs == 0, "An invalid calendar date stays unset");
  require(PaymentParser.parse(202, WECHAT, Arrays.asList("已支付¥2.00", "交易时间", "1767313450")).occurredAtMs == 1767313450000L, "Labeled Unix seconds convert to milliseconds");
  for (int days = 0; days <= 1; days++) {
   LocalDate before = LocalDate.now(zone).minusDays(days);
   ParsedBill relative = PaymentParser.parse(202, WECHAT, Arrays.asList("已支付¥2.00", (days == 0 ? "今天" : "昨天") + " 14:08"));
   LocalDate after = LocalDate.now(zone).minusDays(days);
   require(relative.occurredAtMs == before.atTime(14, 8).atZone(zone).toInstant().toEpochMilli()
       || relative.occurredAtMs == after.atTime(14, 8).atZone(zone).toInstant().toEpochMilli(), "Local relative date converts to a timestamp");
  }
 }

 private static void labelPrivacy() {
  String longLabel = String.join("", Collections.nCopies(37, "店"));
  for (String label : new String[]{null, "", " \u3000 ", longLabel, "示例店：甲 方式:零钱", "示例店\t示例账户", "示例店|示例账户",
      "test@example.invalid", "(test@example.invalid)", "1111222233334444", "1111 2222 3333 4444",
      "6222-0212-3456-7890", "（****7890）", "（１３８ ００１３ ８０００）"}) {
   require(PaymentParser.sanitizeLabel(label).isEmpty(), "Reject a field containing " + label);
  }
  for (String field : new String[]{"收货人", "收货地址", "配送地址", "联系电话", "手机号", "身份证", "订单编号", "交易单号"}) {
   require(PaymentParser.sanitizeLabel("示例店 " + field + " 示例").isEmpty(), "Reject mixed field " + field);
  }
  String[][] labels = {{" 示例商家 ", "示例商家"}, {"付款卡：零钱", "付款卡：零钱"},
      {"示例商家 test@example.invalid", "示例商家 ***"}, {"示例商家(test@example.invalid)", "示例商家(***)"},
      {"招商银行 1111 2222 3333 4444", "招商银行 ****4444"}, {"招商银行 6222-0212-3456-7890", "招商银行 ****7890"},
      {"银行卡(6222021234567890)", "银行卡(****7890)"}};
  for (String[] label : labels) {
   require(PaymentParser.sanitizeLabel(label[0]).equals(label[1]), "Preserve the identifiable part of " + label[0]);
  }
  ParsedBill account = bill(203, WECHAT, 1200, TRANSFER, "转账金额", "¥12.00", "已收款", "收款账号", "示例账户",
      "付款卡", "银行卡(6222021234567890)");
  require(account.merchant.isEmpty() && account.payMethod.equals("银行卡(****7890)"), "The draft uses safe merchant and payment fields");
  ParsedBill mixed = bill(202, WECHAT, 1200, EXPENSE, "已支付¥12.00", "商户名称", "示例店 联系电话13800138000",
      "支付方式：6222-0212-3456-7890");
  require(mixed.merchant.isEmpty() && mixed.payMethod.isEmpty(), "Mixed merchant fields and standalone account numbers stay out of drafts");
 }

 private static void genericAndAmounts() {
  require(PaymentParser.parse(202, WECHAT, null) == null && PaymentParser.parse(202, WECHAT, Collections.emptyList()) == null, "Empty scenario input short-circuits");
  for (String heading : new String[]{"支付成功", "付款成功", "交易成功"}) {
   ParsedBill generic = bill(9999, WECHAT, 2321, EXPENSE, heading, "返回", "商户", "示例", "金额", "¥23.21", "活动推荐¥5.00");
   require(!generic.confidenceHigh, "The generic window identifies a lower confidence fallback");
  }
  noBill(9999, WECHAT, "支付成功", "第1行", "第2行", "第3行", "第4行", "第5行", "¥23.21");
  noBill(9999, WECHAT, "优惠后的实付金额23.21元");
  noBill(207, WECHAT, "支付成功", "¥2.00");
  noBill(202, WECHAT, "确认付款", "¥23.21");
  noBill(202, WECHAT, "付款失败，请重试", "¥28.00");
  noBill(1302, PDD, "退款中", "退款金额", "¥39.90");
  bill(102, ALIPAY, 2800, EXPENSE, "支付成功", "¥50.00", "实付金额¥28.00");
  ParsedBill refundDate = bill(1302, PDD, 3990, INCOME, "退款成功", "退款金额¥39.90", "交易时间", "2026-01-02 03:04:05", "退款时间", "2026-01-03 03:04:05");
  long jan3 = LocalDateTime.of(2026, 1, 3, 3, 4, 5).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
  require(refundDate.occurredAtMs == jan3, "Refund uses refund timestamp over original purchase timestamp");
  require(PaymentParser.parseAmountCents(" -￥1,234.56 元 ") == 123456, "The amount whitelist produces positive cents");
  for (String invalid : new String[]{"", "-", ".", "--1.00", "１２３", "92233720368547758.08"}) {
   require(PaymentParser.parseAmountCents(invalid) == 0, "Invalid isolated amount " + invalid);
  }
  String[][] packages = {{WECHAT, "微信"}, {ALIPAY, "支付宝"}, {UNIONPAY, "云闪付"}, {PDD, "拼多多"},
      {"com.taobao.taobao", "淘宝"}, {"com.tmall.wireless", "天猫"}, {"com.ss.android.ugc.aweme", "抖音"},
      {"com.ss.android.ugc.aweme.lite", "抖音"}, {"com.ss.android.ugc.live", "抖音"}, {"com.sankuai.meituan", "美团"},
      {"com.sankuai.meituan.takeoutnew", "美团"}, {"com.jingdong.app.mall", "京东"}, {"com.jd.jrapp", "京东"}};
  for (String[] source : packages) require(source[1].equals(PaymentParser.sourceForPackage(source[0])), "Clean source for " + source[0]);
 }

 private static ParsedBill bill(int page, String pkg, long cents, String direction, String... rows) {
  ParsedBill result = PaymentParser.parse(page, pkg, Arrays.asList(rows));
  require(result != null && result.amountCents == cents && direction.equals(result.direction),
      "Expected " + cents + " " + direction + " on page " + page + " from " + Arrays.toString(rows));
  return result;
 }

 private static void noBill(int page, String pkg, String... rows) {
  require(PaymentParser.parse(page, pkg, Arrays.asList(rows)) == null, "Unexpected bill on page " + page + " from " + Arrays.toString(rows));
 }

 private static void require(boolean condition, String message) {
  checks++;
  if (!condition) throw new AssertionError(message);
 }
}
