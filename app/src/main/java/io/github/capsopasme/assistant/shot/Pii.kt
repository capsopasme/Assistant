package io.github.capsopasme.assistant.shot

import io.github.capsopasme.assistant.ocr.Box

/**
 * What a mask covers. Finding them happens in the native core (cpp/core/pii.cpp, codes.cpp,
 * masker.cpp), where the same code is tested on rendered screenshots in CI; the order here matches
 * the native kind numbers.
 */
object Pii {
    enum class Kind(val label: String) {
        PHONE("手机号"), LANDLINE("电话"), ID("证件号"), BANK("银行卡号"), EMAIL("邮箱"), PLATE("车牌"),
        IP("IP 地址"), CODE("验证码"), NAME("姓名"), ADDRESS("地址"), ACCOUNT("账号 / 单号"), SECRET("密码"),
        KEYWORD("关键词"), QR("二维码 / 条码"), MANUAL("手动"),
    }

    fun kind(native: Int): Kind = Kind.entries.getOrElse(native) { Kind.MANUAL }

    fun clamp(b: Box, w: Int, h: Int) = Box(b.l.coerceIn(0, w), b.t.coerceIn(0, h), b.r.coerceIn(0, w), b.b.coerceIn(0, h))
}
