/**
 * 农历 / 节气 / 节日工具。
 *
 * 只做「公历日期 → 农历展示文案」的纯函数，不读写时钟、不碰时区（日期由调用方给出本地年月日）。
 * 农历数据表覆盖 1900-2100；1900-01-31 之前返回 null，调用方按「无农历」降级。
 *
 * 节气按太阳视黄经计算（黄经为 15° 整数倍的时刻），再换算成北京时间日期；
 * 精度对日历展示足够（误差远小于 1 天），与安卓端 `LunarCalendar.kt` 保持同一套公式与数据表。
 */

/** 农历 1900-2100 年闰月/大小月信息表（一年一个 17 位整数）。 */
const LUNAR_INFO: readonly number[] = [
  0x04bd8, 0x04ae0, 0x0a570, 0x054d5, 0x0d260, 0x0d950, 0x16554, 0x056a0, 0x09ad0, 0x055d2, // 1900-1909
  0x04ae0, 0x0a5b6, 0x0a4d0, 0x0d250, 0x1d255, 0x0b540, 0x0d6a0, 0x0ada2, 0x095b0, 0x14977, // 1910-1919
  0x04970, 0x0a4b0, 0x0b4b5, 0x06a50, 0x06d40, 0x1ab54, 0x02b60, 0x09570, 0x052f2, 0x04970, // 1920-1929
  0x06566, 0x0d4a0, 0x0ea50, 0x06e95, 0x05ad0, 0x02b60, 0x186e3, 0x092e0, 0x1c8d7, 0x0c950, // 1930-1939
  0x0d4a0, 0x1d8a6, 0x0b550, 0x056a0, 0x1a5b4, 0x025d0, 0x092d0, 0x0d2b2, 0x0a950, 0x0b557, // 1940-1949
  0x06ca0, 0x0b550, 0x15355, 0x04da0, 0x0a5b0, 0x14573, 0x052b0, 0x0a9a8, 0x0e950, 0x06aa0, // 1950-1959
  0x0aea6, 0x0ab50, 0x04b60, 0x0aae4, 0x0a570, 0x05260, 0x0f263, 0x0d950, 0x05b57, 0x056a0, // 1960-1969
  0x096d0, 0x04dd5, 0x04ad0, 0x0a4d0, 0x0d4d4, 0x0d250, 0x0d558, 0x0b540, 0x0b6a0, 0x195a6, // 1970-1979
  0x095b0, 0x049b0, 0x0a974, 0x0a4b0, 0x0b27a, 0x06a50, 0x06d40, 0x0af46, 0x0ab60, 0x09570, // 1980-1989
  0x04af5, 0x04970, 0x064b0, 0x074a3, 0x0ea50, 0x06b58, 0x055c0, 0x0ab60, 0x096d5, 0x092e0, // 1990-1999
  0x0c960, 0x0d954, 0x0d4a0, 0x0da50, 0x07552, 0x056a0, 0x0abb7, 0x025d0, 0x092d0, 0x0cab5, // 2000-2009
  0x0a950, 0x0b4a0, 0x0baa4, 0x0ad50, 0x055d9, 0x04ba0, 0x0a5b0, 0x15176, 0x052b0, 0x0a930, // 2010-2019
  0x07954, 0x06aa0, 0x0ad50, 0x05b52, 0x04b60, 0x0a6e6, 0x0a4e0, 0x0d260, 0x0ea65, 0x0d530, // 2020-2029
  0x05aa0, 0x076a3, 0x096d0, 0x04afb, 0x04ad0, 0x0a4d0, 0x1d0b6, 0x0d250, 0x0d520, 0x0dd45, // 2030-2039
  0x0b5a0, 0x056d0, 0x055b2, 0x049b0, 0x0a577, 0x0a4b0, 0x0aa50, 0x1b255, 0x06d20, 0x0ada0, // 2040-2049
  0x14b63, 0x09370, 0x049f8, 0x04970, 0x064b0, 0x168a6, 0x0ea50, 0x06b20, 0x1a6c4, 0x0aae0, // 2050-2059
  0x0a2e0, 0x0d2e3, 0x0c960, 0x0d557, 0x0d4a0, 0x0da50, 0x05d55, 0x056a0, 0x0a6d0, 0x055d4, // 2060-2069
  0x052d0, 0x0a9b8, 0x0a950, 0x0b4a0, 0x0b6a6, 0x0ad50, 0x055a0, 0x0aba4, 0x0a5b0, 0x052b0, // 2070-2079
  0x0b273, 0x06930, 0x07337, 0x06aa0, 0x0ad50, 0x14b55, 0x04b60, 0x0a570, 0x054e4, 0x0d160, // 2080-2089
  0x0e968, 0x0d520, 0x0daa0, 0x16aa6, 0x056d0, 0x04ae0, 0x0a9d4, 0x0a2d0, 0x0d150, 0x0f252, // 2090-2099
  0x0d520, // 2100
];

