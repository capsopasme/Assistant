// Host unit tests for the detectors (run in CI). Each case: text as the recognizer produced it
// (spaces dropped, full-width punctuation, soft-wrapped lines already joined), what must be
// masked and what must stay readable.
#include <cstdio>
#include <string>
#include <vector>

#include "../core/pii.h"
#include "../core/text.h"

using namespace oc;

struct Case {
    const char* text;
    std::vector<const char*> masked;  // each must lie inside one span
    std::vector<const char*> clear;   // none of these characters may be inside a span
    std::vector<const char*> keywords = {};
};

static int failures = 0;

static void check(const Case& c) {
    std::u32string raw = fromUtf8(c.text);
    std::u32string t = normalizeForMatch(raw);
    PiiOptions o;
    for (auto k : c.keywords) o.keywords.push_back(fromUtf8(k));
    auto spans = findPii(t, {}, o);
    auto inSpan = [&](size_t s, size_t e) {
        for (auto& sp : spans) if ((size_t)sp.s <= s && e <= (size_t)sp.e) return true;
        return false;
    };
    auto touches = [&](size_t s, size_t e) {
        for (auto& sp : spans) if ((size_t)sp.s < e && s < (size_t)sp.e) return true;
        return false;
    };
    std::string got;
    for (auto& sp : spans) got += "[" + toUtf8(raw.substr(sp.s, sp.e - sp.s)) + "|" + kindName(sp.kind) + "] ";
    for (auto m : c.masked) {
        std::u32string w = fromUtf8(m);
        size_t p = raw.find(w);
        if (p == std::u32string::npos) { std::printf("BAD CASE: '%s' not in '%s'\n", m, c.text); failures++; continue; }
        if (!inSpan(p, p + w.size())) { std::printf("MISS  %-40s want [%s]  got %s\n", c.text, m, got.c_str()); failures++; }
    }
    for (auto m : c.clear) {
        std::u32string w = fromUtf8(m);
        size_t p = raw.find(w);
        if (p == std::u32string::npos) { std::printf("BAD CASE: '%s' not in '%s'\n", m, c.text); failures++; continue; }
        if (touches(p, p + w.size())) { std::printf("FALSE %-40s keep [%s]  got %s\n", c.text, m, got.c_str()); failures++; }
    }
}

