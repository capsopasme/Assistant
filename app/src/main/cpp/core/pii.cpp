#include "pii.h"

#include <array>
#include <cstring>

#include "text.h"

namespace oc {

using S = std::u32string;

const char* kindName(int k) {
    static const char* names[] = {"phone", "landline", "id", "bank", "email", "plate", "ip", "code", "name", "address",
                                  "account", "secret", "keyword", "qr", "manual"};
    return k >= 0 && k <= K_MANUAL ? names[k] : "?";
}

namespace {

S U(const char* utf8) {  // literal helper
    std::u32string out;
    size_t i = 0, n = std::strlen(utf8);
    while (i < n) {
        unsigned char c = (unsigned char)utf8[i];
        char32_t cp;
        int len = c < 0x80 ? 1 : (c >> 5) == 6 ? 2 : (c >> 4) == 14 ? 3 : 4;
        cp = len == 1 ? c : len == 2 ? (c & 0x1F) : len == 3 ? (c & 0x0F) : (c & 0x07);
        for (int k = 1; k < len && i + k < n; k++) cp = (cp << 6) | ((unsigned char)utf8[i + k] & 0x3F);
        out.push_back(cp);
        i += len;
    }
    return out;
}

std::vector<S> Ulist(std::initializer_list<const char*> l) {
    std::vector<S> v;
    for (auto s : l) v.push_back(U(s));
    // longest first, so "身份证号码" wins over "身份证"
    std::sort(v.begin(), v.end(), [](const S& a, const S& b) { return a.size() > b.size(); });
    return v;
}

char32_t lower(char32_t c) { return (c >= U'A' && c <= U'Z') ? c + 32 : c; }

bool matchAt(const S& t, size_t i, const S& w) {
    if (i + w.size() > t.size()) return false;
    for (size_t k = 0; k < w.size(); k++)
        if (lower(t[i + k]) != lower(w[k])) return false;
    return true;
}

bool isLatinWord(const S& w) {
    for (char32_t c : w) if (!isAsciiAlpha(c) && c != U' ' && c != U'-') return false;
    return true;
}

/** occurrences of any of [words] (longest first, non-overlapping); latin words need word boundaries */
struct Hit { size_t s, e; int which; };
std::vector<Hit> findAll(const S& t, const std::vector<S>& words) {
    std::vector<Hit> hits;
    size_t i = 0;
    while (i < t.size()) {
        bool hit = false;
        for (size_t k = 0; k < words.size(); k++) {
            const S& w = words[k];
            if (!matchAt(t, i, w)) continue;
            if (isLatinWord(w)) {
                if (i > 0 && isAsciiAlpha(t[i - 1])) continue;
                size_t e = i + w.size();
                if (e < t.size() && isAsciiAlpha(t[e])) continue;
            }
            hits.push_back(Hit{i, i + w.size(), (int)k});
            i += w.size();
            hit = true;
            break;
        }
        if (!hit) i++;
    }
    return hits;
}

bool containsAny(const S& t, size_t from, size_t to, const std::vector<S>& words) {
    from = std::min(from, t.size());
    to = std::min(to, t.size());
    for (size_t i = from; i < to; i++)
        for (auto& w : words)
            if (i + w.size() <= to && matchAt(t, i, w)) return true;
    return false;
}

// --- word lists ---------------------------------------------------------------------------------

const std::vector<S>& phoneContext() {
    static auto v = Ulist({"手机", "电话", "号码", "联系", "致电", "拨打", "热线", "座机", "来电", "tel", "phone", "mobile", "call", "whatsapp"});
    return v;
}
const std::vector<S>& idContext() {
    static auto v = Ulist({"身份证", "证件号", "证件", "身份号", "公民身份", "ID No", "ID card", "id number"});
    return v;
}
const std::vector<S>& bankContext() {
    static auto v = Ulist({"卡号", "银行卡", "储蓄卡", "信用卡", "借记卡", "银行账号", "账号", "帐号", "card no", "card number", "account no"});
    return v;
}
const std::vector<S>& payContext() {
    static auto v = Ulist({"付款码", "收款码", "付款码数字", "条码数字", "会员码", "payment code"});
    return v;
}
const std::vector<S>& accountLabels() {
    static auto v = Ulist({"微信号", "微信ID", "微信", "WeChat ID", "WeChat", "支付宝账号", "支付宝", "QQ号", "QQ", "身份证号码",
                           "身份证号", "身份证", "证件号码", "证件号", "护照号码", "护照号", "通行证号", "银行卡号", "银行账号", "卡号",
                           "账号", "帐号", "用户名", "登录名", "会员卡号", "会员号", "学号", "工号", "UID", "ID号", "车牌号",
                           "房号", "手机号码", "手机号", "手机", "联系电话", "联系方式", "电话号码", "电话", "电子邮箱", "邮箱",
                           "E-mail", "Email", "Phone", "Tel", "Mobile", "Account", "Username", "User ID"});
    return v;
}
const std::vector<S>& orderLabels() {
    static auto v = Ulist({"订单编号", "订单号码", "订单号", "订单ID", "运单号", "运单编号", "快递单号", "物流单号", "交易单号",
                           "商户单号", "退款单号", "交易号", "流水号", "交易流水号", "Order No", "Order ID", "Tracking No"});
    return v;
}
const std::vector<S>& nameLabels() {
    static auto v = Ulist({"真实姓名", "患者姓名", "姓名", "名字", "收件人", "收货人", "联系人", "寄件人", "签收人", "开户名", "户名",
                           "持卡人", "乘车人", "乘机人", "入住人", "就诊人", "被保险人", "投保人", "申请人", "收款人", "付款人",
                           "收款方", "付款方", "骑手", "配送员", "快递员", "司机", "转账给", "Name"});
    return v;
}
const std::vector<S>& strongNameLabels() {  // a name may follow these with no separator ("户名王小明")
    static auto v = Ulist({"姓名", "户名", "开户名", "收件人", "收货人", "联系人", "持卡人", "收款人"});
    return v;
}
const std::vector<S>& secretLabels() {
    static auto v = Ulist({"支付密码", "登录密码", "密码", "口令", "安全码", "CVV2", "CVV", "CVN2", "PIN码", "PIN", "password", "passcode", "pwd"});
    return v;
}
const std::vector<S>& addressLabels() {
    static auto v = Ulist({"收货人地址", "收货地址", "收件地址", "寄件地址", "配送地址", "送货地址", "家庭住址", "家庭地址", "详细地址",
                           "联系地址", "通讯地址", "户籍地址", "公司地址", "单位地址", "工作地址", "居住地址", "现住址", "住址",
                           "地址", "所在地区", "Address"});
    return v;
}
const std::vector<S>& codeHints() {
    static auto v = Ulist({"验证码", "校验码", "动态码", "动态密码", "确认码", "激活码", "短信码", "取件码", "提货码", "取货码",
                           "核验码", "授权码", "登录码", "verification code", "security code", "OTP", "one-time code",
                           "code is", "code:"});
    return v;
}
const std::vector<S>& honorifics() {
    static auto v = Ulist({"先生", "女士", "小姐", "老师", "同学", "师傅", "经理", "阿姨", "叔叔"});
    return v;
}
const std::vector<S>& nameCuesBefore() {
    static auto v = Ulist({"找", "交给", "转给", "寄给", "发给", "联系", "给", "请", "让", "问", "叫"});
    return v;
}
const std::vector<S>& nameCuesAfter() {
    static auto v = Ulist({"签收", "收件", "收货", "接收", "签字", "领取", "代收", "收下"});
    return v;
}

// common single-character surnames (covers the vast majority of the population) and compound ones
const S& surnames1() {
    static S s = U(
        "王李张刘陈杨黄赵吴周徐孙马朱胡郭何高林罗郑梁谢宋唐许韩冯邓曹彭曾肖田董袁潘于蒋蔡余杜叶程苏魏吕丁任沈姚卢姜崔钟谭陆汪范金石廖贾"
        "夏韦付方白邹孟熊秦邱江尹薛闫段雷侯龙史陶黎贺顾毛郝龚邵万钱严覃武戴莫孔向汤常温康施文牛樊葛邢安齐易乔伍庞颜倪庄聂章鲁岳翟殷詹申"
        "欧耿关兰焦俞左柳甘祝包宁尚符舒阮柯纪梅童凌毕单季裴霍涂成苗谷盛曲翁冉骆蓝路游辛靳管柴蒙鲍华喻祁蒲房滕屈饶解牟艾尤阳时穆农司卓古"
        "吉缪简车项连芦麦褚娄窦戚岑景党宫费卜冷晏席卫米柏宗瞿桂全佟应臧闵苟邬边卞姬师和仇栾隋商刁沙荣巫寇桑郎甄丛仲虞敖巩明佘池查麻苑迟"
        "邝官封谈匡鞠惠荆乐冀郁胥南班储原栗燕楚鄢劳谌奚皮粟冼蔺楼盘满闻位厉伊仝区郜海阚花权强帅屠豆朴盖练廉禹井祖漆巴丰支卿国狄平计索宣晋"
        "相初门云容敬来扈晁芮都普阙浦戈伏鹿薄邸雍辜羊阿乌母裘亓修邰赫杭况那宿鲜印逯隆茹诸战慕危玉银亢嵇公哈湛宾戎勾茅利於呼居揭干但尉冶斯"
        "元束檀衣信展阴昝智幸奉植衡富尧闭由");
    return s;
}
const std::vector<S>& surnames2() {
    static auto v = Ulist({"欧阳", "司马", "上官", "诸葛", "东方", "皇甫", "尉迟", "公孙", "慕容", "长孙", "宇文", "司徒", "夏侯", "轩辕",
                           "令狐", "端木", "独孤", "南宫", "西门", "百里", "呼延", "澹台", "万俟", "闻人", "申屠", "濮阳"});
    return v;
}
// first characters that make a "name" unlikely (common words after a label)
const S& nameStopChars() {
    static S s = U("的了是在我你他她它这那个们和与及或也都就还要会能可请您姓名号码电话手机地址信息栏列表等为有无不没已");
    return s;
}

const S& plateProvinces() {
    static S s = U("京津沪渝冀豫云辽黑湘皖鲁新苏浙赣鄂桂甘晋蒙陕吉闽贵粤青藏川宁琼滬遼魯蘇贛晉陝閩貴粵寧瓊雲");
    return s;
}

bool isSurnameAt(const S& t, size_t i, size_t* len) {
    for (auto& w : surnames2()) if (matchAt(t, i, w)) { *len = w.size(); return true; }
    if (i < t.size() && surnames1().find(t[i]) != S::npos) { *len = 1; return true; }
    return false;
}

bool isMaskChar(char32_t c) { return c == U'*' || c == 0x25CF /*●*/ || c == 0x2731 /*✱*/ || c == 0xFF0A /*＊*/ || c == 0x2217 /*∗*/; }

// --- numeric runs -------------------------------------------------------------------------------

struct NumRun {
    S digits;                    // digits (and a trailing X)
    std::vector<int> pos;        // index in t of each digit
    std::vector<bool> groupStart;
    int s = 0, e = 0;            // span in t incl. a leading '+' / '('
    bool skip = false;           // part of a decimal / time / word / masked value
};

std::vector<NumRun> numericRuns(const S& t) {
    std::vector<NumRun> runs;
    const int n = (int)t.size();
    int i = 0;
    while (i < n) {
        if (!isDigit(t[i])) { i++; continue; }
        NumRun r;
        r.s = i;
        if (i > 0 && (t[i - 1] == U'+' || t[i - 1] == U'(')) r.s = i - 1;
        int j = i;
        bool newGroup = true;
        while (j < n) {
            char32_t c = t[j];
            if (isDigit(c)) {
                r.digits.push_back(c);
                r.pos.push_back(j);
                r.groupStart.push_back(newGroup);
                newGroup = false;
                j++;
                continue;
            }
            if ((c == U'X' || c == U'x') && r.digits.size() == 17 && (j + 1 >= n || !isAsciiAlnum(t[j + 1]))) {
                r.digits.push_back(U'X');
                r.pos.push_back(j);
                r.groupStart.push_back(false);
                j++;
                break;
            }
            // up to two separator characters between digit groups: "139-8765", "(021) 6234"
            int k = j, seps = 0;
            while (k < n && seps < 2 && (t[k] == U' ' || t[k] == U'-' || t[k] == U'(' || t[k] == U')')) { k++; seps++; }
            if (seps > 0 && k < n && isDigit(t[k])) { j = k; newGroup = true; continue; }
            break;
        }
        r.e = r.pos.back() + 1;
        if (r.e < n && t[r.e] == U')') r.e++;
        // context that makes this not a stand-alone number
        auto before = [&](int k) { return k >= 0 ? t[k] : U'\0'; };
        auto after = [&](int k) { return k < n ? t[k] : U'\0'; };
        char32_t b1 = before(r.s - 1), a1 = after(r.e);
        bool b1digitAfter = (b1 == U'.' || b1 == U',' || b1 == U':') && r.s >= 2 && isDigit(t[r.s - 2]);
        bool a1digitAfter = (a1 == U'.' || a1 == U',' || a1 == U':') && r.e + 1 < n && isDigit(t[r.e + 1]);
        if (b1digitAfter || a1digitAfter) r.skip = true;
        if (isMaskChar(b1) || isMaskChar(a1)) r.skip = true;
        bool word = isAsciiAlpha(b1) || b1 == U'_' || (isAsciiAlpha(a1) && !(a1 == U'X' || a1 == U'x')) || a1 == U'_';
        if (word && r.digits.size() < 11) r.skip = true;
        runs.push_back(r);
        i = std::max(j, i + 1);
    }
    return runs;
}

}  // namespace

bool luhn(const S& d) {
    int sum = 0;
    bool alt = false;
    for (int i = (int)d.size() - 1; i >= 0; i--) {
        if (!isDigit(d[i])) return false;
        int v = d[i] - U'0';
        if (alt) { v *= 2; if (v > 9) v -= 9; }
        sum += v;
        alt = !alt;
    }
    return !d.empty() && sum % 10 == 0;
}

bool idChecksum(const S& id) {
    if (id.size() != 18) return false;
    static const int w[17] = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};
    static const char32_t m[11] = {U'1', U'0', U'X', U'9', U'8', U'7', U'6', U'5', U'4', U'3', U'2'};
    int s = 0;
    for (int i = 0; i < 17; i++) {
        if (!isDigit(id[i])) return false;
        s += (id[i] - U'0') * w[i];
    }
    char32_t last = id[17] == U'x' ? U'X' : id[17];
    return m[s % 11] == last;
}

