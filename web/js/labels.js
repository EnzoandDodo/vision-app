// COCO 80 類中文名稱與顏色（和 Android 版 Labels.kt 相同）
export const NAMES = [
  "人", "腳踏車", "汽車", "機車", "飛機", "公車", "火車", "卡車", "船", "紅綠燈",
  "消防栓", "停止標誌", "停車收費器", "長椅", "鳥", "貓", "狗", "馬", "羊", "牛",
  "大象", "熊", "斑馬", "長頸鹿", "背包", "雨傘", "手提包", "領帶", "行李箱", "飛盤",
  "滑雪板", "單板滑雪板", "球", "風箏", "球棒", "棒球手套", "滑板", "衝浪板", "網球拍", "瓶子",
  "酒杯", "杯子", "叉子", "刀", "湯匙", "碗", "香蕉", "蘋果", "三明治", "柳橙",
  "花椰菜", "紅蘿蔔", "熱狗", "披薩", "甜甜圈", "蛋糕", "椅子", "沙發", "盆栽", "床",
  "餐桌", "馬桶", "電視", "筆電", "滑鼠", "遙控器", "鍵盤", "手機", "微波爐", "烤箱",
  "烤麵包機", "水槽", "冰箱", "書", "時鐘", "花瓶", "剪刀", "泰迪熊", "吹風機", "牙刷",
];
export const PERSON = 0, CAT = 15, DOG = 16, FORK = 42, KNIFE = 43, SPOON = 44, SCISSORS = 76;

/** 自訂物品（YOLOE 詞彙表），類別編號從 1000 開始 */
export const Vocab = {
  BASE: 1000,
  MAX_SELECTED: 16,
  DIM: 512,
  DEFAULT: ["鑰匙", "眼鏡", "錢包", "手錶", "藥罐"],
  names: [],
  prompts: [],
  vectors: new Float32Array(0),
  isCustom: (cls) => cls >= 1000,
  nameOf(cls) { return this.names[cls - this.BASE] ?? "自訂物品"; },
  async load(fetchText, fetchBin) {
    if (this.names.length) return;
    const txt = await fetchText("custom_vocab.txt");
    for (const line of txt.split("\n")) {
      if (!line.includes("|")) continue;
      const i = line.indexOf("|");
      this.names.push(line.slice(0, i).trim());
      this.prompts.push(line.slice(i + 1).trim());
    }
    const bin = await fetchBin("custom_vocab.bin");
    if (bin.byteLength !== this.names.length * this.DIM * 4) throw new Error("custom_vocab.bin 大小不符");
    this.vectors = new Float32Array(bin);
  },
  selected() {
    let saved = null;
    try { saved = JSON.parse(localStorage.getItem("custom_selected")); } catch { /* 用預設 */ }
    const list = Array.isArray(saved) ? saved : this.DEFAULT;
    return [...new Set(list.map((n) => this.names.indexOf(n)).filter((i) => i >= 0))].slice(0, this.MAX_SELECTED);
  },
  setSelected(indices) {
    const list = [...new Set(indices)].slice(0, this.MAX_SELECTED).map((i) => this.names[i]).filter(Boolean);
    localStorage.setItem("custom_selected", JSON.stringify(list));
  },
};

export function labelName(cls) {
  return Vocab.isCustom(cls) ? Vocab.nameOf(cls) : NAMES[cls];
}

export function labelColor(cls) {
  if (Vocab.isCustom(cls)) return "rgb(191,90,242)";   // 紫：自訂物品
  switch (cls) {
    case KNIFE: case SCISSORS: return "rgb(255,59,48)";  // 紅：危險物品
    case FORK: case SPOON: return "rgb(255,149,0)";      // 橘：餐具
    case CAT: return "rgb(52,199,89)";                   // 綠：貓
    case DOG: return "rgb(0,122,255)";                   // 藍：狗
    case PERSON: return "rgb(255,214,10)";               // 黃：人
    default: return "rgb(170,170,170)";
  }
}

export const FACE_COLORS = {
  KNOWN: "rgb(48,209,88)", STRANGER: "rgb(255,69,58)", PENDING: "rgb(142,142,147)", ENROLLING: "rgb(10,132,255)",
};

export function faceText(f) {
  switch (f.state) {
    case "KNOWN": return `${f.name} ${Math.round(f.similarity * 100)}%`;
    case "STRANGER": return "陌生人";
    case "PENDING": return "辨識中…";
    default: return "登記中";
  }
}
