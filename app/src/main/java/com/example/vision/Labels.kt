package com.example.vision

import android.graphics.Color

/** COCO 80 類，順序必須和 YOLO 模型輸出一致。 */
object Labels {
    val NAMES = arrayOf(
        "人", "腳踏車", "汽車", "機車", "飛機", "公車", "火車", "卡車", "船", "紅綠燈",
        "消防栓", "停止標誌", "停車收費器", "長椅", "鳥", "貓", "狗", "馬", "羊", "牛",
        "大象", "熊", "斑馬", "長頸鹿", "背包", "雨傘", "手提包", "領帶", "行李箱", "飛盤",
        "滑雪板", "單板滑雪板", "球", "風箏", "球棒", "棒球手套", "滑板", "衝浪板", "網球拍", "瓶子",
        "酒杯", "杯子", "叉子", "刀", "湯匙", "碗", "香蕉", "蘋果", "三明治", "柳橙",
        "花椰菜", "紅蘿蔔", "熱狗", "披薩", "甜甜圈", "蛋糕", "椅子", "沙發", "盆栽", "床",
        "餐桌", "馬桶", "電視", "筆電", "滑鼠", "遙控器", "鍵盤", "手機", "微波爐", "烤箱",
        "烤麵包機", "水槽", "冰箱", "書", "時鐘", "花瓶", "剪刀", "泰迪熊", "吹風機", "牙刷",
    )

    const val PERSON = 0
    const val CAT = 15
    const val DOG = 16
    const val FORK = 42
    const val KNIFE = 43
    const val SPOON = 44
    const val SCISSORS = 76

    /** 類別名稱（含自訂物品） */
    fun name(cls: Int): String = if (CustomVocab.isCustom(cls)) CustomVocab.nameOf(cls) else NAMES[cls]

    /** 重點類別用醒目顏色，其他用灰色。 */
    fun color(cls: Int): Int = when {
        CustomVocab.isCustom(cls) -> Color.rgb(191, 90, 242)  // 紫：自訂物品
        else -> builtinColor(cls)
    }

    private fun builtinColor(cls: Int): Int = when (cls) {
        KNIFE, SCISSORS -> Color.rgb(255, 59, 48)      // 紅：危險物品
        FORK, SPOON -> Color.rgb(255, 149, 0)          // 橘：餐具
        CAT -> Color.rgb(52, 199, 89)                  // 綠：貓
        DOG -> Color.rgb(0, 122, 255)                  // 藍：狗
        PERSON -> Color.rgb(255, 214, 10)              // 黃：人
        else -> Color.rgb(170, 170, 170)
    }
}