int main() {
    // checks
    if (!luhn(U"6222021001112221") || luhn(U"6222021001112228")) { std::puts("luhn"); failures++; }
    if (!idChecksum(U"11010519900307232X") || idChecksum(U"110105199003072319")) { std::puts("id checksum"); failures++; }
    // one-character repair: a birth-date digit misread (month 13), the recognizer's runner-up is
    // the right one; and a check character whose runner-up is a small x
    {
        auto idSpan = [](const std::u32string& t, int pos, char32_t alt) {
            std::vector<CharInfo> info(t.size());
            info[pos].conf = 0.4f;
            info[pos].alt = alt;
            for (auto& sp : findPii(t, info, PiiOptions{})) if (sp.kind == K_ID && sp.s == 0 && sp.e == (int)t.size()) return true;
            return false;
        };
        if (!idSpan(U"11010519901307232X", 10, U'0')) { std::puts("id repair: date digit"); failures++; }
        if (!idSpan(U"110105199003072321", 17, U'x')) { std::puts("id repair: small x"); failures++; }
    }

    std::vector<Case> cases = {
        // test.html, section 1-2 (as recognized on the phone and in Chrome)
        {"手机：13812345678", {"13812345678"}, {"手机"}},
        {"微信：wxid_edge9988", {"wxid_edge9988"}, {"微信"}},
        {"模拟付款码(Code 128B 一维条形码)", {}, {"128B", "Code"}},
        {"极窄字符挤压：确认手机11111111111是否已绑定", {"11111111111"}, {"是否已绑定", "极窄字符"}},
        {"极宽字符拉伸：核对卡号6222888800008888是否正确", {"6222888800008888"}, {"是否正确"}},
        {"单行三目标拆分：林更新13611112222110105199003072311", {"林更新", "13611112222", "110105199003072311"}, {"单行三目标拆分"}},
        {"单行三目标拆分：林更新 13611112222 110105199003072311", {"林更新", "13611112222", "110105199003072311"}, {"拆分"}},
        {"超小字号(10px)：紧急联系人：张无忌电话：13912345678身份证：11010519900307232X", {"张无忌", "13912345678", "11010519900307232X"}, {"超小字号", "紧急联系人"}},
        {"大字号：13700009999", {"13700009999"}, {"大字号"}},
        {"内部代号：深蓝计划-709/接头地点：星巴克臻选店", {"深蓝计划", "星巴克臻选店"}, {"内部代号", "接头地点"}, {"深蓝计划", "星巴克臻选店"}},
        {"内部代号：深兰计划-709", {"深兰计划"}, {"内部代号"}, {"深蓝计划"}},  // one character off
        // section 3
        {"手机变体：+86139-8765-4321/13500135000", {"+86139-8765-4321", "13500135000"}, {"手机变体"}},
        {"手机变体：+86 139-8765-4321 / 135 0013 5000", {"+86 139-8765-4321", "135 0013 5000"}, {}},
        {"座机号码：010-88886666/(021)62345678", {"010-88886666", "(021)62345678"}, {"座机号码"}},
        {"座机号码：010-88886666 / (021) 62345678", {"010-88886666", "(021) 62345678"}, {}},
        {"身份证X尾号：11010519900307232X（小写：11010519900307232x)", {"11010519900307232X", "11010519900307232x"}, {"身份证X尾号"}},
        {"银行卡空格：6222021001112221", {"6222021001112221"}, {"银行卡空格"}},
        {"银行卡空格：6222 0210 0111 2221", {"6222 0210 0111 2221"}, {}},
        {"邮箱与车牌：zhangsan.dev_2026@example.com/京A88888/粵B·D12345", {"zhangsan.dev_2026@example.com", "京A88888", "粵B·D12345"}, {"邮箱与车牌"}},
        {"粤B • D12345", {"粤B • D12345"}, {}},
        {"内网IP端口：192.168.1.105:8080", {"192.168.1.105:8080"}, {"内网"}},
        {"无冒号/后缀：联系人:欧阳娜娜(女士)户名王小明", {"欧阳娜娜", "王小明"}, {"无冒号", "女士"}},
        {"无冒号/后缀：联系人: 欧阳娜娜(女士) ｜ 户名 王小明", {"欧阳娜娜", "王小明"}, {"女士"}},
        {"跨行地址标签：", {}, {"标签"}},
        {"广东省深圳市南山区科技园南区高新南一道9号创维大厦A座1208室", {"广东省深圳市南山区科技园南区高新南一道9号创维大厦A座1208室"}, {}},
        {"前置验证码：8392是您的登录验证码，如非本人操作请忽略。", {"8392"}, {"如非本人操作请忽略"}},
        {"后置验证码：【XX科技】您的验证码为492810，5分钟内有效。", {"492810"}, {"XX科技", "5分钟"}},
        {"账密凭据：账号：admin_user01 密码：P@sswOrd!99", {"admin_user01", "P@sswOrd!99"}, {"账密凭据"}},
        // section 4 (bubbles, wraps joined)
        {"@陈默下午两点腾讯会议，会议号：892-451-039，入会密码6688，别迟到。", {"6688"}, {"892-451-039", "陈默", "别迟到"}},
        {"我先把合同寄过去，你直接写收件地址：上海市浦东新区张江高科技园区博云路2号3层，找苏晴签收，电话填我18621998877就行。",
         {"上海市浦东新区张江高科技园区博云路2号3层", "苏晴", "18621998877"}, {"我先把合同寄过去", "就行", "电话填我"}},
        {"收到！顺便把你身份证号发我一下，我这边做个访客登记。", {}, {"身份证号发我一下", "访客登记"}},
        {"310115199208154425", {"310115199208154425"}, {}},
        {"OK，我微信号是suqing_sh2026，转账¥1,250.00已收，门禁密码#4829#", {"suqing_sh2026", "#4829#"}, {"1,250.00", "转账"}},
        // section 5
        {"取餐码：#408", {}, {"#408"}},
        {"商家电话：010-64789900", {"010-64789900"}, {}},
        {"配送地址：北京市朝阳区望京SOHO塔1 B座 1803室", {"北京市朝阳区望京SOHO塔1 B座 1803室"}, {"配送地址"}},
        {"收货人(已脱敏应跳过)：周*(先生) 138****9900", {}, {"周", "138", "9900"}},
        {"配送骑手(明文应打码)：王建国 15900112233", {"王建国", "15900112233"}, {"配送骑手"}},
        {"订单号码(非Luhn卡号)：4829 1039 4820 1192", {"4829 1039 4820 1192"}, {"订单号码"}},
        {"下单时间：2026-12-02 12:15:33", {}, {"2026-12-02", "12:15:33"}},
        // section 6: nothing may be masked
        {"已脱敏数据：138****5678 / 110105********2311 / 张*远", {}, {"138", "5678", "110105", "2311", "张", "远"}},
        {"版本号(防误判IP)：当前版本 v2.3.0.15，内核 5.15.148", {}, {"2.3.0.15", "5.15.148"}},
        {"金额与时间：实付 199.99 元，2026-12-02 14:30:00", {}, {"199.99", "2026-12-02", "14:30:00"}},
        {"普通商品编号：SKU-99887766 / 会议号 892-451-039", {}, {"99887766", "892-451-039"}},
        {"校验码错误假号：110105199003072319 / 6222021001112228", {}, {"110105199003072319", "6222021001112228"}},
        {"空泛提示文案：请填写您的详细地址与收件人姓名以便发货", {}, {"详细地址与收件人姓名以便发货"}},
        // more
        {"张先生，您的快递已到", {"张"}, {"您的快递已到"}},
        {"收件人：阿依古丽·买买提 13800138000", {"阿依古丽·买买提", "13800138000"}, {}},
        {"联系人列表", {}, {"联系人列表"}},
        {"忘记密码？", {}, {"忘记密码"}},
        {"2,345,678 次播放", {}, {"2,345,678"}},
        {"Email: john.smith+tag@mail.example.co.uk", {"john.smith+tag@mail.example.co.uk"}, {}},
        {"卡号 **** **** **** 1234", {}, {"1234"}},
        {"【顺丰速运】您的取件码为 A3K9，请凭码取件", {"A3K9"}, {"顺丰速运", "请凭码取件"}},
        {"MAC 地址 3C:22:FB:1A:0B:9E", {"3C:22:FB:1A:0B:9E"}, {}},
        {"QQ：123456789", {"123456789"}, {}},
        {"支付宝账号：138****0000", {}, {"138", "0000"}},
        {"家住幸福小区3栋2单元501", {"幸福小区3栋2单元501"}, {}},
        {"北京市朝阳区建国路88号", {"北京市朝阳区建国路88号"}, {}},
        {"我在北京市朝阳区上班", {}, {"北京市朝阳区"}},
    };
    for (auto& c : cases) check(c);
    std::printf("%zu cases, %d failures\n", cases.size(), failures);
    return failures == 0 ? 0 : 1;
}
