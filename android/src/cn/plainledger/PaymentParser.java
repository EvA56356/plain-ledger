package cn.plainledger;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.regex.*;
/** Local recognition only. Page text is never retained. */
public final class PaymentParser {
 public static final class Result {public final long amount;public final String status;Result(long a,String s){amount=a;status=s;}}
 private static final String NUMBER = "([0-9]{1,9}(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?)";
 private static final String NUM = NUMBER + "(?![0-9.,])";
 private static final Pattern SUCCESS=Pattern.compile("支付成功|付款成功|交易成功");
 private static final Pattern EXCLUDE=Pattern.compile("退款成功|退款中|退款金额|退回金额|转账|收款成功|收钱到账|支付失败|付款失败|等待支付|待支付");
 private static final Pattern PAID=Pattern.compile("(?:实际支付(?:金额)?|实付(?:金额|款)?|支付金额|付款金额)\\s*[:：]?\\s*(?:人民币\\s*)?[¥￥]?\\s*"+NUM);
 private static final Pattern MONEY=Pattern.compile("[¥￥]\\s*"+NUM+"|"+NUM+"\\s*元");
 private static final Pattern HEADING=Pattern.compile("(?:支付成功|付款成功|交易成功)[ \t:：]*[¥￥][ \t]*"+NUM);
 private static final Pattern DEBIT=Pattern.compile("(?m)^\\s*[-−－]\\s*([0-9]{1,9}\\.[0-9]{2})\\s*$");
 private static final Pattern ISOLATED=Pattern.compile("(?m)^\\s*([0-9]{1,9}\\.[0-9]{2})\\s*$");
 private static final Pattern AUXILIARY=Pattern.compile("^\\s*(?:优惠(?:金额)?|已优惠|随机立减|立减|原价|奖励|红包(?:抵扣)?|(?:商家|店铺|平台|通用|满减|支付)?券(?:抵扣)?|抵扣金额)(?:\\s*[:：]?\\s*[-−－]?\\s*[¥￥]?\\s*[-−－]?[0-9].*|\\s*[:：]?\\s*)$");
 private static final Pattern AMOUNT_ROW=Pattern.compile("^\\s*[-−－]?\\s*[¥￥]?\\s*[-−－]?[0-9]{1,9}(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?\\s*元?\\s*$");
 private static final Pattern OCR_SUCCESS_TYPO=Pattern.compile("(支付|付款|交易)戌功");
 private static final Pattern OCR_RECEIPT_LAYOUT=Pattern.compile("付款方式|支付方式|返回商家|回首页|当前状态[\\s\\S]{0,40}支付成功|(?m)^\\s*完成\\s*$");
 private static final Pattern CHAT_OR_SHARE=Pattern.compile("按住说话|切换到按住说话|发送给朋友");
 private static final Pattern OCR_CURRENCY_TYPO=Pattern.compile("(?m)^\\s*\\*\\s*([0-9]{1,9}\\.[0-9]{2})\\s*$");
 private static final Pattern NOTIFICATION_EXPENSE=Pattern.compile("支出|消费|向[^\\n]{1,80}付款");
 private static final Pattern NOTIFICATION_PROMOTION = Pattern.compile("消费满|满\\s*[0-9]|可享|领券|优惠券|免邮|包邮|补贴|最高可领|低至|立减[0-9]+元?起");
 private static final String NOTIFICATION_NUMBER = NUMBER + "(?![0-9.]|,[0-9])";
 private static final Pattern NOTIFICATION_COMPLETED = Pattern.compile(
     "(?:已支付(?:成功|完成)?|向[^\\r\\n，。；]{1,80}?付款(?:完成)?)\\s*[:：，,]?\\s*(?:人民币\\s*)?"
     + "(?:[¥￥]\\s*" + NOTIFICATION_NUMBER + "(?:\\s*元)?+|" + NOTIFICATION_NUMBER + "\\s*元)(?!\\s*(?:起|即可|方可))");
 private static final Pattern INLINE_SPACE=Pattern.compile("[\\t ]+");
 private static final Pattern COMPLETED_STATUS=Pattern.compile("当前状态\\s*支付成功");
 private static final Pattern DIGIT=Pattern.compile("[0-9]");
 private static final Pattern LINE_BREAK=Pattern.compile("\\r?\\n");
 public static long parse(String text){return inspect(text).amount;}
 public static Result inspectOcr(String text){
  if(text==null)return new Result(0,"页面文字不可用");
  // Observed Chinese-font OCR confusion; still require the receipt structure below.
  text=OCR_SUCCESS_TYPO.matcher(text).replaceAll("$1成功");
  if(!OCR_RECEIPT_LAYOUT.matcher(text).find())
   return new Result(0,"未确认支付完成页，不生成账单");
  if(CHAT_OR_SHARE.matcher(text).find())
   return new Result(0,"当前为聊天或分享页面，不生成账单");
  // The bundled Chinese model can read the large yuan glyph as an asterisk.
  // Restrict correction to a standalone amount row on an already-confirmed receipt.
  text=OCR_CURRENCY_TYPO.matcher(text).replaceAll("¥$1\n");
  return inspect(text);
 }
 public static long parseNotification(String text){
  if(text==null||text.length()>10000||EXCLUDE.matcher(text).find())return 0;
  if (NOTIFICATION_PROMOTION.matcher(text).find()) return choose(amounts(NOTIFICATION_COMPLETED, text)).amount;
  long paid=parse(text);if(paid>0)return paid;
  if(!NOTIFICATION_EXPENSE.matcher(text).find())return 0;
  return choose(amounts(MONEY,text)).amount;
 }
 public static Result inspect(String text){
  if(text==null||text.length()>65000)return new Result(0,"页面文字不可用");StringBuilder b=new StringBuilder();
  for(char c:text.toCharArray())b.append(c>='０'&&c<='９'?(char)(c-'０'+'0'):c=='．'?'.':c=='\u00a0'||c=='\u3000'?' ':c);
  text=INLINE_SPACE.matcher(b).replaceAll(" ");
  if(CHAT_OR_SHARE.matcher(text).find())return new Result(0,"当前为聊天或分享页面，不生成账单");
  if(!SUCCESS.matcher(text).find())return new Result(0,"已读取页面，等待支付成功标记");
  if(EXCLUDE.matcher(text).find())return new Result(0,"退款、转账、收款或未完成支付页面不识别");
  String candidates=withoutAuxiliaryAmounts(text);
  Set<Long> amounts=amounts(PAID,candidates);if(!amounts.isEmpty())return choose(amounts);
  // A success heading with its own amount is distinct from reward/product prices below it.
  amounts=amounts(HEADING,candidates);if(!amounts.isEmpty())return choose(amounts);
  // Receipt layout: the payment section ends at the payment-method label.
  int method=candidates.indexOf("付款方式");if(method<0)method=candidates.indexOf("支付方式");
  if(method>=0){String receipt=candidates.substring(0,method);if(SUCCESS.matcher(receipt).find()){amounts=amounts(MONEY,receipt);amounts.addAll(amounts(ISOLATED,receipt));if(!amounts.isEmpty())return choose(amounts);}}
  // A negative standalone amount is an expense only on a completed bill-detail page.
  if(COMPLETED_STATUS.matcher(text).find()&&text.contains("支付时间")&&text.contains("交易单号")){
   amounts=amounts(DEBIT,candidates);if(!amounts.isEmpty())return choose(amounts);
  }
  amounts=amounts(MONEY,candidates);return choose(amounts.isEmpty()?amounts(ISOLATED,candidates):amounts);
 }
 private static String withoutAuxiliaryAmounts(String text){
  StringBuilder kept=new StringBuilder();boolean previousLabel=false;
  for(String row:text.split("\\n",-1)){
   if(previousLabel&&AMOUNT_ROW.matcher(row).matches()){previousLabel=false;continue;}
   previousLabel=false;
   if(AUXILIARY.matcher(row).matches()&&!PAID.matcher(row).find()){previousLabel=!DIGIT.matcher(row).find();continue;}
   kept.append(row).append('\n');
  }
  return kept.toString();
 }
 private static Set<Long> amounts(Pattern p,String text){Set<Long> values=new HashSet<>();Matcher m=p.matcher(text);while(m.find())for(int i=1;i<=m.groupCount();i++)if(m.group(i)!=null)try{long n=new BigDecimal(m.group(i).replace(",","")).movePointRight(2).longValueExact();if(n>0&&n<=99999999999L)values.add(n);}catch(Exception ignored){}return values;}
 private static Result choose(Set<Long> values){return values.size()==1?new Result(values.iterator().next(),"已识别付款金额"):new Result(0,values.isEmpty()?"支付成功，但未找到可确认的金额":"支付成功，但存在多个金额，未自动选择");}

