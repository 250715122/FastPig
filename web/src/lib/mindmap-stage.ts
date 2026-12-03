/**
 * 脑图 SVG 的视图外壳：拖拽平移、缩放、节点拖动、节点折叠徽标、全屏入口、全局换向。
 *
 * 只做视图，不碰源码：折叠由调用方算好可见节点后重画 SVG，再调本模块挂外壳；
 * 节点拖动只改 transform 并在松手时回调写回 %% 位置 注释行，连线在拖动过程中
 * 同步把端点跟着节点走。缩放与滚动位置按 stateKey 记在内存里，笔记正文重渲染
 * （每次改动都会）也不会跳回原样。
 */

import { iconSvg } from '../components/Icons'
import {
  DIRECTION_NAMES,
  DIRECTION_OPTIONS,
  isExtShape,
  type LayoutDirection,
} from './mindmap'
import { paintExtShape } from './mindmap-shapes'
import { parseColor, visibleColor, type Rgb } from './mindmap-contrast'
import { radialEdgePath, radialLayout } from './mindmap-radial'
import type { MmdPalette } from './markdown'

export interface StageNode {
  /** 完整源码里的节点下标 */
  index: number
  /** 源码里的父节点下标，根为 -1；放射视图按它自算径向布局 */
  parent: number
  hasChildren: boolean
  collapsed: boolean
  hiddenCount: number
  /** 图标名（Icons.tsx 的键），空串表示没有 */
  icon: string
  /** 备注文本，悬停节点时显示，空串表示没有 */
  note: string
  /** 色调类名（mmd-c-*），由叠层挂到对应节点上，空串表示没有 */
  tone: string
  /** 扩展形状名（%% 形状 注释行），放射视图由叠层画；方向视图由 mermaid 自己画、这里留空 */
  extShape: string
  /** 一级分支序号（mermaid 的 section 口径），根为 -1；方向视图按它取配色 */
  section: number
  /** 源码深度，根为 0；方向视图按它取边宽 */
  depth: number
  /** 已持久化的位置偏移（%% 位置 注释行） */
  posX: number
  posY: number
}

export interface StageOptions {
  stateKey: string
  /** 解析成功才允许折叠/拖动/换向；只读图只给平移和缩放 */
  collapsible: boolean
  /** 顺序必须与渲染出的节点元素一致 */
  nodes: StageNode[]
  /** 方向视图的 g.node 由调用方按可见顺序挑好；缺省用 SVG 里的 g.mindmap-node */
  els?: SVGGElement[]
  /** 折叠徽标朝向：放射图自动判断左右，方向视图跟着子节点方向走 */
  foldSide?: 'auto' | 'left' | 'right' | 'down' | 'up'
  /** 这张图当前是否铺满屏幕 */
  fullscreen: boolean
  /** 方向视图（flowchart）：节点/连线套用 palette，样式与中心扩散对齐 */
  flow: boolean
  palette?: MmdPalette | null
  direction: LayoutDirection
  onDirection: (dir: LayoutDirection) => void
  /** 图里是否存在 %% 位置 行；没有时“还原位置”按钮置灰 */
  hasPositions: boolean
  onResetPositions: () => void
  onToggle: (index: number) => void
  onFoldStep: (dir: 'in' | 'out') => void
  onSkeleton: () => void
  onExpandAll: () => void
  onFullscreen: () => void
  /** 松手且没有碰撞时回调，返回 false 表示没写进源码，外壳会把节点退回原处 */
  onNodeMove: (index: number, dx: number, dy: number) => boolean | void
  onNodeBlocked?: () => void
}

interface ViewMem {
  z: number
  sl: number
  st: number
}

interface NaturalBox {
  l: number
  r: number
  t: number
  b: number
  cx: number
  cy: number
}

interface StageEdge {
  el: SVGPathElement
  /** 原始路径，端点偏移都在这份基础上重算，反复拖也不会累计误差 */
  d0: string
  /** 起点/终点对应的节点槽位，-1 表示没认出来 */
  a: number
  b: number
}

const MIN_ZOOM = 0.3
const MAX_ZOOM = 3.2
const PAN_THRESHOLD = 4
const DRAG_THRESHOLD = 3
const MAX_POS = 4000
const viewStore = new Map<string, ViewMem>()

const clamp = (v: number, lo: number, hi: number) => Math.min(hi, Math.max(lo, v))

function btn(label: string, act: string, title: string) {
  const b = document.createElement('button')
  b.type = 'button'
  b.className = 'mmd-vbtn'
  b.dataset.act = act
  b.textContent = label
  b.title = title
  return b
}

