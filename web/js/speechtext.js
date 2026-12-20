// 給台灣腔語音模型（Breeze2）念的文字前處理：模型只認中文字和注音，
// 阿拉伯數字、% 等符號要先轉成中文，不然會被跳過。和 Android 版 SpeechText.kt 相同規則。
const DIGITS = "零一二三四五六七八九";
const UNITS = ["", "十", "百", "千"];
/** 「2」後面接這些字時念「兩」 */
const LIANG = "個位隻倍點種樣張台臺次天年週周小分秒公度杯件本";

/** 有英文字母：Breeze 念不出來，整句改用瀏覽器內建的聲音 */
export const hasLatin = (t) => /[A-Za-z]/.test(t);

function section(n) {
  let s = "", zero = false;
  for (let p = 3; p >= 0; p--) {
    const d = Math.floor(n / 10 ** p) % 10;
    if (d === 0) { if (s) zero = true; continue; }
    if (zero) { s += "零"; zero = false; }
    s += (d === 2 && p >= 2 ? "兩" : DIGITS[d]) + UNITS[p];
  }
  return s;
}

/** 整數念成中文（例如 1203 → 一千兩百零三；15 → 十五；20500 → 兩萬零五百） */
export function number(n) {
  if (n === 0) return "零";
  if (n < 0) return "負" + number(-n);
  const big = ["", "萬", "億", "兆"];
  const parts = [];
  let rest = n, i = 0, zeroGap = false;
  while (rest > 0 && i < big.length) {
    const sec = rest % 10000;
    rest = Math.floor(rest / 10000);
    if (sec > 0) {
      const s = (sec === 2 && i > 0 ? "兩" : section(sec)) + big[i];
      parts.unshift(zeroGap && parts.length ? s + "零" : s);
    }
    zeroGap = sec < 1000;
    i++;
  }
  const out = parts.join("");
  return out.startsWith("一十") ? out.slice(1) : out;
}

const digits = (s) => [...s].map((c) => (c >= "0" && c <= "9" ? DIGITS[+c] : c)).join("");

function readNum(s, next) {
  const dot = s.indexOf(".");
  const int = dot < 0 ? s : s.slice(0, dot);
  const frac = dot < 0 ? "" : "點" + digits(s.slice(dot + 1));
  // 電話、編號：0 開頭或太長就一個一個念
  if ((int.length > 1 && int.startsWith("0")) || int.length > 12) return digits(int) + frac;
  const n = parseInt(int, 10);
  return (n === 2 && !frac && next && LIANG.includes(next) ? "兩" : number(n)) + frac;
}

/** 把文字裡的數字、時間、百分比轉成中文 */
export function normalize(text) {
  let t = text
    .replace(/(\d{1,2})[:：](\d{2})/g, (_, h, m) => (+h === 2 ? "兩" : number(+h)) + "點" + (+m === 0 ? "" : number(+m) + "分"))
    .replace(/(\d+(?:\.\d+)?)\s*[%％]/g, (_, n) => "百分之" + readNum(n, null))
    .replaceAll("°C", "度").replaceAll("℃", "度").replaceAll("°", "度")
    .replace(/(\d)\s*[×xX]/g, "$1倍")
    .replaceAll("+", "加").replaceAll("&", "和").replaceAll("~", "到").replaceAll("～", "到");
  const src = t;
  t = src.replace(/\d+(?:\.\d+)?/g, (m, i) => {
    const end = i + m.length;
    const next = src[end] !== " " ? src[end] : src[end + 1];
    const prev = src[i - 1] !== " " ? src[i - 1] : src[i - 2];
    return readNum(m, prev === "第" ? null : next);
  });
  return t.replace(/(?<=[\u4e00-\u9fff])\s+(?=[\u4e00-\u9fff])/g, "");
}
