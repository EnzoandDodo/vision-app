// 節日問候：今天是哪個節日（台灣常見的，和 Android 版 Holidays.kt 相同）。
// 農曆節日（春節、元宵、端午、中秋）用查表（2025～2030），之後的年份要再加。店家也可以自己加一天（店慶、週年慶）。

const CNY = { 2025: "01-29", 2026: "02-17", 2027: "02-06", 2028: "01-26", 2029: "02-13", 2030: "02-03" };
const LANTERN = { 2025: "02-12", 2026: "03-03", 2027: "02-20", 2028: "02-09", 2029: "02-27", 2030: "02-17" };
const DRAGON = { 2025: "05-31", 2026: "06-19", 2027: "06-09", 2028: "05-28", 2029: "06-16", 2030: "06-05" };
const MOON = { 2025: "10-06", 2026: "09-25", 2027: "09-15", 2028: "10-03", 2029: "09-22", 2030: "09-12" };

const H = (key, emoji, zh, en, ja, ko, wish) => ({ key, emoji, zh, en, ja, ko, wish });
const NEW_YEAR = H("newyear", "🎉", "新年快樂", "Happy New Year!", "あけましておめでとうございます。", "새해 복 많이 받으세요!", "祝您新年快樂");
const SPRING = H("spring", "🧧", "新年快樂，恭喜發財", "Happy Lunar New Year!", "旧正月おめでとうございます。", "설날 복 많이 받으세요!", "祝您新年快樂，恭喜發財");
const LANTERN_H = H("lantern", "🏮", "元宵節快樂", "Happy Lantern Festival!", "元宵節おめでとうございます。", "정월대보름 잘 보내세요!", "祝您元宵節快樂");
const VALENTINE = H("valentine", "💝", "情人節快樂", "Happy Valentine's Day!", "ハッピーバレンタイン！", "해피 발렌타인데이!", "祝您情人節快樂");
const CHILDREN = H("children", "🎈", "兒童節快樂", "Happy Children's Day!", "子どもの日おめでとうございます。", "어린이날 축하해요!", "祝您兒童節快樂");
const MOTHER = H("mother", "💐", "母親節快樂", "Happy Mother's Day!", "母の日おめでとうございます。", "어머니날 축하드려요!", "祝您母親節快樂");
const DRAGON_H = H("dragon", "🐉", "端午節快樂", "Happy Dragon Boat Festival!", "端午節おめでとうございます。", "단오 잘 보내세요!", "祝您端午節快樂");
const FATHER = H("father", "👔", "父親節快樂", "Happy Father's Day!", "父の日おめでとうございます。", "아버지날 축하드려요!", "祝您父親節快樂");
const MOON_H = H("moon", "🥮", "中秋節快樂", "Happy Mid-Autumn Festival!", "中秋節おめでとうございます。", "즐거운 추석 보내세요!", "祝您中秋節快樂，闔家團圓");
const XMAS = H("xmas", "🎄", "聖誕快樂", "Merry Christmas!", "メリークリスマス！", "메리 크리스마스!", "祝您聖誕快樂");
const NYE = H("nye", "🎆", "新年快樂，跨年愉快", "Happy New Year's Eve!", "良いお年を！", "즐거운 연말 보내세요!", "祝您跨年愉快，新年快樂");

const pad = (n) => String(n).padStart(2, "0");

/** 這個節日用某個語言怎麼說 */
export const helloOf = (h, lang) => h[lang] || h.zh;

/** 「MM-dd」那天到 d 差幾天（同一年） */
function diffDays(d, start) {
  if (!start) return null;
  const [m, day] = start.split("-").map(Number);
  const s = new Date(d.getFullYear(), m - 1, day), t = new Date(d.getFullYear(), d.getMonth(), d.getDate());
  return Math.round((t - s) / 86400000);
}
const inRange = (d, start, from, to) => { const x = diffDays(d, start); return x !== null && x >= from && x <= to; };

/** 今天的節日（沒有是 null）。customDate：店家自己加的「MM-dd」，customText：那天要說的中文 */
export function holidayOf(t = Date.now(), customDate = "", customText = "") {
  const d = new Date(t), md = `${pad(d.getMonth() + 1)}-${pad(d.getDate())}`, y = d.getFullYear();
  const ct = (customText || "").trim();
  if (customDate && customDate.length === 5 && ct && md === customDate)
    return H("custom", "🎊", ct, "Thank you for celebrating with us!", "本日は特別な日です。ご来店ありがとうございます。", "오늘은 특별한 날입니다. 방문해 주셔서 감사합니다!", ct);
  if (inRange(d, CNY[y], -1, 4)) return SPRING;          // 除夕到初五
  if (inRange(d, LANTERN[y], 0, 0)) return LANTERN_H;
  if (inRange(d, DRAGON[y], 0, 0)) return DRAGON_H;
  if (inRange(d, MOON[y], 0, 0)) return MOON_H;
  if (d.getMonth() === 4 && d.getDay() === 0 && d.getDate() >= 8 && d.getDate() <= 14) return MOTHER;   // 五月第二個星期日
  return { "01-01": NEW_YEAR, "02-14": VALENTINE, "04-04": CHILDREN, "08-08": FATHER, "12-24": XMAS, "12-25": XMAS, "12-31": NYE }[md] || null;
}

/** 「12/25」「1225」「12-25」「12月25日」→「12-25」；空白回傳空字串；看不懂 null */
export function parseHolidayDate(text) {
  const t = (text || "").trim().replace(/[日號]$/, "");
  if (!t) return "";
  const m = t.match(/^(\d{1,2})\D+(\d{1,2})$/) || t.match(/^(\d{2})(\d{2})$/);
  if (!m) return null;
  const mo = +m[1], d = +m[2];
  return mo >= 1 && mo <= 12 && d >= 1 && d <= 31 ? `${pad(mo)}-${pad(d)}` : null;
}