const TRANSLATE_RE = /translate\(\s*(-?[\d.]+(?:[eE][-+]?\d+)?)\s*[,\s]\s*(-?[\d.]+(?:[eE][-+]?\d+)?)\s*\)/i
const NUM_RE = /-?\d+(?:\.\d+)?(?:[eE][-+]?\d+)?/g

function parseTranslate(el: Element): { x: number; y: number } | null {
  const m = TRANSLATE_RE.exec(el.getAttribute('transform') ?? '')
  return m ? { x: Number(m[1]), y: Number(m[2]) } : null
}

/** 只挪路径两端的坐标，中间控制点原样保留，曲线形状基本不变。 */
function shiftEdgePath(d0: string, dx0: number, dy0: number, dx1: number, dy1: number): string {
  const all = d0.match(NUM_RE)
  if (!all || all.length < 4) return d0
  const total = all.length
  let i = 0
  return d0.replace(NUM_RE, (m) => {
    let v = Number(m)
    if (i === 0) v += dx0
    else if (i === 1) v += dy0
    else if (i === total - 2) v += dx1
    else if (i === total - 1) v += dy1
    i++
    return String(Math.round(v * 100) / 100)
  })
}

function decodePoints(raw: string): { x: number; y: number }[] | null {
  if (!raw) return null
  try {
    const data = JSON.parse(atob(raw)) as unknown
    if (!Array.isArray(data)) return null
    const pts = data.filter(
      (p): p is { x: number; y: number } =>
        !!p &&
        typeof p === 'object' &&
        Number.isFinite((p as { x?: number }).x) &&
        Number.isFinite((p as { y?: number }).y),
    )
    return pts.length >= 2 ? pts : null
  } catch {
    return null
  }
}

function distToBox(p: { x: number; y: number }, b: NaturalBox): number {
  const dx = Math.max(b.l - p.x, 0, p.x - b.r)
  const dy = Math.max(b.t - p.y, 0, p.y - b.b)
  return Math.hypot(dx, dy)
}

