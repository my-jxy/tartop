package com.wangzan101.mika.channel

/**
 * 敏感应用禁区名单（壳内只读展示）。闸门正本在 Go 侧 auth.go 的
 * sensitivePackages；此处为同表镜像，改名单时两处同步。
 * 口径（2026-12-14 产品决定）：只禁银行类与支付/金融类，微信、12306、政务类放行。
 */
object SensitiveApps {

    data class Entry(val pkg: String, val name: String, val group: String)

    val entries: List<Entry> = listOf(
        // 支付/金融
        Entry("com.eg.android.AlipayGphone", "支付宝", "支付/金融"),
        Entry("com.unionpay", "云闪付", "支付/金融"),
        Entry("com.jd.jrapp", "京东金融", "支付/金融"),
        Entry("com.suning.mobile.ebuy", "苏宁易购（含苏宁金融）", "支付/金融"),
        // 银行
        Entry("com.icbc", "中国工商银行", "银行"),
        Entry("com.chinamobile.ccb", "中国建设银行", "银行"),
        Entry("com.android.bankabc", "中国农业银行", "银行"),
        Entry("com.boc.bocsoft.bocmbci", "中国银行", "银行"),
        Entry("com.bankcomm.Bankcomm", "交通银行", "银行"),
        Entry("com.cmbchina.ccd.pluto.cmbActivity", "招商银行", "银行"),
        Entry("cmb.pb", "招商银行", "银行"),
        Entry("com.psbc.mobile", "中国邮政储蓄银行", "银行"),
        Entry("com.cib.cibmb", "兴业银行", "银行"),
        Entry("com.spdb.mobilebank", "浦发银行", "银行"),
        Entry("com.citicbank.mobile", "中信银行", "银行"),
        Entry("com.cebbank.mobile", "中国光大银行", "银行"),
        Entry("com.hxb.mobile", "华夏银行", "银行"),
        Entry("com.pingan.bank", "平安银行", "银行"),
        Entry("com.cmbc.mobile", "中国民生银行", "银行"),
        Entry("com.gdb.mobile", "广发银行", "银行"),
        Entry("com.bankofbeijing.mobile", "北京银行", "银行"),
        Entry("com.shbank.mobile", "上海银行", "银行"),
        // 厂商设置/安全中心别名（设置类敏感面在各厂商 ROM 上的实际前台包）
        Entry("com.miui.securitycenter", "小米安全中心", "系统设置"),
        Entry("com.coloros.safecenter", "OPPO 安全中心", "系统设置"),
        Entry("com.huawei.systemmanager", "华为手机管家", "系统设置"),
    )
}