 public static final String EXPENSE = "expense", INCOME = "income", TRANSFER = "transfer";

 public static final class ParsedBill {
  public final long amountCents, occurredAtMs, serviceFeeCents;
  public final String direction, source, merchant, payMethod, status;
  public final boolean confidenceHigh;

  public ParsedBill(long amountCents, String direction, String source, String merchant, String payMethod,
                    long occurredAtMs, boolean confidenceHigh, String status) {
   this(amountCents, direction, source, merchant, payMethod, occurredAtMs, confidenceHigh, status, 0);
  }

  private ParsedBill(long amountCents, String direction, String source, String merchant, String payMethod,
                     long occurredAtMs, boolean confidenceHigh, String status, long serviceFeeCents) {
   this.amountCents = amountCents;
   this.direction = direction;
   this.source = source;
   this.merchant = merchant;
   this.payMethod = payMethod;
   this.occurredAtMs = occurredAtMs;
   this.confidenceHigh = confidenceHigh;
   this.status = status;
   this.serviceFeeCents = serviceFeeCents;
  }
 }

 public static String sourceForPackage(String pkg) {
  if (pkg == null) return "";
  switch (pkg) {
   case "com.tencent.mm": return "微信";
   case "com.eg.android.AlipayGphone": return "支付宝";
   case "com.unionpay": return "云闪付";
   case "com.taobao.taobao": return "淘宝";
   case "com.tmall.wireless": return "天猫";
   case "com.ss.android.ugc.aweme":
   case "com.ss.android.ugc.aweme.lite":
   case "com.ss.android.ugc.live": return "抖音";
   case "com.sankuai.meituan":
   case "com.sankuai.meituan.takeoutnew": return "美团";
   case "com.jingdong.app.mall":
   case "com.jd.jrapp": return "京东";
   case "com.xunmeng.pinduoduo": return "拼多多";
   default: return "";
  }
 }