export function mountMindmapStage(wrap: HTMLElement, opts: StageOptions) {
  const holder = wrap.querySelector<HTMLElement>('.mermaid')
  const svg = holder?.querySelector<SVGSVGElement>('svg')
  if (!holder || !svg) return
  // 编辑模式下预览面板被隐藏，量不到宽度，此时挂外壳会把缩放算成下限
  if (wrap.getBoundingClientRect().width < 40) return

  holder.querySelectorAll(':scope > .mmd-viewport').forEach((el) => el.remove())
  wrap.querySelectorAll(':scope > .mmd-viewbar, :scope > .mmd-tip').forEach((el) => el.remove())

  wrap.classList.add('has-mmd-stage')
  const els = opts.els ?? Array.from(svg.querySelectorAll<SVGGElement>('g.mindmap-node'))

  const vb = svg.viewBox?.baseVal
  const rect = svg.getBoundingClientRect()
  let natW = vb && vb.width > 1 ? vb.width : Math.max(rect.width, 1)
  let natH = vb && vb.height > 1 ? vb.height : Math.max(rect.height, 1)

  svg.style.width = '100%'
  svg.style.height = '100%'
  svg.style.maxWidth = 'none'
  svg.removeAttribute('height')

  const viewport = document.createElement('div')
  viewport.className = 'mmd-viewport'
  const canvas = document.createElement('div')
  canvas.className = 'mmd-canvas'
  canvas.style.width = `${natW}px`
  canvas.style.height = `${natH}px`
  canvas.appendChild(svg)
  const badges = document.createElement('div')
  badges.className = 'mmd-badges'
  badges.style.width = `${natW}px`
  badges.style.height = `${natH}px`
  canvas.appendChild(badges)
  viewport.appendChild(canvas)
  holder.appendChild(viewport)

  // 备注提示：全图共用一个，fixed 定位，滚轮缩放/滚动/拖拽时收起
  const tip = document.createElement('div')
  tip.className = 'mmd-tip'
  tip.setAttribute('role', 'tooltip')
  wrap.appendChild(tip)
  const hideTip = () => tip.classList.remove('on')
  const showTip = (text: string, anchorRect: DOMRect) => {
    if (!text) return
    tip.textContent = text
    tip.classList.add('on')
    const tw = tip.offsetWidth
    const th = tip.offsetHeight
    const left = clamp(anchorRect.left + anchorRect.width / 2 - tw / 2, 8, Math.max(8, window.innerWidth - tw - 8))
    const below = anchorRect.bottom + 10 + th <= window.innerHeight - 8
    const top = below ? anchorRect.bottom + 10 : Math.max(8, anchorRect.top - th - 10)
    tip.style.left = `${left}px`
    tip.style.top = `${top}px`
  }

  // 形状叠层与色调先落上：自算布局要按含叠层的实际尺寸留间距
  opts.nodes.forEach((nd, i) => {
    const el = els[i]
    if (!el) return
    el.dataset.mmdIndex = String(nd.index)
    if (nd.tone) el.classList.add(nd.tone)
    if (nd.extShape && isExtShape(nd.extShape)) paintExtShape(el, nd.extShape)
  })

  // 先按 1:1 量一次（还没挪过节点），节点矩形用于认连线端点和判断方向视图的边朝向
  const crect = canvas.getBoundingClientRect()
  const k = crect.width > 0 ? crect.width / natW : 1
  const boxes: (NaturalBox | null)[] = els.map((el) => {
    const r = el.getBoundingClientRect()
    if (!r.width && !r.height) return null
    const l = (r.left - crect.left) / k
    const rr = (r.right - crect.left) / k
    const t = (r.top - crect.top) / k
    const b = (r.bottom - crect.top) / k
    return { l, r: rr, t, b, cx: (l + rr) / 2, cy: (t + b) / 2 }
  })
  const nearestSlot = (p: { x: number; y: number }): number => {
    let best = -1
    let bestD = 14
    boxes.forEach((box, i) => {
      if (!box) return
      const d = distToBox(p, box)
      if (d < bestD) {
        bestD = d
        best = i
      }
    })
    return best
  }

  // ===== 连线登记：拖动节点时把两端坐标跟着挪 =====
  const edges: StageEdge[] = []
  if (opts.flow) {
    const slotOf = new Map<number, number>()
    opts.nodes.forEach((nd, i) => slotOf.set(nd.index, i))
    for (const p of Array.from(svg.querySelectorAll<SVGPathElement>('path.flowchart-link'))) {
      const hit = /-L_mm(\d+)_mm(\d+)_\d+$/.exec(p.id)
      if (!hit) continue
      const pa = slotOf.get(Number(hit[1])) ?? -1
      const pb = slotOf.get(Number(hit[2])) ?? -1
      if (pa < 0 || pb < 0) continue
      const d0 = p.getAttribute('d')
      if (!d0) continue
      const first = d0.match(NUM_RE)
      let a = pa
      let b = pb
      // 路径方向不保证从 id 里的第一个节点出发，用第一个坐标点离谁近来定
      if (first && first.length >= 2) {
        const p0 = { x: Number(first[0]), y: Number(first[1]) }
        const ba = boxes[pa]
        const bb = boxes[pb]
        if (ba && bb && distToBox(p0, bb) < distToBox(p0, ba)) {
          a = pb
          b = pa
        }
      }
      edges.push({ el: p, d0, a, b })
    }
  } else {
    for (const p of Array.from(svg.querySelectorAll<SVGPathElement>('path[data-points]'))) {
      const d0 = p.getAttribute('d')
      if (!d0) continue
      const pts = decodePoints(p.getAttribute('data-points') ?? '')
      if (!pts) continue
      const a = nearestSlot(pts[0])
      const b = nearestSlot(pts[pts.length - 1])
      if (a < 0 && b < 0) continue
      edges.push({ el: p, d0, a, b })
    }
  }

  // ===== 放射视图自算径向布局：mermaid 的力导向会画出穿过节点的边，这里按树重摆 =====
  const radial = !opts.flow && opts.collapsible
  const sizeW = boxes.map((b) => (b ? b.r - b.l : 90))
  const sizeH = boxes.map((b) => (b ? b.b - b.t : 36))
  let baseXY: ({ x: number; y: number } | null)[] = els.map((el) => parseTranslate(el))
  if (radial) {
    const slotOf = new Map<number, number>()
    opts.nodes.forEach((nd, i) => slotOf.set(nd.index, i))
    const inputs = opts.nodes.map((nd, i) => ({
      parent: nd.parent >= 0 ? (slotOf.get(nd.parent) ?? -1) : -1,
      w: sizeW[i],
      h: sizeH[i],
    }))
    const layout = radialLayout(inputs)
    if (layout.root >= 0) {
      baseXY = layout.pos
      natW = layout.width
      natH = layout.height
      svg.setAttribute('viewBox', `0 0 ${natW} ${natH}`)
      canvas.style.width = `${natW}px`
      canvas.style.height = `${natH}px`
      badges.style.width = `${natW}px`
      badges.style.height = `${natH}px`
    }
  }

  // ===== 节点偏移：持久化的 %% 位置 先落上，拖动只改内存，松手才回写源码 =====
  const offs = opts.nodes.map((nd) => ({
    x: clamp(Math.round(nd.posX), -MAX_POS, MAX_POS),
    y: clamp(Math.round(nd.posY), -MAX_POS, MAX_POS),
  }))
  const applyNodeOffset = (slot: number) => {
    const el = els[slot]
    const base = baseXY[slot]
    if (!el || !base) return
    el.setAttribute('transform', `translate(${base.x + offs[slot].x}, ${base.y + offs[slot].y})`)
  }
  const syncEdges = () => {
    if (radial) {
      const cx = baseXY.map((b, i) => (b?.x ?? 0) + offs[i].x)
      const cy = baseXY.map((b, i) => (b?.y ?? 0) + offs[i].y)
      for (const e of edges) {
        if (e.a < 0 || e.b < 0) continue
        const d = radialEdgePath(cx, cy, sizeW, sizeH, e.a, e.b)
        if (d) e.el.setAttribute('d', d)
      }
      return
    }
    for (const e of edges) {
      const oa = e.a >= 0 ? offs[e.a] : null
      const ob = e.b >= 0 ? offs[e.b] : null
      e.el.setAttribute('d', shiftEdgePath(e.d0, oa?.x ?? 0, oa?.y ?? 0, ob?.x ?? 0, ob?.y ?? 0))
    }
  }
  els.forEach((_, i) => applyNodeOffset(i))
  syncEdges()

  // ===== 方向视图配色：把 mermaid 自己脑图里的 section 颜色套到 flowchart 上 =====
  const palette = opts.flow ? (opts.palette ?? null) : null
  if (palette) {
    const paintNode = (el: SVGGElement, nd: StageNode) => {
      const sec =
        nd.section >= 0 ? palette.sections[((nd.section % palette.sections.length) + palette.sections.length) % palette.sections.length] : null
      const fill = sec ? sec.fill : palette.root.fill
      const text = sec ? sec.text : palette.root.text
      el.querySelectorAll<SVGElement>('.label-container, .label-container *').forEach((shape) => {
        if (shape.closest('foreignObject')) return
        shape.style.fill = fill
        shape.style.stroke = 'none'
        shape.style.strokeWidth = '0'
      })
      el.querySelectorAll<HTMLElement>('foreignObject span, foreignObject p, foreignObject div').forEach((label) => {
        label.style.color = text
      })
    }
    opts.nodes.forEach((nd, i) => {
      const el = els[i]
      if (el) paintNode(el, nd)
    })
    for (const e of edges) {
      const child = e.b >= 0 ? opts.nodes[e.b] : null
      if (!child) continue
      const sec =
        palette.sections[((child.section % palette.sections.length) + palette.sections.length) % palette.sections.length]
      if (sec?.edge) e.el.style.stroke = sec.edge
      const width = palette.edgeWidths[clamp(child.depth, 1, palette.edgeWidths.length) - 1]
      if (width) e.el.style.strokeWidth = width
    }
  }

  // ===== 对比度守卫：节点填充/连线和卡片实际底色太接近就朝文字色混，直到看得见 =====
  // 卡片底色是 .mermaid-wrap 自己的渐变（--surface-2 → --code-bg），不是 body；
  // 暗主题 mermaid 给的节点填充（#1f2020 一类）贴在这层深蓝底上几乎分不出来，
  // paper 下浅色分支的连线也糊在米白底里。%% 色调 的 !important 规则压得住这里的 inline 修正。
  const wrapStyle = getComputedStyle(wrap)
  const stops: Rgb[] = []
  for (const m of wrapStyle.backgroundImage.matchAll(/rgba?\([^)]*\)/g)) {
    const c = parseColor(m[0])
    if (c && c.a >= 0.5) stops.push(c.rgb)
  }
  for (const name of ['--surface-2', '--code-bg']) {
    const c = parseColor(wrapStyle.getPropertyValue(name))
    if (c) stops.push(c.rgb)
  }
  if (!stops.length) {
    const c = parseColor(wrapStyle.backgroundColor)
    if (c) stops.push(c.rgb)
  }
  if (!stops.length) stops.push([12, 18, 32])
  const cardText: Rgb =
    parseColor(wrapStyle.getPropertyValue('--text'))?.rgb ??
    (stops[0][0] + stops[0][1] + stops[0][2] > 383 ? [22, 32, 58] : [233, 239, 255])
  opts.nodes.forEach((_, i) => {
    const el = els[i]
    if (!el) return
    const xshape = el.querySelector<SVGElement>(':scope > .mmd-xshape')
    for (const shape of Array.from(
      el.querySelectorAll<SVGElement>('.node-bkg, .label-container, .label-container *'),
    )) {
      if (shape.closest('foreignObject')) continue
      const fix = visibleColor(getComputedStyle(shape).fill, stops, cardText)
      if (!fix) continue
      shape.style.fill = fix
      // 扩展形状画在覆盖层上，填充是从原形状拷贝的，这里跟着一起换
      if (xshape) xshape.style.fill = fix
    }
  })
  for (const e of edges) {
    const fix = visibleColor(getComputedStyle(e.el).stroke, stops, cardText)
    if (fix) e.el.style.stroke = fix
  }

  // 节点矩形（含已落上的偏移），折叠徽标/图标/备注点按它摆
  const liveBox = (el: SVGGElement): NaturalBox | null => {
    const r = el.getBoundingClientRect()
    if (!r.width && !r.height) return null
    const c = canvas.getBoundingClientRect()
    const scale = c.width > 0 ? c.width / natW : 1
    const l = (r.left - c.left) / scale
    const rr = (r.right - c.left) / scale
    const t = (r.top - c.top) / scale
    const b = (r.bottom - c.top) / scale
    return { l, r: rr, t, b, cx: (l + rr) / 2, cy: (t + b) / 2 }
  }

  const rootSlot = opts.nodes.findIndex((nd) => nd.parent < 0)
  const rootBox = radial && rootSlot >= 0 ? liveBox(els[rootSlot]) : null
  opts.nodes.forEach((nd, i) => {
    const el = els[i]
    if (!el) return
    if (!nd.hasChildren && !nd.icon && !nd.note) return
    const box = liveBox(el)
    if (!box) return
    if (nd.hasChildren) {
      const side = opts.foldSide ?? 'auto'
      let bx: number
      let by: number
      if (side === 'auto' && rootBox && i !== rootSlot) {
        // 放射布局里节点四面八方都有：徽标朝远离根的方向，别去占相邻节点的空
        const vx = box.cx - rootBox.cx
        const vy = box.cy - rootBox.cy
        if (Math.abs(vx) >= Math.abs(vy)) {
          bx = vx >= 0 ? box.r + 10 : box.l - 10
          by = box.cy
        } else {
          bx = box.cx
          by = vy >= 0 ? box.b + 10 : box.t - 10
        }
      } else {
        bx = box.cx >= natW / 2 ? box.r + 10 : box.l - 10
        by = box.cy
      }
      if (side === 'left') bx = box.l - 10
      else if (side === 'right') bx = box.r + 10
      else if (side === 'down') {
        bx = box.cx
        by = box.b + 10
      } else if (side === 'up') {
        bx = box.cx
        by = box.t - 10
      }
      const b = document.createElement('button')
      b.type = 'button'
      b.className = `mmd-badge${nd.collapsed ? ' folded' : ''}`
      b.style.left = `${bx}px`
      b.style.top = `${by}px`
      b.textContent = nd.collapsed ? `+${nd.hiddenCount}` : '−'
      b.title = nd.collapsed ? `展开这 ${nd.hiddenCount} 个下级节点` : '收起这个分支'
      b.addEventListener('pointerdown', (e) => e.stopPropagation())
      b.addEventListener('click', (e) => {
        e.stopPropagation()
        opts.onToggle(nd.index)
      })
      badges.appendChild(b)
    }
    if (nd.icon) {
      const chip = document.createElement('span')
      chip.className = 'mmd-node-icon'
      chip.style.left = `${box.l}px`
      chip.style.top = `${box.t}px`
      chip.innerHTML = iconSvg(nd.icon, 11)
      chip.title = `图标：${nd.icon}`
      badges.appendChild(chip)
    }
    if (nd.note) {
      const dot = document.createElement('button')
      dot.type = 'button'
      dot.className = 'mmd-note-dot'
      dot.style.left = `${box.r}px`
      dot.style.top = `${box.t}px`
      dot.setAttribute('aria-label', '节点备注')
      const reveal = (e: Event) => {
        e.stopPropagation()
        showTip(nd.note, el.getBoundingClientRect())
      }
      dot.addEventListener('pointerenter', reveal)
      dot.addEventListener('pointerleave', hideTip)
      // 触屏没有 hover：点圆点切换提示，不触发节点工具条
      dot.addEventListener('click', (e) => {
        e.stopPropagation()
        if (tip.classList.contains('on')) hideTip()
        else showTip(nd.note, el.getBoundingClientRect())
      })
      badges.appendChild(dot)
      el.addEventListener('pointerenter', () => showTip(nd.note, el.getBoundingClientRect()))
      el.addEventListener('pointerleave', hideTip)
    }
  })

  // ===== 视图工具条：换向（全局）、缩放、折叠、全屏 =====
  const bar = document.createElement('div')
  bar.className = 'mmd-viewbar'
  const zoomLabel = document.createElement('span')
  zoomLabel.className = 'mmd-vzoom mono'
  const ctl = document.createElement('div')
  ctl.className = 'mmd-vctl'
  ctl.append(btn('−', 'out', '缩小'), zoomLabel, btn('+', 'in', '放大'))
  const sep = document.createElement('span')
  sep.className = 'mmd-vsep'
  const wide = document.createElement('div')
  wide.className = 'mmd-vctl'
  wide.append(
    btn('适配', 'fit', '缩放到刚好放得下'),
    btn('1:1', 'one', '按原始尺寸显示'),
    btn(opts.fullscreen ? '退出全屏' : '全屏', 'full', opts.fullscreen ? '收回预览里' : '这张图铺满屏幕，照样能点节点编辑'),
  )
  if (opts.collapsible) {
    const dirBox = document.createElement('div')
    dirBox.className = 'mmd-vctl mmd-vdir'
    const dirBtn = btn(`${DIRECTION_NAMES[opts.direction]} ▾`, 'dir', '整张图的布局方向：中心扩散 / 根在左 / 根在右 / 根在上 / 根在下')
    const menu = document.createElement('div')
    menu.className = 'mmd-vmenu'
    menu.hidden = true
    const hideMenu = () => {
      if (menu.hidden) return
      menu.hidden = true
      document.removeEventListener('pointerdown', onDocDown, true)
    }
    const onDocDown = (e: PointerEvent) => {
      if (!dirBox.contains(e.target as Node)) hideMenu()
    }
    for (const dir of DIRECTION_OPTIONS) {
      const item = document.createElement('button')
      item.type = 'button'
      item.className = `mmd-vitem${dir === opts.direction ? ' on' : ''}`
      item.textContent = DIRECTION_NAMES[dir]
      item.addEventListener('click', (e) => {
        e.stopPropagation()
        hideMenu()
        if (dir !== opts.direction) opts.onDirection(dir)
      })
      menu.appendChild(item)
    }
    dirBtn.addEventListener('click', (e) => {
      e.stopPropagation()
      if (menu.hidden) {
        menu.hidden = false
        document.addEventListener('pointerdown', onDocDown, true)
      } else {
        hideMenu()
      }
    })
    dirBox.append(dirBtn, menu)
    bar.append(dirBox, sep)
    const posBox = document.createElement('div')
    posBox.className = 'mmd-vctl'
    const resetPos = btn('还原位置', 'reset-pos', '清掉这张图里所有手动拖动的偏移，回到自动布局')
    resetPos.disabled = !opts.hasPositions
    posBox.append(resetPos)
    bar.append(posBox, sep.cloneNode())
  }
  bar.append(ctl, sep.cloneNode(), wide)
  if (opts.collapsible) {
    const sep2 = document.createElement('span')
    sep2.className = 'mmd-vsep'
    const fold = document.createElement('div')
    fold.className = 'mmd-vctl'
    fold.append(
      btn('收起一层', 'fold-in', '藏掉最下面一层节点'),
      btn('展开一层', 'fold-out', '露出上一层被收起的节点'),
      btn('只留一级', 'skeleton', '收到只剩根和一级节点'),
      btn('全部展开', 'unfold', '显示所有层级'),
    )
    bar.append(sep2, fold)
  }
  const hint = document.createElement('span')
  hint.className = 'mmd-vhint'
  hint.textContent = opts.fullscreen
    ? '拖拽空白处平移 · 拖动节点挪位置 · Ctrl+滚轮缩放 · Esc 退出全屏'
    : '拖拽空白处平移 · 拖动节点挪位置 · Ctrl+滚轮缩放'
  bar.append(hint)
  bar.addEventListener('pointerdown', (e) => e.stopPropagation())
  bar.addEventListener('click', (e) => {
    e.stopPropagation()
    const act = (e.target as HTMLElement).dataset?.act
    if (act === 'out') setZoom(z / 1.2)
    else if (act === 'in') setZoom(z * 1.2)
    else if (act === 'fit') setZoom(fitZoom())
    else if (act === 'one') setZoom(1)
    else if (act === 'full') opts.onFullscreen()
    else if (act === 'reset-pos') opts.onResetPositions()
    else if (act === 'fold-in') opts.onFoldStep('in')
    else if (act === 'fold-out') opts.onFoldStep('out')
    else if (act === 'skeleton') opts.onSkeleton()
    else if (act === 'unfold') opts.onExpandAll()
  })
  // 控制条放在图上方而不是叠在右上角：脑图分支常常贴边，重叠会挡住节点
  wrap.insertBefore(bar, wrap.firstChild)

  let z = 1
  const fitZoom = () => clamp(Math.min(1, (viewport.clientWidth - 2) / natW), MIN_ZOOM, MAX_ZOOM)

  function setZoom(next: number, anchorX?: number, anchorY?: number) {
    hideTip()
    const nz = clamp(next, MIN_ZOOM, MAX_ZOOM)
    const px = anchorX ?? viewport.clientWidth / 2
    const py = anchorY ?? viewport.clientHeight / 2
    const cx = (viewport.scrollLeft + px) / z
    const cy = (viewport.scrollTop + py) / z
    z = nz
    canvas.style.width = `${natW * z}px`
    canvas.style.height = `${natH * z}px`
    badges.style.transform = `scale(${z})`
    badges.style.setProperty('--mmd-z', String(z))
    zoomLabel.textContent = `${Math.round(z * 100)}%`
    if (anchorX !== undefined) {
      viewport.scrollLeft = cx * z - px
      viewport.scrollTop = cy * z - py
    }
    save()
  }

  let saveTimer = 0
  function save() {
    window.clearTimeout(saveTimer)
    saveTimer = window.setTimeout(() => {
      viewStore.set(opts.stateKey, { z, sl: viewport.scrollLeft, st: viewport.scrollTop })
    }, 120)
  }

  viewport.addEventListener(
    'scroll',
    () => {
      hideTip()
      save()
    },
    { passive: true },
  )
  viewport.addEventListener(
    'wheel',
    (e: WheelEvent) => {
      if (!e.ctrlKey && !e.metaKey) return
      e.preventDefault()
      const r = viewport.getBoundingClientRect()
      setZoom(e.deltaY < 0 ? z * 1.15 : z / 1.15, e.clientX - r.left, e.clientY - r.top)
    },
    { passive: false },
  )

  // ===== 拖动：空白处平移画布，节点上则挪节点 =====
  let drag: { x: number; y: number; sl: number; st: number; moved: boolean } | null = null
  let nodeDrag: { slot: number; x: number; y: number; ox: number; oy: number; moved: boolean } | null = null
  // move/up 挂在 document 上：指针离开视口、甚至窗口失焦时拖拽也不会卡在中间态。
  // 这里不用 setPointerCapture——捕获会把后续 click/dblclick 的目标改写成视口，节点就点不动了。
  const onMove = (e: PointerEvent) => {
    if (!drag) return
    const dx = e.clientX - drag.x
    const dy = e.clientY - drag.y
    if (!drag.moved && Math.hypot(dx, dy) < PAN_THRESHOLD) return
    if (!drag.moved) {
      drag.moved = true
      viewport.classList.add('dragging')
      hideTip()
    }
    viewport.scrollLeft = drag.sl - dx
    viewport.scrollTop = drag.st - dy
  }
  const endDrag = () => {
    if (!drag) return
    if (drag.moved) viewport.dataset.mmdPanEnd = String(Date.now())
    drag = null
    viewport.classList.remove('dragging')
    document.removeEventListener('pointermove', onMove)
    document.removeEventListener('pointerup', endDrag)
    document.removeEventListener('pointercancel', endDrag)
    window.removeEventListener('blur', endDrag)
    save()
  }

  const onNodeMove = (e: PointerEvent) => {
    if (!nodeDrag) return
    const dx = e.clientX - nodeDrag.x
    const dy = e.clientY - nodeDrag.y
    if (!nodeDrag.moved && Math.hypot(dx, dy) < DRAG_THRESHOLD) return
    if (!nodeDrag.moved) {
      nodeDrag.moved = true
      viewport.classList.add('node-drag')
      badges.classList.add('drag-hide')
    }
    offs[nodeDrag.slot].x = nodeDrag.ox + dx / z
    offs[nodeDrag.slot].y = nodeDrag.oy + dy / z
    applyNodeOffset(nodeDrag.slot)
    syncEdges()
  }
  const endNodeDrag = () => {
    if (!nodeDrag) return
    const nd = opts.nodes[nodeDrag.slot]
    const off = offs[nodeDrag.slot]
    const moved = nodeDrag.moved
    const ox = nodeDrag.ox
    const oy = nodeDrag.oy
    const slot = nodeDrag.slot
    nodeDrag = null
    viewport.classList.remove('node-drag')
    badges.classList.remove('drag-hide')
    document.removeEventListener('pointermove', onNodeMove)
    document.removeEventListener('pointerup', endNodeDrag)
    document.removeEventListener('pointercancel', endNodeDrag)
    window.removeEventListener('blur', endNodeDrag)
    if (!moved) return
    viewport.dataset.mmdPanEnd = String(Date.now())
    // 落点压到别的节点就退回原位：宁可这一下不算，也不要两个节点叠在一起
    const self = els[slot]?.getBoundingClientRect()
    let collide = false
    if (self) {
      for (let i = 0; i < els.length; i++) {
        if (i === slot) continue
        const r = els[i].getBoundingClientRect()
        const w = Math.min(self.right, r.right) - Math.max(self.left, r.left)
        const h = Math.min(self.bottom, r.bottom) - Math.max(self.top, r.top)
        if (w > 1.5 && h > 1.5) {
          collide = true
          break
        }
      }
    }
    if (!collide) {
      const rx = Math.round(off.x)
      const ry = Math.round(off.y)
      off.x = rx
      off.y = ry
      applyNodeOffset(slot)
      syncEdges()
      if (rx === nd.posX && ry === nd.posY) return
      // 源码没接受这次挪动（比如编辑区没准备好）：外壳也退回原处，别让画面和源码打架
      if (opts.onNodeMove(nd.index, rx, ry) !== false) return
    }
    off.x = ox
    off.y = oy
    applyNodeOffset(slot)
    syncEdges()
    if (collide) opts.onNodeBlocked?.()
  }

  viewport.addEventListener('pointerdown', (e: PointerEvent) => {
    if (e.button !== 0 || e.pointerType !== 'mouse') return
    const target = e.target as Element
    const nodeEl = target.closest?.('g[data-mmd-index]') as SVGGElement | null
    const slot = nodeEl ? els.indexOf(nodeEl) : -1
    if (nodeEl && slot >= 0 && opts.collapsible) {
      e.preventDefault()
      hideTip()
      nodeDrag = { slot, x: e.clientX, y: e.clientY, ox: offs[slot].x, oy: offs[slot].y, moved: false }
      document.addEventListener('pointermove', onNodeMove)
      document.addEventListener('pointerup', endNodeDrag)
      document.addEventListener('pointercancel', endNodeDrag)
      window.addEventListener('blur', endNodeDrag)
      return
    }
    drag = { x: e.clientX, y: e.clientY, sl: viewport.scrollLeft, st: viewport.scrollTop, moved: false }
    document.addEventListener('pointermove', onMove)
    document.addEventListener('pointerup', endDrag)
    document.addEventListener('pointercancel', endDrag)
    window.addEventListener('blur', endDrag)
  })
  viewport.addEventListener('dragstart', (e) => e.preventDefault())
  viewport.addEventListener('dblclick', (e) => {
    const t = e.target as Element
    if (t.closest('g.mindmap-node, [data-mmd-index]') || t.closest('.mmd-badge')) return
    setZoom(fitZoom())
  })

  const mem = viewStore.get(opts.stateKey)
  setZoom(mem ? mem.z : fitZoom())
  if (mem) {
    requestAnimationFrame(() => {
      viewport.scrollLeft = mem.sl
      viewport.scrollTop = mem.st
    })
  }
}

/** 刚平移/拖过节点就来的 click 不算选中，避免拖完顺手弹工具条。 */
export function mindmapJustPanned(target: Element): boolean {
  const vp = target.closest<HTMLElement>('.mmd-viewport')
  if (!vp) return false
  const at = Number(vp.dataset.mmdPanEnd ?? '0')
  return Date.now() - at < 250
}

export function forgetMindmapViews(prefix: string) {
  for (const key of Array.from(viewStore.keys())) {
    if (key.startsWith(prefix)) viewStore.delete(key)
  }
}

/** 只丢某一张图当前的缩放/平移记忆，下一次挂外壳会重新按可用宽度适配。 */
export function forgetMindmapView(stateKey: string) {
  viewStore.delete(stateKey)
}