bool idRegionOk(const S& id) {
    if (id.size() < 2 || !isDigit(id[0]) || !isDigit(id[1])) return false;
    int r = (id[0] - U'0') * 10 + (id[1] - U'0');
    return (r >= 11 && r <= 15) || (r >= 21 && r <= 23) || (r >= 31 && r <= 37) || (r >= 41 && r <= 46) ||
           (r >= 50 && r <= 54) || (r >= 61 && r <= 65) || r == 71 || r == 81 || r == 82 || r == 83;
}

static bool dateOk(int y, int m, int d) {
    if (m < 1 || m > 12 || d < 1) return false;
    static const int days[12] = {31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};
    int md = days[m - 1];
    if (m == 2 && ((y % 4 == 0 && y % 100 != 0) || y % 400 == 0)) md = 29;
    return d <= md;
}

bool idDateOk(const S& id) {
    if (id.size() != 18) return false;
    for (int i = 6; i < 14; i++) if (!isDigit(id[i])) return false;
    auto num = [&](int a, int n) { int v = 0; for (int i = a; i < a + n; i++) v = v * 10 + (id[i] - U'0'); return v; };
    int y = num(6, 4), m = num(10, 2), d = num(12, 2);
    return y >= 1900 && y <= 2099 && dateOk(y, m, d);
}