const MONTH_NAMES = ['正', '二', '三', '四', '五', '六', '七', '八', '九', '十', '冬', '腊'];
const DAY_TENS = ['初', '十', '廿', '卅'];
const DAY_DIGITS = ['十', '一', '二', '三', '四', '五', '六', '七', '八', '九'];

/** 公历固定节日。 */
const SOLAR_FESTIVALS: Readonly<Record<string, string>> = {
  '1-1': '元旦',
  '2-14': '情人节',
  '3-8': '妇女节',
  '3-12': '植树节',
  '4-1': '愚人节',
  '5-1': '劳动节',
  '5-4': '青年节',
  '6-1': '儿童节',
  '7-1': '建党节',
  '8-1': '建军节',
  '9-10': '教师节',
  '10-1': '国庆节',
  '12-24': '平安夜',
  '12-25': '圣诞节',
};

export type CellTone = 'term' | 'festival' | 'month' | 'day';

export interface LunarDate {
  /** 农历年 */
  year: number;
  /** 农历月 1-12 */
  month: number;
  /** 农历日 1-30 */
  day: number;
  /** 是否闰月 */
  isLeap: boolean;
}

export interface CellLabel {
  /** 单元格副标题文案 */
  text: string;
  /** 文案类型，用来决定颜色权重 */
  tone: CellTone;
}

function infoAt(year: number): number {
  return LUNAR_INFO[year - 1900] ?? 0;
}

export function leapMonth(year: number): number {
  return infoAt(year) & 0xf;
}

function leapDays(year: number): number {
  if (!leapMonth(year)) return 0;
  return (infoAt(year) & 0x10000) !== 0 ? 30 : 29;
}

export function lunarMonthDays(year: number, month: number): number {
  return (infoAt(year) & (0x10000 >> month)) !== 0 ? 30 : 29;
}

function lunarYearDays(year: number): number {
  let sum = 348;
  for (let bit = 0x8000; bit > 0x8; bit >>= 1) {
    if ((infoAt(year) & bit) !== 0) sum += 1;
  }
  return sum + leapDays(year);
}

/** 公历日期转农历；超出 1900-01-31 ~ 2100-12-31 返回 null。 */
export function solarToLunar(year: number, month: number, day: number): LunarDate | null {
  const target = Date.UTC(year, month - 1, day);
  const base = Date.UTC(1900, 0, 31);
  if (target < base) return null;
  const maxDay = Date.UTC(2100, 11, 31);
  if (target > maxDay) return null;

  // 以 1900-01-31（正月初一）为基准，先定位农历年
  let offset = Math.round((target - base) / 86400000);
  let index = 1900;
  let days = 0;
  for (; index < 2101 && offset > 0; index++) {
    days = lunarYearDays(index);
    offset -= days;
  }
  if (offset < 0) {
    offset += days;
    index -= 1;
  }
  const lYear = Math.min(index, 2100);
  if (offset < 0) offset = 0;

  // 逐月扣减；闰月插在 leapMonth 之后，i -= 1 抵消 for 的 i++，下一轮再处理正常月
  const leap = leapMonth(lYear);
  let isLeap = false;
  let lastDays = 0;
  let i = 1;
  for (; i < 13 && offset > 0; i++) {
    if (leap > 0 && i === leap + 1 && !isLeap) {
      i -= 1;
      isLeap = true;
      lastDays = leapDays(lYear);
    } else {
      lastDays = lunarMonthDays(lYear, i);
    }
    if (isLeap && i === leap + 1) isLeap = false;
    offset -= lastDays;
  }
  if (offset === 0 && leap > 0 && i === leap + 1) {
    if (isLeap) {
      isLeap = false;
    } else {
      isLeap = true;
      i -= 1;
    }
  }
  if (offset < 0) {
    offset += lastDays;
    i -= 1;
  }
  return { year: lYear, month: i, day: offset + 1, isLeap };
}