 private static final String DECIMAL = "[0-9]+(?:,[0-9]{3})*(?:\\.[0-9]{1,2})?\\s*";
 private static final String YUAN_AMOUNT = "[+-]?\\s*(?:[¥￥]\\s*[+-]?\\s*)?" + DECIMAL;
 private static final String VALUE = YUAN_AMOUNT + "元?";
 private static final Pattern AMOUNT_VALUE = Pattern.compile(VALUE);
 private static final Pattern STANDALONE_AMOUNT = Pattern.compile("(?=.*[¥￥.+元-])" + VALUE);
 private static final String[] PAID_LABELS = {"实际支付金额", "实际支付", "实付金额", "实付款", "实付", "支付金额", "付款金额", "已支付"};
 private static final Pattern INLINE_PAID = Pattern.compile("(?:^|[\\s，,；])(?:实际支付(?:金额)?|实付(?:金额|款)?|支付金额|付款金额)\\s*[:：]?\\s*(" + VALUE + ")(?=$|[\\s，；;]|,(?![0-9]))");
 private static final Pattern AUXILIARY_LABEL = Pattern.compile("(?:优惠(?:金额)?|已优惠|原价|立减|红包抵扣|优惠券|商品金额|订单金额|(?:账户)?余额|总计|合计|订单(?:号|编号)|交易单号)\\s*[:：]?");
 private static final String RESULT_WORDS = "支付成功|付款成功|交易成功";
 private static final String HEADING_AMOUNT = ")(?:\\s*[:：]?\\s*(" + VALUE + "))?";
 private static final Pattern RECEIPT_HEADING = Pattern.compile("(" + RESULT_WORDS + HEADING_AMOUNT);
 private static final Pattern RECEIPT_BOUNDARY = Pattern.compile("(?:付款方式|支付方式).*|完成|返回商家|回首页");
 private static final Pattern ALIPAY_HEADING = Pattern.compile("(" + RESULT_WORDS + "|成功转入(?:余额宝)?|转入成功" + HEADING_AMOUNT);
 private static final Pattern WALLET_HEADING = Pattern.compile("(转入成功|成功转入|转出成功|提现成功|充值成功" + HEADING_AMOUNT);
 private static final Pattern INCOMPLETE = Pattern.compile("^(?:(?:当前状态|交易状态|订单状态)\\s*[:：]?\\s*)?(?:支付失败|付款失败|交易失败|等待支付|待支付|待付款|确认付款)(?:[，,。.！!\\s].*)?$");
 private static final Pattern PENDING_REFUND = Pattern.compile("^(?:退款中|退款申请中)(?:[，,。.！!\\s].*)?$");
 private static final Pattern PENDING_PAYEE = Pattern.compile("设置收款金额|待收款|等待付款|等待对方付款");
 private static final Pattern LABEL_PADDING = Pattern.compile("(?U)^\\s+|(?<!\\s)\\s+$");
 private static final Pattern MIXED_LABEL = Pattern.compile("收货人|收货地址|配送地址|联系电话|手机号|身份证|订单编号|交易单号|[:：].*[:：]|[\\t\\r\\n|｜]");
 private static final Pattern EMAIL_ADDR = Pattern.compile("[\\p{L}\\p{N}.!#$%&'*+/=?^_\\x60{}~-]+@[\\p{L}\\p{N}-]+(?:\\.[\\p{L}\\p{N}-]+)+");
 private static final Pattern ACCOUNT_DIGITS = Pattern.compile("[0-9０-９]+");
 private static final Pattern ACCOUNT_RUN = Pattern.compile("(?U)[0-9０-９](?:[\\s\\-－−]*[0-9０-９]){5,}");
 private static final Pattern ACCOUNT_DECORATION = Pattern.compile("(?U)[\\s\\-－−()（）*＊]+");
 private static final Pattern SHOPPING_CTA = Pattern.compile("加入购物车|立即购买|立即抢购|去结算|加入清单");
 private static final Pattern WECHAT_ITEM = Pattern.compile("(.+?)[,，]\\s*(收入|支出)?\\s*(" + YUAN_AMOUNT + ")元");
 private static final Pattern WECHAT_FLOW = Pattern.compile("(转入零钱通-来自|零钱通转出-到|零钱充值-来自|零钱提现-到|收益-|退款|微信红包)(.*?)(收入|支出)\\s*(" + VALUE + ")");
 private static final Pattern WECHAT_PENDING_TRANSFER = Pattern.compile("已收款\\s*[,，]\\s*待入账");
 private static final Pattern WECHAT_EXPENSE = Pattern.compile("支付成功|付款成功|消费金额|扣款金额|实付|付款方式|支付方式");
 private static final Pattern WECHAT_GROUP = Pattern.compile("(.+?)发起的群收款");
 private static final Pattern RED_PACKET_SENDER = Pattern.compile("(.+?)的红包");
 private static final Pattern RED_PACKET_SENT = Pattern.compile("红包金额\\s*(" + YUAN_AMOUNT + ")元\\s*[,，]\\s*等待对方领取");
 private static final Pattern RED_PACKET_CLAIMED = Pattern.compile("(?:你领取了|已领取|领取了)\\s*(" + YUAN_AMOUNT + ")元?");
 private static final Pattern RED_PACKET_DEPOSITED = Pattern.compile("已存入零钱(?:\\s*[,，]\\s*可直接消费)?");
 private static final Pattern RED_PACKET_RECEIVED = Pattern.compile("^1个红包共\\s*(" + YUAN_AMOUNT + ")元$");
 private static final Pattern PAYEE_ENTRY = Pattern.compile("(?:今日已收\\s*)?([0-9]{1,2}:[0-9]{1,2})\\s*收款\\s*(" + VALUE + ")");
 private static final Pattern ITEM_COUNT = Pattern.compile("共[0-9]+件");
 private static final Pattern ORDER_COUNT = Pattern.compile("共[0-9]+笔订单");
 private static final Pattern INCOME_CONTEXT = Pattern.compile("(?:已(?:全额)?退款|已退还|退款成功|退款到账|已退款到.+|收款成功|收钱到账|已收到|收到转账.*|已到账|钱包到账)");
 private static final Pattern TRANSFER_CONTEXT = Pattern.compile("(?:转账成功|还款成功|转入成功|转出成功|提现成功|(?:还款到|转账到|转账给|转入余额宝|余额宝转入|余额宝转出|余额宝-转出到).*)");
 private static final Pattern PEER_PREFIX = Pattern.compile("^(?:还款到|转账到|转账给|已退款到)\\s*");
 private static final Pattern UNION_FLOW = Pattern.compile("(收到转账\\s*[:：]\\s*来自|转账\\s*[:：]\\s*转给|还款\\s*[:：])\\s*(.*?)\\s*([+-]?\\s*[¥￥]\\s*[+-]?\\s*" + DECIMAL + "元?)");
 private static final Pattern UNION_TRANSACTION_TYPE = Pattern.compile("(?:(?:交易类型|业务类型)\\s*[:：]?\\s*)?(转账|还款|收入)");
 private static final Pattern DOUYIN_PAYMENT = Pattern.compile("(?:抖音支付\\s*[（(]([^()（）]*)[）)]|.*?(抖音月付))付款\\s*(" + VALUE + ")");
 private static final Pattern BALANCE_PAID = Pattern.compile("已使用余额支付\\s*(" + YUAN_AMOUNT + ")元");
 private static final Pattern DATE_TIME = Pattern.compile("([0-9]{4})-([0-9]{1,2})-([0-9]{1,2})\\s*([0-9]{1,2}):([0-9]{1,2})(?::([0-9]{1,2}))?");
 private static final Pattern RELATIVE_TIME = Pattern.compile("(今天|昨天)\\s*([0-9]{1,2}):([0-9]{1,2})(?::([0-9]{1,2}))?");
 private static final Pattern UNIX_SECONDS = Pattern.compile("[0-9]{10}");
 private static final Pattern AMOUNT_WHITELIST = Pattern.compile("[^0-9.\\-]");