namespace {

bool id15Ok(const S& id) {
    if (id.size() != 15 || !idRegionOk(id)) return false;
    for (char32_t c : id) if (!isDigit(c)) return false;
    int y = 1900 + (id[6] - U'0') * 10 + (id[7] - U'0');
    int m = (id[8] - U'0') * 10 + (id[9] - U'0');
    int d = (id[10] - U'0') * 10 + (id[11] - U'0');
    return dateOk(y, m, d);
}

/** one-character repair: a low-confidence digit replaced by the recognizer's runner-up passes [ok] */
template <class F>
bool repairOne(const S& digits, const std::vector<int>& pos, const std::vector<CharInfo>& info, F ok) {
    if (info.empty()) return false;
    for (size_t k = 0; k < digits.size(); k++) {
        int p = pos[k];
        if (p < 0 || p >= (int)info.size()) continue;
        const CharInfo& ci = info[p];
        if (ci.conf >= 0.8f || ci.alt == 0) continue;
        char32_t a = ci.alt;
        if (a >= 0xFF10 && a <= 0xFF19) a = a - 0xFEE0;
        if (a == U'O' || a == U'o') a = U'0';
        if (a == U'l' || a == U'I' || a == U'|') a = U'1';
        if (a == U'x' || a == U'\u00D7') a = U'X';  // the check character read as a small x / times sign
        if (!(isDigit(a) || (a == U'X' && k == 17))) continue;
        S d2 = digits;
        d2[k] = a;
        if (ok(d2)) return true;
    }
    return false;
}

struct Token { int i, len, kind, strength; };

void numericTokens(const S& t, const NumRun& r, const std::vector<CharInfo>& info, std::vector<Span>& out) {
    const int n = (int)r.digits.size();
    if (n < 7 || r.skip) return;
    const int ctxFrom = std::max(0, r.s - 14);
    const bool phoneCtx = containsAny(t, ctxFrom, r.s, phoneContext());
    const bool idCtx = containsAny(t, ctxFrom, r.s, idContext());
    const bool idStrong = containsAny(t, std::max(0, r.s - 6), r.s, idContext());
    const bool bankCtx = containsAny(t, ctxFrom, r.s, bankContext());
    const bool payCtx = containsAny(t, std::max(0, r.s - 20), r.s, payContext());
    auto sub = [&](int i, int len) { return r.digits.substr(i, len); };
    auto allDigits = [&](int i, int len) {
        for (int k = i; k < i + len; k++) if (!isDigit(r.digits[k])) return false;
        return true;
    };
    auto posOf = [&](int i, int len) { return std::vector<int>(r.pos.begin() + i, r.pos.begin() + i + len); };
    std::vector<std::vector<Token>> cand(n);
    for (int i = 0; i < n; i++) {
        auto add = [&](int len, int kind, int strength) { if (i + len <= n) cand[i].push_back(Token{i, len, kind, strength}); };
        // mobile
        if (i + 11 <= n && allDigits(i, 11) && r.digits[i] == U'1') {
            if (r.digits[i + 1] >= U'3' && r.digits[i + 1] <= U'9') add(11, K_PHONE, 2);
            else if (phoneCtx) add(11, K_PHONE, 1);
        }
        if (i + 13 <= n && allDigits(i, 13) && r.digits[i] == U'8' && r.digits[i + 1] == U'6' && r.digits[i + 2] == U'1' &&
            r.digits[i + 3] >= U'3')
            add(13, K_PHONE, 2);
        // ID card, 18 (and 15 with a label)
        if (i + 18 <= n && allDigits(i, 17)) {
            S id = sub(i, 18);
            if (idRegionOk(id)) {
                bool date = idDateOk(id);
                if (date && idChecksum(id)) add(18, K_ID, 3);
                else if (date && repairOne(id, posOf(i, 18), info, [](const S& d) { return idChecksum(d); })) add(18, K_ID, 3);
                // a misread digit of the birth date: one runner-up that makes date and checksum right
                else if (!date && repairOne(id, posOf(i, 18), info, [](const S& d) { return idDateOk(d) && idChecksum(d); }))
                    add(18, K_ID, 3);
                else if (idCtx && date) add(18, K_ID, 2);
                else if (idStrong) add(18, K_ID, 1);
            } else if (idStrong) add(18, K_ID, 1);
        }
        if (i + 15 <= n && idCtx && allDigits(i, 15) && id15Ok(sub(i, 15))) add(15, K_ID, 2);
        // bank card
        for (int len = 13; len <= 19 && i + len <= n; len++) {
            if (!allDigits(i, len)) break;
            char32_t f = r.digits[i];
            bool brand = (f >= U'3' && f <= U'6') || f == U'9';
            S d = sub(i, len);
            if (brand && luhn(d)) add(len, K_BANK, 2);
            else if (brand && len >= 15 && bankCtx) add(len, K_BANK, 1);
            else if (brand && len >= 15 && repairOne(d, posOf(i, len), info, [](const S& x) { return luhn(x); }) && bankCtx) add(len, K_BANK, 1);
        }
        if (payCtx)
            for (int len = 16; len <= 20 && i + len <= n; len++) if (allDigits(i, len)) add(len, K_BANK, 2);
        // landline: 0 + area (2-3 more digits) + 7-8 digit number starting 2-9
        if (r.digits[i] == U'0' && i + 10 <= n) {
            for (int area : {3, 4}) {
                if (area == 3 && !(r.digits[i + 1] == U'1' || r.digits[i + 1] == U'2')) continue;
                if (area == 4 && (r.digits[i + 1] == U'1' || r.digits[i + 1] == U'2' || r.digits[i + 1] == U'0')) continue;
                for (int sub_ : {8, 7}) {
                    int len = area + sub_;
                    if (i + len > n || !allDigits(i, len)) continue;
                    char32_t first = r.digits[i + area];
                    if (first < U'2') continue;
                    bool split = r.groupStart[i + area];
                    add(len, K_LANDLINE, split ? 2 : 1);
                }
            }
        }
    }
    // best segmentation: most digits covered by the most trusted tokens. A token starts and ends at
    // a digit-group boundary or right against another token ("13611112222|110105…" glued by OCR);
    // never in the middle of a longer number (no "landline" inside a failed ID number).
    // states at position i: 0 free (at a boundary), 1 right after a token mid-group (a token must
    // follow), 2 skipping mid-group (no token may start until the next group)
    const int NEG = -1;
    std::vector<std::array<int, 3>> best(n + 1, {NEG, NEG, NEG});
    struct Back { int prev = -1, prevState = -1; Token tk{-1, 0, 0, 0}; };
    std::vector<std::array<Back, 3>> back(n + 1);
    auto boundary = [&](int i) { return i == 0 || i == n || r.groupStart[i]; };
    best[0][0] = 0;
    for (int i = 0; i < n; i++) {
        for (int st = 0; st < 3; st++) {
            int cur = best[i][st];
            if (cur < 0) continue;
            if (st != 1) {  // skip digit i
                int ns = boundary(i + 1) ? 0 : 2;
                if (cur > best[i + 1][ns]) { best[i + 1][ns] = cur; back[i + 1][ns] = Back{i, st, Token{-1, 0, 0, 0}}; }
            }
            if (st == 2) continue;
            for (auto& tk : cand[i]) {
                int end = i + tk.len;
                int ns = boundary(end) ? 0 : 1;
                int score = cur + tk.len * 10 + tk.strength * 7 + (r.groupStart[i] ? 4 : 0) + (boundary(end) ? 4 : 0);
                if (score > best[end][ns]) { best[end][ns] = score; back[end][ns] = Back{i, st, tk}; }
            }
        }
    }
    int k = n, st = 0;
    if (best[n][0] < 0) return;
    while (k > 0) {
        const Back& b = back[k][st];
        if (b.prev < 0) break;
        const Token& tk = b.tk;
        if (tk.i >= 0) {
            int s = r.pos[tk.i], e = r.pos[tk.i + tk.len - 1] + 1;
            if (tk.i == 0 && r.s < s) s = r.s;  // "+86 …" / "(021) …"
            if (tk.kind == K_LANDLINE && e < (int)t.size() && t[e] == U')') e++;
            out.push_back(Span{s, e, tk.kind, tk.strength});
        }
        k = b.prev;
        st = b.prevState;
    }
}

// --- labels -------------------------------------------------------------------------------------

/** after a label ending at [e]: an optional remark in brackets, then ':' / '是' / '为' and spaces */
size_t afterLabel(const S& t, size_t e, bool* explicitSep) {
    *explicitSep = false;
    size_t i = e;
    if (i < t.size() && (t[i] == U'(' || t[i] == U'[')) {
        size_t close = t.find_first_of(U")]", i);
        if (close != S::npos && close - i <= 18) i = close + 1;
    }
    while (i < t.size() && isSpace(t[i])) i++;
    if (i < t.size() && (t[i] == U':' || t[i] == U'=')) { *explicitSep = true; i++; }
    else if (i < t.size() && (t[i] == 0x662F /*是*/ || t[i] == 0x4E3A /*为*/)) {
        // "是/为" only directly after the label (with spaces at most)
        *explicitSep = true;
        i++;
        if (i < t.size() && t[i] == U':') i++;
    }
    while (i < t.size() && isSpace(t[i])) i++;
    return i;
}

int tokenValue(const S& t, size_t v, int minLen) {
    size_t i = v;
    auto tokenChar = [](char32_t c) { return isAsciiAlnum(c) || c == U'_' || c == U'@' || c == U'.' || c == U'#' || c == U'+' || c == U'-'; };
    while (i < t.size()) {
        if (tokenChar(t[i])) { i++; continue; }
        // "4829 1039 4820 1192": single spaces between digit groups
        if (t[i] == U' ' && i > v && isDigit(t[i - 1]) && i + 2 < t.size() && isDigit(t[i + 1]) && isDigit(t[i + 2])) { i++; continue; }
        break;
    }
    while (i > v && (t[i - 1] == U'.' || t[i - 1] == U'-' || t[i - 1] == U' ')) i--;
    int len = (int)(i - v);
    if (len < minLen) return 0;
    int alnum = 0, stars = 0;
    for (size_t k = v; k < i; k++) { if (isAsciiAlnum(t[k])) alnum++; }
    for (size_t k = v; k < std::min(t.size(), i + 1); k++) if (isMaskChar(t[k])) stars++;
    if (alnum < minLen || stars >= 2) return 0;
    if (i < t.size() && isMaskChar(t[i])) return 0;  // "138****" continues masked
    return len;
}

int secretValue(const S& t, size_t v) {
    size_t i = v;
    while (i < t.size()) {
        char32_t c = t[i];
        if (c <= U' ' || c > U'~') break;  // spaces and anything not printable ASCII (CJK) end it
        if ((c == U',' || c == U';') && (i + 1 >= t.size() || isSpace(t[i + 1]) || isCjkLike(t[i + 1]) || t[i + 1] == U'\n')) break;
        i++;
    }
    while (i > v && (t[i - 1] == U'.' || t[i - 1] == U',') && (i >= t.size() || !isAsciiAlnum(t[i]))) i--;
    int len = (int)(i - v);
    if (len < 3) return 0;
    int stars = 0, alnum = 0;
    for (size_t k = v; k < i; k++) { if (isMaskChar(t[k])) stars++; if (isAsciiAlnum(t[k])) alnum++; }
    if (stars * 2 >= len || alnum == 0) return 0;
    return len;
}

/** a person's name at [v]: Chinese (surname-led unless [strong]), with "·" parts, or latin */
int nameValue(const S& t, size_t v, bool strong) {
    if (v >= t.size()) return 0;
    if (isAsciiAlpha(t[v])) {
        size_t i = v;
        while (i < t.size() && (isAsciiAlpha(t[i]) || t[i] == U' ' || t[i] == U'.' || t[i] == U'\'' || t[i] == U'-') && i - v < 32) i++;
        while (i > v && !isAsciiAlpha(t[i - 1])) i--;
        return i - v >= 2 ? (int)(i - v) : 0;
    }
    if (!isHan(t[v])) return 0;
    if (nameStopChars().find(t[v]) != S::npos) return 0;
    size_t sl = 0;
    bool sur = isSurnameAt(t, v, &sl);
    if (!sur && !strong) return 0;
    size_t i = v;
    while (i < t.size() && (isHan(t[i]) || (t[i] == 0x00B7 && i + 1 < t.size() && isHan(t[i + 1]))) && i - v < 12) i++;
    size_t len = i - v;
    bool dotted = t.substr(v, len).find(0x00B7) != S::npos;
    if (!dotted) {
        // honorifics and words after the name are not part of it
        for (auto& h : honorifics())
            for (size_t k = v + 1; k + h.size() <= v + len; k++)
                if (matchAt(t, k, h)) { len = k - v; break; }
        // nor the next field's label when the space between was lost ("李雷　地址：" read as one)
        static const auto nextLabels = Ulist({"地址", "电话", "手机", "联系", "邮箱", "身份证", "收件", "收货", "备注", "性别", "年龄",
                                              "单位", "公司", "电邮", "微信", "账号", "卡号", "号码"});
        for (size_t k = v + 2; k < v + len; k++)
            for (auto& lb : nextLabels)
                if (matchAt(t, k, lb)) { len = std::min(len, k - v); break; }
        if (len > 4) {
            if (!strong) return 0;
            len = sur && sl == 2 ? 4 : 3;
        }
    }
    if (len < 2) return 0;
    if (i < t.size() && isMaskChar(t[i])) return 0;
    for (size_t k = v; k < v + len; k++) if (isMaskChar(t[k])) return 0;
    return (int)len;
}

int addressValue(const S& t, size_t v) {
    size_t i = v;
    while (i < t.size() && i - v < 80) {
        char32_t c = t[i];
        if (c == U'\n' || c == U',' || c == U';' || c == U'!' || c == U'?' || c == 0x3002 || c == U'|') break;
        i++;
    }
    while (i > v && isSpace(t[i - 1])) i--;
    return i - v >= 2 ? (int)(i - v) : 0;
}

void labelled(const S& t, const std::vector<S>& labels, int kind, bool needExplicit, std::vector<Span>& out) {
    for (const Hit& h : findAll(t, labels)) {
        bool expl = false;
        size_t v = afterLabel(t, h.e, &expl);
        if (needExplicit && !expl) continue;
        if (v >= t.size() || t[v] == U'\n') continue;
        int len = 0;
        switch (kind) {
            case K_ACCOUNT: {
                // no separator: the value must start right after the label ("手机138…", "QQ12345")
                if (!expl && v != h.e && !(v > h.e && isSpace(t[h.e]))) break;
                len = tokenValue(t, v, 3);
                break;
            }
            case K_SECRET: len = secretValue(t, v); break;
            case K_NAME: {
                bool strongLabel = false;
                for (auto& s2 : strongNameLabels()) if (s2 == t.substr(h.s, h.e - h.s)) strongLabel = true;
                if (!expl && v == h.e && !strongLabel) break;  // "联系人列表"
                len = nameValue(t, v, expl);
                break;
            }
            case K_ADDRESS: len = addressValue(t, v); break;
        }
        if (len > 0) out.push_back(Span{(int)v, (int)v + len, kind, expl ? 2 : 1});
    }
}

// --- other detectors ----------------------------------------------------------------------------

void emails(const S& t, std::vector<Span>& out) {
    auto local = [](char32_t c) { return isAsciiAlnum(c) || c == U'.' || c == U'_' || c == U'%' || c == U'+' || c == U'-'; };
    auto domain = [](char32_t c) { return isAsciiAlnum(c) || c == U'.' || c == U'-'; };
    for (size_t at = 0; at < t.size(); at++) {
        if (t[at] != U'@') continue;
        size_t s = at;
        while (s > 0 && local(t[s - 1])) s--;
        size_t e = at + 1;
        while (e < t.size() && domain(t[e])) e++;
        while (e > at + 1 && (t[e - 1] == U'.' || t[e - 1] == U'-')) e--;
        if (s == at || e == at + 1) continue;
        size_t dot = t.rfind(U'.', e - 1);
        if (dot == S::npos || dot <= at + 1) continue;
        size_t tld = e - dot - 1;
        bool letters = tld >= 2;
        for (size_t k = dot + 1; k < e; k++) if (!isAsciiAlpha(t[k])) letters = false;
        if (!letters) continue;
        out.push_back(Span{(int)s, (int)e, K_EMAIL, 3});
    }
}

void plates(const S& t, std::vector<Span>& out) {
    const S& prov = plateProvinces();
    auto plateChar = [](char32_t c) { return (c >= U'A' && c <= U'Z' && c != U'I') || isDigit(c); };
    for (size_t i = 0; i < t.size(); i++) {
        if (prov.find(t[i]) == S::npos) continue;
        size_t j = i + 1;
        while (j < t.size() && t[j] == U' ' && j - i < 3) j++;
        if (j >= t.size() || !(t[j] >= U'A' && t[j] <= U'Z' && t[j] != U'I' && t[j] != U'O')) continue;
        j++;
        size_t k = j;
        while (k < t.size() && (t[k] == U' ' || t[k] == 0x00B7 || t[k] == U'.' || t[k] == U'-') && k - j < 4) k++;
        size_t m = k;
        int digits = 0;
        while (m < t.size() && plateChar(t[m]) && m - k < 6) { if (isDigit(t[m])) digits++; m++; }
        size_t cnt = m - k;
        if (m < t.size() && cnt >= 4 && cnt <= 5) {
            static const S tail = U("挂学警港澳领使");
            if (tail.find(t[m]) != S::npos) { m++; cnt++; }
        }
        if (cnt < 5 || cnt > 6 || digits == 0) continue;
        if (m < t.size() && isAsciiAlnum(t[m])) continue;
        out.push_back(Span{(int)i, (int)m, K_PLATE, 2});
        i = m - 1;
    }
}

void ips(const S& t, std::vector<Span>& out) {
    const int n = (int)t.size();
    for (int i = 0; i < n; i++) {
        if (!isDigit(t[i]) || (i > 0 && (isAsciiAlnum(t[i - 1]) || t[i - 1] == U'.' || t[i - 1] == U'_'))) continue;
        int j = i, parts = 0;
        bool ok = true;
        int firstOctet = -1;
        while (parts < 4) {
            int v = 0, d = 0;
            while (j < n && isDigit(t[j]) && d < 4) { v = v * 10 + (t[j] - U'0'); j++; d++; }
            if (d == 0 || d > 3 || v > 255) { ok = false; break; }
            if (parts == 0) firstOctet = v;
            parts++;
            if (parts < 4) {
                if (j < n && t[j] == U'.' && j + 1 < n && isDigit(t[j + 1])) j++;
                else { ok = false; break; }
            }
        }
        if (!ok || parts != 4 || firstOctet == 0) continue;
        static const auto versionWords = Ulist({"版本", "version", "ver", "内核", "build", "固件"});
        if (containsAny(t, std::max(0, i - 8), i, versionWords)) continue;
        if (j < n && (isDigit(t[j]) || (t[j] == U'.' && j + 1 < n && isDigit(t[j + 1])) || isAsciiAlpha(t[j]))) continue;
        if (j < n && t[j] == U':' && j + 1 < n && isDigit(t[j + 1])) {  // port
            int k = j + 1;
            while (k < n && isDigit(t[k]) && k - j <= 5) k++;
            j = k;
        }
        out.push_back(Span{i, j, K_IP, 2});
        i = j;
    }
    // MAC address: six hex pairs with ':' or '-'
    auto hex = [](char32_t c) { return isDigit(c) || (c >= U'a' && c <= U'f') || (c >= U'A' && c <= U'F'); };
    for (int i = 0; i + 17 <= n; i++) {
        if (i > 0 && (hex(t[i - 1]) || t[i - 1] == U':')) continue;
        char32_t sep = t[i + 2];
        if (sep != U':' && sep != U'-') continue;
        bool ok = true;
        for (int g = 0; g < 6 && ok; g++) {
            int p = i + g * 3;
            ok = hex(t[p]) && hex(t[p + 1]) && (g == 5 || t[p + 2] == sep);
        }
        if (!ok || (i + 17 < n && hex(t[i + 17]))) continue;
        out.push_back(Span{i, i + 17, K_IP, 2});
        i += 16;
    }
}

void codes(const S& t, const std::vector<NumRun>& runs, std::vector<Span>& out) {
    auto hits = findAll(t, codeHints());
    if (hits.empty()) return;
    const int n = (int)t.size();
    struct Tok { int s, e; };
    std::vector<Tok> toks;
    for (int i = 0; i < n;) {
        if (!isAsciiAlnum(t[i])) { i++; continue; }
        int j = i;
        while (j < n && isAsciiAlnum(t[j])) j++;
        int len = j - i, dg = 0, al = 0;
        for (int k = i; k < j; k++) { if (isDigit(t[k])) dg++; else al++; }
        bool shape = len >= 4 && len <= 8 && dg > 0 && (al == 0 || dg >= 2);
        // not part of a long number, a time, an amount or a quantity
        for (auto& r : runs) if (r.digits.size() >= 9 && r.pos.front() <= i && r.pos.back() >= j - 1) shape = false;
        if (j < n && (t[j] == U':' || t[j] == U'.') && j + 1 < n && isDigit(t[j + 1])) shape = false;
        if (i > 0 && (t[i - 1] == U':' || t[i - 1] == U'.') && i >= 2 && isDigit(t[i - 2])) shape = false;
        if (i > 0 && (t[i - 1] == 0xA5 /*¥*/ || t[i - 1] == U'$' || t[i - 1] == 0xFFE5)) shape = false;
        if (i >= 2 && (t[i - 1] == U'-' || t[i - 1] == U'_') && isAsciiAlnum(t[i - 2])) shape = false;
        if (j + 1 < n && (t[j] == U'-' || t[j] == U'_') && isAsciiAlnum(t[j + 1])) shape = false;
        static const S units = U("年月日元块分秒次天个条位人%页张");
        if (j < n && units.find(t[j]) != S::npos) shape = false;
        if (shape) toks.push_back(Tok{i, j});
        i = j;
    }
    static const auto negative = Ulist({"错误", "无效", "已过期", "过期", "不正确", "失败", "有误"});
    static const auto yours = Ulist({"是您的", "为您的", "是你的", "为你的", "是本次", "is your", "为本次"});
    auto sentenceBreak = [](char32_t c) { return c == U'\n' || c == 0x3002 || c == U'!' || c == U'?' || c == U';'; };
    for (auto& h : hits) {
        if (containsAny(t, h.e, h.e + 3, negative)) continue;  // "校验码错误" talks about a code, shows none
        const Tok* pick = nullptr;
        // forward, within the sentence: "验证码：8392", "您的验证码为 492810"
        for (auto& tk : toks) {
            if (tk.s < (int)h.e || tk.s - (int)h.e > 30) continue;
            bool broken = false;
            for (int k = (int)h.e; k < tk.s; k++) if (sentenceBreak(t[k])) broken = true;
            if (!broken) pick = &tk;
            break;
        }
        // right after the hint ("验证码为 4928…") a 4-8 digit value is the code even when what
        // follows misreads as a decimal or a time (a line half cut off by the screen's edge)
        if (!pick) {
            int k = (int)h.e;
            while (k < n && k - (int)h.e < 3 && (isSpace(t[k]) || t[k] == U':' || t[k] == 0xFF1A || t[k] == 0x4E3A /*为*/ || t[k] == 0x662F /*是*/)) k++;
            int j = k;
            while (j < n && isDigit(t[j])) j++;
            if (j - k >= 4 && j - k <= 8 && (k == 0 || !isAsciiAlnum(t[k - 1]))) out.push_back(Span{k, j, K_CODE, 2});
        }
        // backward only in "8392 是您的验证码"
        if (!pick && containsAny(t, h.s >= 4 ? h.s - 4 : 0, h.s, yours)) {
            for (auto it = toks.rbegin(); it != toks.rend(); ++it) {
                if (it->e > (int)h.s || (int)h.s - it->e > 12) continue;
                bool broken = false;
                for (int k = it->e; k < (int)h.s; k++) if (sentenceBreak(t[k])) broken = true;
                if (!broken) pick = &*it;
                break;
            }
        }
        if (pick) out.push_back(Span{pick->s, pick->e, K_CODE, 2});
    }
}

bool isAdminChar(char32_t c) { return c == 0x7701 /*省*/ || c == 0x5E02 /*市*/ || c == 0x533A /*区*/ || c == 0x53BF /*县*/ || c == 0x65D7 /*旗*/ || c == 0x5DDE /*州*/; }

void addresses(const S& t, std::vector<Span>& out) {
    static const S roadChars = U("路街道巷弄里村镇乡");
    static const S unitChars = U("号室层楼栋幢座户铺");
    static const auto poi = Ulist({"大厦", "小区", "花园", "公寓", "广场", "中心", "大楼", "园区", "家园", "新村", "写字楼", "商场", "苑", "府", "塔", "单元"});
    static const auto provinces = Ulist({"北京", "上海", "天津", "重庆", "河北", "山西", "辽宁", "吉林", "黑龙江", "江苏", "浙江", "安徽",
                                         "福建", "江西", "山东", "河南", "湖北", "湖南", "广东", "海南", "四川", "贵州", "云南", "陕西", "甘肃",
                                         "青海", "台湾", "内蒙古", "广西", "西藏", "宁夏", "新疆", "香港", "澳门"});
    static const S stop = U("的是到从去往我你他她请写把给找");
    const int n = (int)t.size();
    static const S cnDigits = U("一二三四五六七八九十");
    int i = 0;
    while (i < n) {
        if (!isAdminChar(t[i]) || i < 2 || !isHan(t[i - 1]) || !isHan(t[i - 2])) { i++; continue; }
        // start: back over the place name (2-4 characters), at a province name when there is one
        int s = i - 1;
        while (s - 1 >= 0 && isHan(t[s - 1]) && i - (s - 1) <= 4 && stop.find(t[s - 1]) == S::npos) s--;
        for (int k = s; k < i; k++) {
            bool hit = false;
            for (auto& p : provinces) if (matchAt(t, k, p)) { s = k; hit = true; break; }
            if (hit) break;
        }
        // forward over the rest: it counts as an address once a numbered road / building / room shows up
        int j = i + 1, lastUnit = -1;
        bool unit = false;
        while (j < n && j - i < 70) {
            char32_t c = t[j];
            if (!(isHan(c) || isAsciiAlnum(c) || c == U'-' || c == U'#' || c == U' ' || c == 0x00B7)) break;
            if (c == U' ' && j + 1 < n && t[j + 1] == U' ') break;
            if (isHan(c) && stop.find(c) != S::npos) break;  // "…2号3层的…", "…区找…"
            bool numberedBefore = j > 0 && (isAsciiAlnum(t[j - 1]) || cnDigits.find(t[j - 1]) != S::npos);
            if (numberedBefore && (unitChars.find(c) != S::npos || roadChars.find(c) != S::npos)) {
                unit = true;
                lastUnit = j + 1;
            }
            j++;
        }
        if (unit && lastUnit > i) {
            out.push_back(Span{s, lastUnit, K_ADDRESS, 2});
            i = lastUnit;
        } else {
            i++;
        }
    }
    // "…小区3栋2单元501" without a division
    for (const Hit& h : findAll(t, poi)) {
        int j = (int)h.e;
        int k = j;
        while (k < n && (isAsciiAlnum(t[k]) || S(U("一二三四五六七八九十")).find(t[k]) != S::npos)) k++;
        if (k == j || k >= n || S(U("号栋幢座")).find(t[k]) == S::npos) continue;
        k++;
        if (k < n && t[k] == 0x697C /*楼*/) k++;
        int end = k;
        while (end < n && (isAsciiAlnum(t[end]) || t[end] == U'-' || S(U("一二三四五六七八九十单元室号")).find(t[end]) != S::npos)) end++;
        int s = (int)h.s;
        while (s - 1 >= 0 && isHan(t[s - 1]) && (int)h.s - (s - 1) <= 8 && stop.find(t[s - 1]) == S::npos) s--;
        out.push_back(Span{s, end, K_ADDRESS, 1});
    }
}

void namesNearNumbers(const S& t, std::vector<Span>& out) {
    std::vector<Span> nums;
    for (auto& s : out) if (s.kind == K_PHONE || s.kind == K_ID) nums.push_back(s);
    static const auto notNames = Ulist({"电话", "手机", "号码", "联系", "热线", "客服", "地址", "身份", "证件", "致电", "拨打", "来电", "座机", "传真", "微信", "账号", "姓名", "就行", "即可", "就是"});
    auto plausible = [&](int s, int e) {
        int len = e - s;
        if (len < 2 || len > 4) return false;
        size_t sl = 0;
        if (!isSurnameAt(t, s, &sl)) return false;
        if (nameStopChars().find(t[s]) != S::npos) return false;
        for (auto& w : notNames) if (S(t.begin() + s, t.begin() + e).find(w) != S::npos) return false;
        return true;
    };
    for (auto& num : nums) {
        // before: [name][spaces / ':' ] [number]
        int j = num.s - 1;
        int seps = 0;
        while (j >= 0 && (isSpace(t[j]) || t[j] == U':') && seps < 3) { j--; seps++; }
        int e = j + 1, s = e;
        while (s - 1 >= 0 && isHan(t[s - 1]) && e - (s - 1) <= 5) s--;
        bool boundedBefore = s == 0 || !isHan(t[s - 1]);
        if (boundedBefore && plausible(s, e)) out.push_back(Span{s, e, K_NAME, 1});
        // after: [number][spaces][name]
        int k = num.e;
        seps = 0;
        while (k < (int)t.size() && isSpace(t[k]) && seps < 2) { k++; seps++; }
        if (seps == 0) continue;
        int s2 = k, e2 = k;
        while (e2 < (int)t.size() && isHan(t[e2]) && e2 - s2 < 5) e2++;
        bool boundedAfter = e2 >= (int)t.size() || !isHan(t[e2]);
        if (boundedAfter && plausible(s2, e2)) out.push_back(Span{s2, e2, K_NAME, 1});
    }
}

void colloquialNames(const S& t, std::vector<Span>& out) {
    const int n = (int)t.size();
    // [name] + honorific: "王先生", "欧阳娜娜(女士)" is handled by labels
    for (const Hit& h : findAll(t, honorifics())) {
        int e = (int)h.s;
        int s = e;
        while (s - 1 >= 0 && isHan(t[s - 1]) && e - (s - 1) <= 3) s--;
        // the name is the surname-led tail of that run
        for (int k = s; k < e; k++) {
            size_t sl = 0;
            if (isSurnameAt(t, k, &sl) && nameStopChars().find(t[k]) == S::npos && e - k <= 3) {
                if (k > 0 && isMaskChar(t[k - 1])) break;
                out.push_back(Span{k, e, K_NAME, 1});
                break;
            }
        }
    }
    // cue + name + cue: "找苏晴签收", "交给李明代收"
    for (const Hit& h : findAll(t, nameCuesBefore())) {
        int s = (int)h.e;
        size_t sl = 0;
        if (s >= n || !isSurnameAt(t, s, &sl) || nameStopChars().find(t[s]) != S::npos) continue;
        for (int len = 2; len <= 3 && s + len <= n; len++) {
            bool han = true;
            for (int k = s; k < s + len; k++) if (!isHan(t[k])) han = false;
            if (!han) break;
            bool cue = false;
            for (auto& c : nameCuesAfter()) if (matchAt(t, s + len, c)) cue = true;
            if (cue) { out.push_back(Span{s, s + len, K_NAME, 1}); break; }
        }
    }
}

/** the user's words: ignoring case, spaces and punctuation; one character off allowed from 4 up */
void keywords(const S& t, const std::vector<S>& kws, std::vector<Span>& out) {
    if (kws.empty()) return;
    auto skip = [](char32_t c) { return isSpace(c) || (c < 0x80 && !isAsciiAlnum(c)) || (c >= 0x3000 && c <= 0x303F) || c == 0x00B7; };
    S comp;
    std::vector<int> map;
    for (int i = 0; i < (int)t.size(); i++) if (!skip(t[i])) { comp.push_back(lower(t[i])); map.push_back(i); }
    for (const S& raw : kws) {
        S k;
        for (char32_t c : normalizeForMatch(raw)) if (!skip(c)) k.push_back(lower(c));
        if (k.empty() || comp.size() < k.size() - (k.size() >= 4 ? 1 : 0)) continue;
        const int m = (int)k.size();
        std::vector<bool> covered(comp.size(), false);
        for (size_t p = comp.find(k); p != S::npos; p = comp.find(k, p + 1)) {
            out.push_back(Span{map[p], map[p + m - 1] + 1, K_KEYWORD, 3});
            for (int q = 0; q < m; q++) covered[p + q] = true;
        }
        if (m < 4) continue;
        // windows of length m-1 .. m+1 within edit distance 1
        for (int len = m - 1; len <= m + 1; len++) {
            for (int p = 0; p + len <= (int)comp.size(); p++) {
                bool overlap = false;
                for (int q = p; q < p + len; q++) if (covered[q]) { overlap = true; break; }
                if (overlap) continue;
                // bounded Levenshtein
                std::vector<int> prev(len + 1), cur(len + 1);
                for (int j = 0; j <= len; j++) prev[j] = j;
                for (int i = 1; i <= m; i++) {
                    cur[0] = i;
                    for (int j = 1; j <= len; j++)
                        cur[j] = std::min({prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (k[i - 1] == comp[p + j - 1] ? 0 : 1)});
                    std::swap(prev, cur);
                }
                if (prev[len] <= 1) {
                    out.push_back(Span{map[p], map[p + len - 1] + 1, K_KEYWORD, 2});
                    for (int q = 0; q < len; q++) covered[p + q] = true;
                }
            }
        }
    }
}

}  // namespace