/** 农历月份中文名，如「正月」「闰四月」。 */
export function lunarMonthName(lunar: LunarDate): string {
  return `${lunar.isLeap ? '闰' : ''}${MONTH_NAMES[lunar.month - 1]}月`;
}

/** 农历日期中文名，如「初十」「廿三」「三十」。 */
export function lunarDayName(day: number): string {
  if (day === 10) return '初十';
  if (day === 20) return '二十';
  if (day === 30) return '三十';
  return `${DAY_TENS[Math.floor(day / 10)]}${DAY_DIGITS[day % 10]}`;
}

/** 完整农历文案，如「农历十月十四」。 */
export function lunarLabel(year: number, month: number, day: number): string | null {
  const lunar = solarToLunar(year, month, day);
  if (!lunar) return null;
  switch (lunar.day) {
    case 1:
      return `${lunarMonthName(lunar)}`;
    case 15:
      return `十五`;
    default:
      return lunarDayName(lunar.day);
  }
}

// ---------------- 节气 ----------------

const RAD = Math.PI / 180;

/** 太阳视黄经（度）。Meeus 低精度公式，误差约 0.01°（约 15 分钟）。 */
function sunApparentLongitude(jd: number): number {
  const t = (jd - 2451545.0) / 36525;
  const l0 = 280.46646 + 36000.76983 * t + 0.0003032 * t * t;
  const m = 357.52911 + 35999.05029 * t - 0.0001537 * t * t;
  const c =
    (1.914602 - 0.004817 * t - 0.000014 * t * t) * Math.sin(m * RAD) +
    (0.019993 - 0.000101 * t) * Math.sin(2 * m * RAD) +
    0.000289 * Math.sin(3 * m * RAD);
  const omega = 125.04 - 1934.136 * t;
  return normalize360(l0 + c - 0.00569 - 0.00478 * Math.sin(omega * RAD));
}

function normalize360(value: number): number {
  return ((value % 360) + 360) % 360;
}

const TERM_NAMES = [
  '小寒', '大寒', '立春', '雨水', '惊蛰', '春分', '清明', '谷雨',
  '立夏', '小满', '芒种', '夏至', '小暑', '大暑', '立秋', '处暑',
  '白露', '秋分', '寒露', '霜降', '立冬', '小雪', '大雪', '冬至',
] as const;

/** 第 index 个节气（0=小寒 … 23=冬至）在公历 year 年的北京时间日期。 */
function solarTermDate(year: number, index: number): { month: number; day: number } {
  const target = normalize360(285 + index * 15);
  // 以平节气时刻为初值，牛顿迭代太阳黄经到达 target 的时刻
  let jd = 2451545 + 365.2422 * (year - 2000) + 0.5 + index * 15.2184;
  for (let iter = 0; iter < 40; iter++) {
    const diff = signedDelta(target, sunApparentLongitude(jd));
    if (Math.abs(diff) < 1e-7) break;
    jd += diff / 0.985647; // 太阳黄经日变化约 0.9856°
  }
  // UTC 儒略日 → 北京时间日期
  const utcMs = (jd + 8 / 24 - 2440587.5) * 86400000;
  const date = new Date(utcMs);
  return { month: date.getUTCMonth() + 1, day: date.getUTCDate() };
}