 private static final class Candidate {
  final long cents;
  final String direction;
  String merchant = "", method = "";
  long time, fee;

  Candidate(long cents, String direction) { this.cents = cents; this.direction = direction; }
 }

 /** Returns null until the page contains an anchored bill amount. */
 public static ParsedBill parse(int pageType, String pkg, List<String> lines) {
  int minLines = pageType == 101 || pageType == 103 ? 2 : 1;
  if (lines == null || lines.size() < minLines || pageType == -1 || pageType == 207) return null;
  List<String> rows = new ArrayList<>(lines.size());
  page: for (String line : lines) {
   if (line == null) continue;
   for (String part : LINE_BREAK.split(line)) {
    String row = normalizeRow(part);
    if (row.equals("查看原账单")) break page;
    if (INCOMPLETE.matcher(row).matches()) return null;
    if (!row.isEmpty()) rows.add(row);
   }
  }
  if (rows.size() < minLines) return null;

  Candidate result;
  boolean high = true;
  switch (pageType) {
   case 101: result = alipayDetail(rows); break;
   case 102: case 106: result = successWindow(rows, ALIPAY_HEADING, contextDirection(rows, EXPENSE)); break;
   case 103:
    result = withdrawal(rows);
    if (result == null) result = alipayDetail(rows);
    break;
   case 104: result = payee(rows, true); break;
   case 105:
    result = alipayDetail(rows);
    if (result == null) result = payee(rows, has(rows, "收款", "收款记录", "收款成功"));
    if (result == null) result = successWindow(rows, ALIPAY_HEADING, contextDirection(rows, EXPENSE));
    break;
   case 201: case 202: case 203: case 204: case 205: case 206: case 251: case 252: case 253:
    result = wechat(pageType, rows); break;
   case 501: case 502: case 503: case 504: result = unionPay(pageType, rows); break;
   case 601: case 701: case 801: result = douyin(rows); break;
   case 901: case 1001: result = orderDetail(rows, has(rows, "订单详情", "订单已完成")); break;
   case 1101: case 1201:
    result = orderDetail(rows, matches(rows, ORDER_COUNT) || has(rows, "订单详情", "年中账单")); break;
   case 1102: case 1202:
    result = checkout(rows, has(rows, "查看订单", "钱包到账"));
    if (result != null) {
     for (String row : rows) {
      if (row.equals("钱包到账") || row.equals("京东钱包") || row.equals("白条付款") || row.equals("小金库付款")
          || row.equals("云闪付") || row.equals("微信支付")) { result.method = row; break; }
     }
    }
    break;
   case 902: case 1002: result = checkout(rows, false); break;
   case 301: case 351: case 401: case 451: case 551:
    result = orderDetail(rows, has(rows, "订单详情", "交易完成", "购物", "立减金")); break;
   case 1301:
    result = firstMatch(rows, BALANCE_PAID, EXPENSE);
    if (result != null) result.method = "多多钱包";
    else result = checkout(rows, false);
    break;
   case 1302: result = refund(rows); break;
   default:
    result = matches(rows, CHAT_OR_SHARE) ? null : successWindow(rows, RECEIPT_HEADING, EXPENSE);
    high = false;
  }
  if (result == null) return null;

  String merchant = field(rows, "收款方全称", "商户名称", "商家名称", "交易对方", "对方账户",
      "收款人", "收款方", "商户", "商家", "店铺", "付款人", "活动名称", "商品名称", "商品订单");
  if (merchant.isEmpty()) merchant = result.merchant;
  String method = field(rows, "付款方式", "支付方式", "转入方式", "转出方式", "充值方式", "到账账户", "付款卡");
  long time = receiptTime(rows, result.direction);
  String cleanMerchant = sanitizeLabel(PEER_PREFIX.matcher(merchant).replaceFirst(""));
  String cleanMethod = sanitizeLabel(method.isEmpty() ? result.method : method);
  return new ParsedBill(result.cents, result.direction, sourceForPackage(pkg), cleanMerchant,
      cleanMethod, time == 0 ? result.time : time, high, "已识别账单", result.fee);
 }

