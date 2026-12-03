/**
 * 脑图对比度：节点填充/连线与卡片底色太接近时朝文字色混到看得见。
 * 纯计算，不出 DOM；卡片底色和文字色由调用方从实际样式里量好传进来。
 */

export type Rgb = [number, number, number]

interface ParsedColor {
  rgb: Rgb
  a: number
}

/** 计算样式里的颜色（rgb/rgba/color(srgb...)）和 CSS 变量 token（多为 #rrggbb）都认 */
export function parseColor(raw: string): ParsedColor | null {
  const s = raw.trim()
  const hex = /^#([0-9a-f]{3}|[0-9a-f]{6})$/i.exec(s)
  if (hex) {
    const h = hex[1].length === 3 ? hex[1].replace(/./g, (ch) => ch + ch) : hex[1]
    return { rgb: [parseInt(h.slice(0, 2), 16), parseInt(h.slice(2, 4), 16), parseInt(h.slice(4, 6), 16)], a: 1 }
  }
  const rgba = /^rgba?\(\s*(\d+)[,\s]+(\d+)[,\s]+(\d+)(?:\s*[,/]\s*([\d.]+))?\s*\)/.exec(s)
  if (rgba) return { rgb: [Number(rgba[1]), Number(rgba[2]), Number(rgba[3])], a: rgba[4] === undefined ? 1 : Number(rgba[4]) }
  const srgb = /^color\(\s*srgb\s+([\d.]+)\s+([\d.]+)\s+([\d.]+)\s*\)$/.exec(s)
  if (srgb)
    return {
      rgb: [Math.round(Number(srgb[1]) * 255), Math.round(Number(srgb[2]) * 255), Math.round(Number(srgb[3]) * 255)],
      a: 1,
    }
  return null
}

/**
 * 和所有底色停靠点的色差（|ΔR|+|ΔG|+|ΔB| 的最小值）都够大就返回 null 原样不动；
 * 不够就逐步朝文字色混，返回第一条够看的 rgb()。透明色不碰（虚线色调要的是空填充）。
 */
export function visibleColor(raw: string, stops: Rgb[], text: Rgb, minDelta = 90): string | null {
  const c = parseColor(raw)
  if (!c || c.a < 0.2) return null
  const delta = (v: Rgb) => Math.min(...stops.map((b) => Math.abs(v[0] - b[0]) + Math.abs(v[1] - b[1]) + Math.abs(v[2] - b[2])))
  if (delta(c.rgb) >= minDelta) return null
  const mix = (t: number): Rgb => [
    Math.round(c.rgb[0] + (text[0] - c.rgb[0]) * t),
    Math.round(c.rgb[1] + (text[1] - c.rgb[1]) * t),
    Math.round(c.rgb[2] + (text[2] - c.rgb[2]) * t),
  ]
  let m = mix(0.18)
  for (let t = 0.28; delta(m) < minDelta && t < 1; t += 0.1) m = mix(t)
  return `rgb(${m[0]}, ${m[1]}, ${m[2]})`
}