std::vector<Span> findPii(const S& t, const std::vector<CharInfo>& info, const PiiOptions& o) {
    std::vector<Span> out;
    auto runs = numericRuns(t);
    for (auto& r : runs) numericTokens(t, r, info, out);
    emails(t, out);
    plates(t, out);
    ips(t, out);
    codes(t, runs, out);
    labelled(t, accountLabels(), K_ACCOUNT, false, out);
    if (o.orderNumbers) labelled(t, orderLabels(), K_ACCOUNT, false, out);
    labelled(t, nameLabels(), K_NAME, false, out);
    labelled(t, secretLabels(), K_SECRET, false, out);
    labelled(t, addressLabels(), K_ADDRESS, true, out);
    addresses(t, out);
    // WeChat internal ids need no label
    for (size_t i = 0; i + 9 <= t.size(); i++) {
        if (!matchAt(t, i, U"wxid_") || (i > 0 && isAsciiAlnum(t[i - 1]))) continue;
        size_t e = i + 5;
        while (e < t.size() && (isAsciiAlnum(t[e]) || t[e] == U'_' || t[e] == U'-')) e++;
        if (e - i >= 9) out.push_back(Span{(int)i, (int)e, K_ACCOUNT, 3});
    }
    namesNearNumbers(t, out);
    if (o.colloquialNames) colloquialNames(t, out);
    keywords(t, o.keywords, out);
    for (auto& s : out) { s.s = std::clamp(s.s, 0, (int)t.size()); s.e = std::clamp(s.e, s.s, (int)t.size()); }
    out.erase(std::remove_if(out.begin(), out.end(), [](const Span& s) { return s.e <= s.s; }), out.end());
    // overlapping spans become one; the more specific / trusted kind names it
    std::sort(out.begin(), out.end(), [](const Span& a, const Span& b) { return a.s != b.s ? a.s < b.s : a.e > b.e; });
    std::vector<Span> merged;
    for (auto& s : out) {
        if (!merged.empty() && s.s < merged.back().e) {
            Span& m = merged.back();
            if (s.strength > m.strength) { m.kind = s.kind; m.strength = s.strength; }
            m.e = std::max(m.e, s.e);
        } else merged.push_back(s);
    }
    return merged;
}