 static List<String> ocrLines(String ocrText) {
  if (ocrText == null) return Collections.emptyList();
  String normalized = OCR_SUCCESS_TYPO.matcher(ocrText).replaceAll("$1成功");
  normalized = OCR_CURRENCY_TYPO.matcher(normalized).replaceAll("¥$1\n");
  List<String> out = new ArrayList<>();
  for (String line : LINE_BREAK.split(normalized)) {
   String trimmed = line.trim();
   if (!trimmed.isEmpty()) out.add(trimmed);
  }
  return out;
 }

 public static String sanitizeLabel(String raw) {
  if (raw == null) return "";
  String label = LABEL_PADDING.matcher(raw).replaceAll("");
  if (label.isEmpty() || label.length() > 36 || MIXED_LABEL.matcher(raw).find()) return "";

  Matcher email = EMAIL_ADDR.matcher(label);
  if (email.find()) {
   label = email.replaceAll("***");
   if (label.codePoints().noneMatch(Character::isLetterOrDigit)) return "";
  }
  if (ACCOUNT_DIGITS.matcher(ACCOUNT_DECORATION.matcher(label).replaceAll("")).matches()) return "";
  Matcher account = ACCOUNT_RUN.matcher(label);
  if (!account.find()) return label;
  if (label.codePoints().noneMatch(Character::isLetter)) return "";

  StringBuffer redacted = new StringBuffer();
  do {
   String digits = ACCOUNT_DECORATION.matcher(account.group()).replaceAll("");
   account.appendReplacement(redacted, "****" + digits.substring(digits.length() - 4));
  } while (account.find());
  return account.appendTail(redacted).toString();
 }

 public static long parseAmountCents(String raw) {
  if (raw == null) return 0;
  String digits = AMOUNT_WHITELIST.matcher(raw).replaceAll("");
  if (digits.isEmpty() || digits.equals("-") || digits.equals(".")) return 0;
  try {
   return new BigDecimal(digits).abs().movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact();
  } catch (NumberFormatException | ArithmeticException e) { return 0; }
 }

 private static Candidate amount(String raw, String direction) {
  long cents = parseAmountCents(raw);
  return cents > 0 ? new Candidate(cents, direction) : null;
 }

 private static Candidate wechat(int pageType, List<String> rows) {
  if (pageType == 203 && finds(rows, WECHAT_PENDING_TRANSFER)) return null;
  if ((pageType == 204 || pageType == 205) && finds(rows, PENDING_PAYEE)) return null;
  if (pageType == 253) {
   Candidate packet = redPacket(rows);
   if (packet != null) return packet;
  }
  for (String row : rows) {
   Matcher flow = WECHAT_FLOW.matcher(row);
   if (flow.matches()) {
    Candidate found = amount(flow.group(4), flow.group(3).equals("收入") ? INCOME : EXPENSE);
    if (found != null) { found.merchant = flow.group(2).trim(); return found; }
   }
  }
  String direction = EXPENSE;
  boolean wallet = pageType == 251 || pageType == 252;
  if (pageType == 203 || wallet) direction = TRANSFER;
  if (pageType == 204 || pageType == 253) direction = INCOME;
  if (pageType == 205) {
   boolean collecting = has(rows, "收款", "收款记录", "收款成功", "已收到") || matches(rows, PAYEE_ENTRY);
   if (has(rows, "退款", "退款详情", "收入")) direction = INCOME;
   else if (has(rows, "转账", "微信转账", "转账详情")) direction = TRANSFER;
   else if (collecting && !finds(rows, WECHAT_EXPENSE)) direction = INCOME;
  }
  direction = contextDirection(rows, direction);
  Candidate found = labeled(rows, INCOME, "已收到", "收入", "收款金额", "实收金额");
  if (found == null && (pageType == 203 || pageType == 205)) found = labeled(rows, INCOME, "退款金额", "实退金额", "已退款");
  if (found == null) {
   String transferDirection = pageType == 205 && EXPENSE.equals(direction) ? TRANSFER : direction;
   found = labeled(rows, transferDirection, "转账金额", "转入金额", "转出金额", "提现金额");
  }
  if (found == null) found = labeled(rows, EXPENSE, "已支付", "支出");
  if (found == null && pageType == 205 && EXPENSE.equals(direction)) found = labeled(rows, EXPENSE, "消费金额", "扣款金额");
  if (found == null && wallet) found = successWindow(rows, WALLET_HEADING, direction);
  if (found == null && (pageType == 204 || pageType == 205)) found = payee(rows, false);
  if (found == null && (pageType == 201 || pageType == 202 || pageType == 205)) {
   found = wechatItem(rows, pageType == 205 ? direction : EXPENSE);
  }
  if (found == null) {
   boolean allowBare = true;
   if (pageType == 201) {
    allowBare = !finds(rows, SHOPPING_CTA) && has(rows, "账单详情", "零钱明细", "当前状态", "交易单号", "支付时间");
   } else if (pageType == 205) {
    allowBare = has(rows, "账单详情", "收款", "收款记录");
   } else if (pageType == 253 || wallet && matches(rows, WALLET_HEADING)) {
    allowBare = false;
   }
   found = checkout(rows, direction, allowBare);
  }
  if (found != null) {
   if (pageType == 206) found.merchant = firstGroup(rows, WECHAT_GROUP);
   if (pageType == 253) found.merchant = firstGroup(rows, RED_PACKET_SENDER);
  }
  return found;
 }