function signedDelta(target: number, actual: number): number {
  let diff = normalize360(target - actual);
  if (diff > 180) diff -= 360;
  return diff;
}

const termCache = new Map<number, ReadonlyMap<number, string>>();

/** 公历 year 年全年节气日期索引：月*100+日 → 节气名（含北京时间日界）。 */
function solarTermsOfYear(year: number): ReadonlyMap<number, string> {
  const cached = termCache.get(year);
  if (cached) return cached;
  const map = new Map<number, string>();
  for (let index = 0; index < 24; index++) {
    const { month, day } = solarTermDate(year, index);
    map.set(month * 100 + day, TERM_NAMES[index]);
  }
  termCache.set(year, map);
  return map;
}

/** 该日是否节气，返回节气名；不是则返回 null。 */
export function solarTermOf(year: number, month: number, day: number): string | null {
  if (year < 1900 || year > 2100) return null;
  return solarTermsOfYear(year).get(month * 100 + day) ?? null;
}

// ---------------- 节日 ----------------

function weekdayOf(year: number, month: number, day: number): number {
  return new Date(Date.UTC(year, month - 1, day)).getUTCDay();
}

/** 某月第 n 个星期 dayOfWeek（0=周日）的日期；不存在时返回 0。 */
function nthWeekday(year: number, month: number, nth: number, dayOfWeek: number): number {
  const first = weekdayOf(year, month, 1);
  const day = 1 + ((dayOfWeek - first + 7) % 7) + (nth - 1) * 7;
  return day <= lunarMonthDaysOfSolar(year, month) ? day : 0;
}

function lunarMonthDaysOfSolar(year: number, month: number): number {
  return new Date(Date.UTC(year, month, 0)).getUTCDate();
}

/** 公历节日（固定 + 浮动），返回节日名或 null。 */
function solarFestivalOf(year: number, month: number, day: number): string | null {
  const fixed = SOLAR_FESTIVALS[`${month}-${day}`];
  if (fixed) return fixed;
  if (month === 5 && nthWeekday(year, month, 2, 0) === day) return '母亲节';
  if (month === 6 && nthWeekday(year, month, 3, 0) === day) return '父亲节';
  if (month === 11 && nthWeekday(year, month, 4, 4) === day) return '感恩节';
  return null;
}

/** 农历节日，返回节日名或 null。 */
function lunarFestivalOf(lunar: LunarDate): string | null {
  const { month, day, isLeap, year } = lunar;
  if (isLeap) return null;
  switch (`${month}-${day}`) {
    case '1-1':
      return '春节';
    case '1-15':
      return '元宵';
    case '2-2':
      return '龙抬头';
    case '5-5':
      return '端午';
    case '7-7':
      return '七夕';
    case '7-15':
      return '中元';
    case '8-15':
      return '中秋';
    case '9-9':
      return '重阳';
    case '12-8':
      return '腊八';
    case '12-23':
      return '小年';
    default:
      break;
  }
  if (month === 12 && day === lunarMonthDays(year, 12) && !isLeap) return '除夕';
  return null;
}

/**
 * 日历单元格的副标题：节气 > 公历节日 > 农历节日 > 农历初一（月名）> 农历日。
 * 超出农历数据范围时返回空文案（调用方隐藏副标题）。
 */
export function cellLabel(year: number, month: number, day: number): CellLabel | null {
  const term = solarTermOf(year, month, day);
  if (term) return { text: term, tone: 'term' };
  const solarFestival = solarFestivalOf(year, month, day);
  if (solarFestival) return { text: solarFestival, tone: 'festival' };
  const lunar = solarToLunar(year, month, day);
  if (!lunar) return null;
  const lunarFestival = lunarFestivalOf(lunar);
  if (lunarFestival) return { text: lunarFestival, tone: 'festival' };
  if (lunar.day === 1) return { text: lunarMonthName(lunar), tone: 'month' };
  return { text: lunarDayName(lunar.day), tone: 'day' };
}