int trailingLabel(const S& t) {
    size_t e = t.size();
    while (e > 0 && (isSpace(t[e - 1]) || t[e - 1] == U':')) e--;
    if (e == 0) return -1;
    struct L { const std::vector<S>* list; int kind; };
    const L lists[] = {{&addressLabels(), K_ADDRESS}, {&nameLabels(), K_NAME}, {&secretLabels(), K_SECRET},
                       {&accountLabels(), K_ACCOUNT}, {&orderLabels(), K_ACCOUNT}, {&codeHints(), K_CODE}};
    for (auto& l : lists)
        for (auto& w : *l.list)
            if (e >= w.size() && matchAt(t, e - w.size(), w)) {
                // only a line that is just the label (with a short lead-in) looks elsewhere
                if (e - w.size() > 6) return -1;
                return l.kind;
            }
    return -1;
}

namespace { bool isAdminChar(char32_t c); }

Span leadingFragment(const S& t) {
    size_t i = 0;
    while (i < t.size() && isSpace(t[i])) i++;
    const size_t s0 = i;
    if (i < t.size() && isDigit(t[i])) {
        int digits = 0;
        size_t e = i;
        bool x = false;
        while (e < t.size()) {
            if (isDigit(t[e])) { digits++; e++; continue; }
            if ((t[e] == U'X' || t[e] == U'x') && digits >= 6 && (e + 1 >= t.size() || !isAsciiAlnum(t[e + 1]))) { x = true; e++; break; }
            if ((t[e] == U' ' || t[e] == U'-') && e + 1 < t.size() && isDigit(t[e + 1])) { e++; continue; }
            break;
        }
        bool decimal = e + 1 < t.size() && (t[e] == U'.' || t[e] == U':' || t[e] == U',') && isDigit(t[e + 1]);
        bool word = e < t.size() && (isAsciiAlpha(t[e]) || t[e] == U'_' || isMaskChar(t[e]));
        if (!decimal && !word && (digits >= 8 || (x && digits >= 6)))
            return Span{(int)s0, (int)e, (x || digits >= 13) ? K_ID : K_ACCOUNT, 1};
        return Span{0, 0, K_ACCOUNT, 0};
    }
    // "博云路2号3层，…": the numbered end of an address
    static const S units = U("路街道巷弄号室层楼栋幢座户");
    static const S cn = U("一二三四五六七八九十");
    int last = -1;
    for (size_t k = i; k < t.size() && k - i < 40; k++) {
        char32_t c = t[k];
        if (isBreakPunct(c) || c == U'\n') break;
        // a label or a full address (with its divisions) is not a cut-off tail: the other rules see it
        if (c == U':' || isAdminChar(c)) return Span{0, 0, K_ADDRESS, 0};
        if (units.find(c) != S::npos && k > i && (isAsciiAlnum(t[k - 1]) || cn.find(t[k - 1]) != S::npos)) last = (int)k + 1;
    }
    if (last > 0) return Span{(int)s0, last, K_ADDRESS, 1};
    return Span{0, 0, K_ADDRESS, 0};
}

Span leadingValue(const S& t, int kind) {
    // the next cell holding another label ("姓名" above "身份证号") is no value
    if (trailingLabel(t) >= 0) return Span{0, 0, kind, 0};
    size_t v = 0;
    while (v < t.size() && isSpace(t[v])) v++;
    int len = 0;
    switch (kind) {
        case K_ADDRESS: len = addressValue(t, v); break;
        case K_NAME: len = nameValue(t, v, true); break;
        case K_SECRET: len = secretValue(t, v); break;
        case K_ACCOUNT: len = tokenValue(t, v, 3); break;
        case K_CODE: {
            size_t e = v;
            while (e < t.size() && isAsciiAlnum(t[e])) e++;
            if (e - v >= 4 && e - v <= 8) len = (int)(e - v);
            break;
        }
    }
    return Span{(int)v, (int)v + len, kind, 2};
}

}  // namespace oc