 private static Candidate redPacket(List<String> rows) {
  Candidate packet = firstMatch(rows, RED_PACKET_SENT, EXPENSE);
  if (packet == null) packet = firstMatch(rows, RED_PACKET_CLAIMED, INCOME);
  for (int i = 1; packet == null && i < rows.size(); i++) {
   if (RED_PACKET_DEPOSITED.matcher(rows.get(i)).matches()) {
    packet = amount(standaloneValueAt(rows, i - 1, AMOUNT_VALUE), INCOME);
   }
  }
  if (packet == null) packet = firstMatch(rows, RED_PACKET_RECEIVED, INCOME);
  if (packet != null) packet.merchant = firstGroup(rows, RED_PACKET_SENDER);
  return packet;
 }

 private static Candidate wechatItem(List<String> rows, String direction) {
  if (finds(rows, SHOPPING_CTA)) return null;
  boolean billContext = has(rows, "账单详情", "零钱明细", "支付成功", "付款成功", "交易成功");
  for (String row : rows) {
   Matcher item = WECHAT_ITEM.matcher(row);
   if (!item.matches() || AUXILIARY_LABEL.matcher(item.group(1).trim()).matches()) continue;
   String raw = item.group(3);
   String label = item.group(2);
   boolean refund = item.group(1).contains("退款");
   boolean credit = raw.indexOf('+') >= 0;
   boolean debit = raw.indexOf('-') >= 0;
   if (label == null && !credit && !debit && !refund && !billContext) continue;
   String kind = direction;
   if ("收入".equals(label) || label == null && (refund || credit)) kind = INCOME;
   else if ("支出".equals(label) || debit) kind = EXPENSE;
   Candidate found = amount(raw, kind);
   if (found != null) { found.merchant = item.group(1).trim(); return found; }
  }
  return null;
 }

 private static Candidate alipayDetail(List<String> rows) {
  int title = rows.indexOf("账单详情");
  if (title < 0 || title >= 4) return null;
  Candidate found = labeled(rows, INCOME, "收入", "收款金额", "退款金额");
  if (found == null) found = labeled(rows, EXPENSE, "支出");
  String direction = contextDirection(rows, EXPENSE);
  if (found == null) found = labeled(rows, TRANSFER, "转账金额", "转入金额", "转出金额");
  if (found == null) found = paid(rows, direction);
  if (found == null) {
   for (int i = title + 1; i < rows.size(); i++) {
    if (!ITEM_COUNT.matcher(rows.get(i)).matches()) continue;
    found = standalone(rows, Math.max(title + 1, i - 1), Math.min(i + 2, rows.size()), direction);
    break;
   }
  }
  if (found == null) found = standalone(rows, title + 1, rows.size(), direction);
  if (found != null) found.merchant = titleMerchant(rows, title);
  return found;
 }

 private static Candidate withdrawal(List<String> rows) {
  Candidate found = labeled(rows, TRANSFER, "提现金额");
  String fee = labeledValue(rows, "服务费", "提现服务费");
  if (found == null || fee == null) return null;
  found.fee = parseAmountCents(fee);
  return found;
 }

 private static Candidate payee(List<String> rows, boolean allowBare) {
  if (finds(rows, PENDING_PAYEE)) return null;
  for (String row : rows) {
   Matcher entry = PAYEE_ENTRY.matcher(row);
   if (!entry.matches()) continue;
   Candidate found = amount(entry.group(2), INCOME);
   if (found != null) { found.time = timestamp("今天 " + entry.group(1)); return found; }
  }
  Candidate labeled = labeled(rows, INCOME, "收款金额", "实收金额", "收款成功", "已收款", "收款");
  return labeled != null || !allowBare ? labeled : standalone(rows, 0, rows.size(), INCOME);
 }

 private static Candidate unionPay(int pageType, List<String> rows) {
  String transactionType = firstGroup(rows, UNION_TRANSACTION_TYPE);
  String fallback = pageType == 503 || pageType == 504 ? TRANSFER : EXPENSE;
  if ("收入".equals(transactionType)) fallback = INCOME;
  else if (!transactionType.isEmpty()) fallback = TRANSFER;
  String direction = contextDirection(rows, fallback);
  for (String row : rows) {
   Matcher transfer = UNION_FLOW.matcher(row);
   if (transfer.matches()) {
    Candidate found = amount(transfer.group(3), transfer.group(1).startsWith("收到") ? INCOME : TRANSFER);
    if (found != null) { found.merchant = transfer.group(2); return found; }
   }
  }
  Candidate found = labeled(rows, INCOME, "收款金额", "退款金额");
  if (found == null) found = labeled(rows, EXPENSE, "消费金额", "扣款金额");
  if (found == null) found = labeled(rows, direction, "交易金额");
  if (found == null) found = labeled(rows, TRANSFER, "转账金额", "还款金额");
  if (found == null) found = firstMatch(rows, BALANCE_PAID, EXPENSE);
  if (found != null) return found;
  if (transactionType.isEmpty() && finds(rows, SUCCESS)
      && !matches(rows, TRANSFER_CONTEXT) && !matches(rows, INCOME_CONTEXT)) direction = EXPENSE;
  return checkout(rows, direction, true);
 }

 private static Candidate douyin(List<String> rows) {
  for (String row : rows) {
   Matcher payment = DOUYIN_PAYMENT.matcher(row);
   if (!payment.matches()) continue;
   Candidate paid = amount(payment.group(3), EXPENSE);
   if (paid != null) { paid.method = payment.group(1) == null ? payment.group(2) : payment.group(1).trim(); return paid; }
  }
  Candidate found = orderDetail(rows, has(rows, "账单详情", "商品订单", "充值成功"));
  return found != null ? found : labeled(rows, TRANSFER, "充值金额", "提现金额");
 }

 private static Candidate orderDetail(List<String> rows, boolean detail) {
  if (matches(rows, PENDING_REFUND)) return null;
  String direction = contextDirection(rows, EXPENSE);
  Candidate found = INCOME.equals(direction) ? refund(rows) : null;
  if (found == null) found = labeled(rows, direction, "还款金额", "交易金额", "订单实付");
  if (found == null) found = checkout(rows, direction, false);
  if (found == null) found = labeled(rows, INCOME, "退款金额", "实退金额", "实际退款", "收款金额", "收入");
  if (found == null && detail && !matches(rows, RECEIPT_HEADING)) found = standalone(rows, 0, rows.size(), direction);
  if (found != null && found.merchant.isEmpty()) found.merchant = titleMerchant(rows, rows.indexOf("订单详情"));
  return found;
 }

 private static Candidate refund(List<String> rows) {
  if (matches(rows, PENDING_REFUND)) return null;
  Candidate found = labeled(rows, INCOME, "退款金额", "实退金额", "实际退款", "退款成功", "已全额退款", "已退款", "退款");
  if (found == null && has(rows, "退款详情", "退款", "已退款", "已全额退款", "退款成功", "退款到账")) {
   found = standalone(rows, 0, rows.size(), INCOME);
  }
  return found;
 }

 private static Candidate checkout(List<String> rows, boolean allowBare) {
  return checkout(rows, contextDirection(rows, EXPENSE), allowBare);
 }

 private static Candidate checkout(List<String> rows, String direction, boolean allowBare) {
  return successWindow(rows, RECEIPT_HEADING, direction, true, allowBare);
 }

 private static Candidate successWindow(List<String> rows, Pattern heading, String direction) {
  return successWindow(rows, heading, direction, false, false);
 }

 private static Candidate successWindow(List<String> rows, Pattern heading, String direction,
                                        boolean allowPaidFallback, boolean allowBare) {
  int firstHeading = rows.size();
  for (int i = 0; i < rows.size(); i++) {
   Matcher matched = heading.matcher(rows.get(i));
   if (!matched.matches()) continue;
   firstHeading = Math.min(firstHeading, i);
   String kind = heading == WALLET_HEADING || matched.group(1).contains("转入") ? TRANSFER : direction;
   int end = Math.min(i + 6, rows.size());
   for (int j = i + 1; j < end; j++) {
    if (heading.matcher(rows.get(j)).matches()) { end = j; break; }
   }
   for (int j = i + 1; j < end; j++) {
    String paidValue = paidValueAt(rows, j, end);
    if (paidValue != null) return amount(paidValue, kind);
   }
   if (matched.group(2) != null) return amount(matched.group(2), kind);

   long bareCents = 0;
   for (int j = i + 1; j < end; j++) {
    String row = rows.get(j);
    if (RECEIPT_BOUNDARY.matcher(row).matches() || AUXILIARY.matcher(row).matches()
        || AUXILIARY_LABEL.matcher(row).matches()) break;
    String value = standaloneValueAt(rows, j, AMOUNT_VALUE);
    if (value == null) continue;
    long cents = parseAmountCents(value);
    if (cents == 0 || (bareCents > 0 && cents != bareCents)) return null;
    bareCents = cents;
   }
   if (bareCents > 0) return new Candidate(bareCents, kind);
  }
  if (!allowPaidFallback) return null;
  Candidate found = paid(rows, direction);
  // Search before the first heading for a bare bill-detail amount.
  return found != null || !allowBare ? found : standalone(rows, 0, firstHeading, direction);
 }

 private static Candidate standalone(List<String> rows, int start, int end, String direction) {
  for (int i = start; i < end; i++) {
   String raw = standaloneValueAt(rows, i, STANDALONE_AMOUNT);
   if (raw != null) {
    Candidate found = amount(raw, EXPENSE.equals(direction) && raw.indexOf('+') >= 0 ? INCOME : direction);
    if (found != null) return found;
   }
  }
  return null;
 }

 private static String standaloneValueAt(List<String> rows, int index, Pattern pattern) {
  if (index > 0 && AUXILIARY_LABEL.matcher(rows.get(index - 1)).matches()) return null;
  String row = rows.get(index);
  return pattern.matcher(row).matches() ? row : null;
 }

 private static Candidate paid(List<String> rows, String direction) {
  for (int i = 0; i < rows.size(); i++) {
   Candidate found = amount(paidValueAt(rows, i, rows.size()), direction);
   if (found != null) return found;
  }
  return null;
 }

 private static String paidValueAt(List<String> rows, int index, int end) {
  String value = amountValueAt(rows, index, end, PAID_LABELS);
  if (value != null) return value;
  Matcher inline = INLINE_PAID.matcher(rows.get(index));
  return inline.find() ? inline.group(1) : null;
 }

 private static Candidate labeled(List<String> rows, String direction, String... labels) {
  for (int i = 0; i < rows.size(); i++) {
   Candidate found = amount(amountValueAt(rows, i, rows.size(), labels), direction);
   if (found != null) return found;
  }
  return null;
 }

 private static String labeledValue(List<String> rows, String... labels) {
  for (int i = 0; i < rows.size(); i++) {
   String value = amountValueAt(rows, i, rows.size(), labels);
   if (value != null) return value;
  }
  return null;
 }

 private static String amountValueAt(List<String> rows, int index, int end, String... labels) {
  String row = rows.get(index);
  for (String label : labels) {
   if (!row.startsWith(label)) continue;
   String value = valueAfterLabel(rows, index, end, label);
   if (AMOUNT_VALUE.matcher(value).matches()) return value;
  }
  return null;
 }

 private static String field(List<String> rows, String... labels) {
  for (String label : labels) {
   for (int i = 0; i < rows.size(); i++) {
    String row = rows.get(i);
    if (row.equals(label) || row.startsWith(label) && " \t:：".indexOf(row.charAt(label.length())) >= 0) {
     String value = valueAfterLabel(rows, i, rows.size(), label);
     if (!value.isEmpty()) return value;
    }
   }
  }
  return "";
 }

 private static String valueAfterLabel(List<String> rows, int index, int end, String label) {
  String value = rows.get(index).substring(label.length()).trim();
  if (value.startsWith(":") || value.startsWith("：")) value = value.substring(1).trim();
  return value.isEmpty() && index + 1 < end ? rows.get(index + 1) : value;
 }

 private static Candidate firstMatch(List<String> rows, Pattern pattern, String direction) {
  for (String row : rows) {
   Matcher match = pattern.matcher(row);
   if (match.matches()) {
    Candidate found = amount(match.group(1), direction);
    if (found != null) return found;
   }
  }
  return null;
 }

 private static String firstGroup(List<String> rows, Pattern pattern) {
  for (String row : rows) {
   Matcher match = pattern.matcher(row);
   if (match.matches()) return match.group(1).trim();
  }
  return "";
 }

 private static String titleMerchant(List<String> rows, int title) {
  if (title < 0) return "";
  for (int i = title + 1; i < Math.min(title + 3, rows.size()); i++) {
   String row = rows.get(i);
   if (AMOUNT_VALUE.matcher(row).matches() || ITEM_COUNT.matcher(row).matches()
       || amountValueAt(rows, i, rows.size(), "支出", "收入", "已支付", "实付", "实付金额") != null) continue;
   if (row.indexOf(':') < 0 && row.indexOf('：') < 0 && !RECEIPT_HEADING.matcher(row).matches()
       && !INCOME_CONTEXT.matcher(row).matches() && !AUXILIARY.matcher(row).matches()) return row;
  }
  return "";
 }

 private static String contextDirection(List<String> rows, String fallback) {
  if (matches(rows, INCOME_CONTEXT)) return INCOME;
  if (matches(rows, TRANSFER_CONTEXT)) return TRANSFER;
  return fallback;
 }

 private static boolean matches(List<String> rows, Pattern pattern) {
  for (String row : rows) if (pattern.matcher(row).matches()) return true;
  return false;
 }

 private static boolean finds(List<String> rows, Pattern pattern) {
  for (String row : rows) if (pattern.matcher(row).find()) return true;
  return false;
 }

 private static boolean has(List<String> rows, String... labels) {
  for (String label : labels) if (rows.contains(label)) return true;
  return false;
 }

 private static long receiptTime(List<String> rows, String direction) {
  String value;
  if (TRANSFER.equals(direction)) {
   value = field(rows, "提现时间", "转账时间", "到账时间", "交易时间", "付款时间", "支付时间", "订单时间", "创建时间", "下单时间", "申请时间");
  } else if (INCOME.equals(direction)) {
   value = field(rows, "退款时间", "到账时间", "收款时间", "交易时间", "付款时间", "支付时间", "订单时间", "创建时间", "下单时间", "申请时间", "提现时间", "转账时间");
  } else {
   value = field(rows, "交易时间", "付款时间", "支付时间", "订单时间", "收款时间", "到账时间", "退款时间", "创建时间", "下单时间", "申请时间", "提现时间", "转账时间");
  }
  if (UNIX_SECONDS.matcher(value).matches()) return Long.parseLong(value) * 1000L;
  long time = timestamp(value);
  if (time != 0) return time;
  for (String row : rows) {
   time = timestamp(row);
   if (time != 0) return time;
  }
  return 0;
 }

 private static long timestamp(String raw) {
  if (raw.indexOf(':') < 0 && raw.indexOf('：') < 0 && raw.indexOf('点') < 0 && raw.indexOf('时') < 0) return 0;
  String value = raw.replace('年', '-').replace('月', '-').replace('日', ' ').replace('：', ':')
      .replace('点', ':').replace('时', ':');
  if (value.endsWith("分")) value = value.substring(0, value.length() - 1);
  value = value.replace('分', ':').replace("秒", "");
  try {
   Matcher date = DATE_TIME.matcher(value);
   if (date.matches()) {
    return LocalDateTime.of(integer(date, 1), integer(date, 2), integer(date, 3),
        integer(date, 4), integer(date, 5), integer(date, 6)).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
   }
   Matcher relative = RELATIVE_TIME.matcher(value);
   if (relative.matches()) {
    ZoneId zone = ZoneId.systemDefault();
    LocalDate day = LocalDate.now(zone);
    if (relative.group(1).equals("昨天")) day = day.minusDays(1);
    return day.atTime(integer(relative, 2), integer(relative, 3), integer(relative, 4)).atZone(zone).toInstant().toEpochMilli();
   }
  } catch (DateTimeException e) { return 0; }
  return 0;
 }

 private static int integer(Matcher match, int group) {
  String value = match.group(group);
  return value == null ? 0 : Integer.parseInt(value);
 }

 private static String normalizeRow(String text) {
  StringBuilder row = new StringBuilder(text.length());
  for (int i = 0; i < text.length(); i++) {
   char c = text.charAt(i);
   if ((c >= '０' && c <= '９') || c == '．' || c == '－' || c == '＋' || c == '：') c -= '０' - '0';
   if (c == '−') c = '-';
   if (c == '\u00a0' || c == '\u3000') c = ' ';
   row.append(c);
  }
  return row.toString().trim();
 }
}
