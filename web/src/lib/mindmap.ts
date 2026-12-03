/**
 * Mermaid mindmap 源码的结构化编辑内核。
 *
 * 只覆盖预览里能正常渲染且能安全回写的子集：缩进层级 + 六种内联形状 + 独立装饰行。
 * 形状之外的「外观」都落在 mermaid 认可的注释行上：色调、备注、图标、扩展形状、
 * 布局方向都是 %% 注释（mermaid 忽略、桌面端同样无害），效果由网页端自己画：
 * 色调/扩展形状/图标/备注是叠层，布局方向则由网页端把树改画成 flowchart。
 * 不用行尾 :::类名——实测应用里的 mermaid 构建会把它当标签文字渲染，并不挂 class。
 * 解析失败时调用方必须降级为只读，宁可不改也不能写坏源码。
 */

export type MindmapShape = 'default' | 'rect' | 'rounded' | 'circle' | 'hexagon' | 'bang' | 'cloud'

/**
 * mindmap 语法之外的形状：源码里写成节点后的 %% 形状: xxx 注释行。
 * 放射视图由叠层画路径替换节点底色；方向视图映射到 flowchart 原生形状。
 */
export type ExtShape =
  | 'stadium'
  | 'diamond'
  | 'cylinder'
  | 'subroutine'
  | 'double-circle'
  | 'parallelogram'
  | 'trapezoid'
  | 'asymmetric'
  | 'document'

export type NodeShape = MindmapShape | ExtShape

export type LayoutDirection = 'radial' | 'LR' | 'RL' | 'TB' | 'BT'

export interface ShapeSpec {
  open: string
  close: string
}

export const SHAPE_SPECS: Record<Exclude<MindmapShape, 'default'>, ShapeSpec> = {
  circle: { open: '((', close: '))' },
  hexagon: { open: '{{', close: '}}' },
  bang: { open: '))', close: '((' },
  cloud: { open: ')', close: '(' },
  rounded: { open: '(', close: ')' },
  rect: { open: '[', close: ']' },
}

export const SHAPE_NAMES: Record<NodeShape, string> = {
  default: '纯文本',
  rect: '方框',
  rounded: '圆角',
  circle: '圆形',
  hexagon: '六边形',
  bang: '爆炸',
  cloud: '云朵',
  stadium: '体育场',
  diamond: '菱形',
  cylinder: '圆柱',
  subroutine: '子程序',
  'double-circle': '双圆',
  parallelogram: '斜框',
  trapezoid: '梯形',
  asymmetric: '旗标',
  document: '文档',
}

/** 工具条里按这个顺序摆形状，前 7 个是 mindmap 原生，后 9 个是注释行扩展 */
export const SHAPE_OPTIONS: NodeShape[] = [
  'default',
  'rect',
  'rounded',
  'circle',
  'hexagon',
  'bang',
  'cloud',
  'stadium',
  'diamond',
  'cylinder',
  'subroutine',
  'double-circle',
  'parallelogram',
  'trapezoid',
  'asymmetric',
  'document',
]

export const EXT_SHAPES = new Set<string>(SHAPE_OPTIONS.filter((s): s is ExtShape => !isNativeShape(s)))

function isNativeShape(shape: string): shape is MindmapShape {
  return shape in SHAPE_SPECS || shape === 'default'
}

export function isExtShape(shape: string): shape is ExtShape {
  return EXT_SHAPES.has(shape)
}

export const DIRECTION_NAMES: Record<LayoutDirection, string> = {
  radial: '中心扩散',
  LR: '根在左',
  RL: '根在右',
  TB: '根在上',
  BT: '根在下',
}

export const DIRECTION_OPTIONS: LayoutDirection[] = ['radial', 'LR', 'RL', 'TB', 'BT']

/**
 * 节点色调：写成节点后的 %% 色调: 类名 注释行，由网页端给 SVG 节点挂 class。
 * mermaid 的 mindmap 只认这六种形状，没有别的图形语法；色调 + 图标是图形感的补充。
 */
export interface NodeTone {
  id: string
  label: string
  /** 预览用的主题色变量名 */
  color: string
}

export const NODE_TONES: NodeTone[] = [
  { id: 'mmd-c-cyan', label: '青色', color: '--cyan' },
  { id: 'mmd-c-violet', label: '紫色', color: '--violet' },
  { id: 'mmd-c-magenta', label: '品红', color: '--magenta' },
  { id: 'mmd-c-green', label: '绿色', color: '--acid' },
  { id: 'mmd-c-amber', label: '琥珀', color: '--amber' },
  { id: 'mmd-c-red', label: '红色', color: '--danger' },
  { id: 'mmd-c-gray', label: '灰色', color: '--muted' },
  { id: 'mmd-c-dash', label: '虚线', color: '--faint' },
]

const CLASS_RE = /^[A-Za-z_][\w-]{0,31}$/

export function toneLabel(id: string): string {
  return NODE_TONES.find((t) => t.id === id)?.label ?? '无'
}

/** 工具条里可选的节点图标，名字必须存在于 Icons.tsx 的路径表。 */
export const NODE_ICONS = [
  'book',
  'database',
  'cpu',
  'cloudUp',
  'lock',
  'key',
  'alert',
  'check',
  'settings',
  'sparkles',
  'tag',
  'file',
  'search',
  'terminal',
  'activity',
  'target',
  'star',
  'compass',
  'zap',
  'clock',
] as const

export interface MindmapNode {
  /** 先序序号，与 mermaid 渲染出的 g.mindmap-node DOM 顺序一致 */
  index: number
  /** 源码行（0 起，块内偏移） */
  line: number
  /** 子树最后一行（含末尾装饰行与备注/图标注释行） */
  endLine: number
  indent: number
  depth: number
  shape: MindmapShape
  /** 扩展形状（%% 形状: xxx 注释行），非空时覆盖内联形状的显示，空串表示没有 */
  extShape: ExtShape | ''
  extShapeLine: number
  /** 形状前显式写出的 id；纯文本/无 id 形状为空串 */
  idText: string
  label: string
  /** 色调类名（mmd-c-*），来自节点后的 %% 色调: … 注释行，空串表示没有 */
  tone: string
  toneLine: number
  /** 备注文本，来自节点后的 %% 备注: … 注释行 */
  note: string
  noteLine: number
  /** 图标名，来自 %% 图标: … 注释行 */
  icon: string
  iconLine: number
  /** 拖动后的位置偏移（SVG 自然坐标），来自 %% 位置: dx,dy 注释行 */
  posX: number
  posY: number
  posLine: number
  /** 行尾空白，回写时原样保留 */
  tail: string
  raw: string
  parent: number
  children: number[]
}

export interface MindmapDoc {
  /** 块内容按 \n 切开，末尾为空串表示原本以换行结束 */
  lines: string[]
  nodes: MindmapNode[]
  root: number
  indentUnit: number
  /** 布局方向，来自 %% 布局: LR/RL/TB/BT 注释行，默认中心扩散 */
  direction: LayoutDirection
  directionLine: number
  /** mindmap 关键字所在行，插布局注释行时用 */
  mindmapLine: number
}

export type ParseResult =
  | { ok: true; doc: MindmapDoc }
  | { ok: false; reason: string }

export type MindmapEdit =
  | { ok: true; lines: string[]; focusLine: number }
  | { ok: false; reason: string }

interface ShapeHit {
  shape: Exclude<MindmapShape, 'default'>
  at: number
  open: string
  close: string
}

interface Token {
  shape: MindmapShape
  idText: string
  label: string
  tail: string
}

const SHAPE_ORDER: Exclude<MindmapShape, 'default'>[] = [
  'circle',
  'hexagon',
  'bang',
  'cloud',
  'rounded',
  'rect',
]

const ASCII_SHAPE_CHARS = /[\[\](){}]/

export function safePlainLabel(label: string): boolean {
  return (
    label === label.trim() &&
    !label.startsWith('::') &&
    !label.includes('"') &&
    !label.includes('%%') &&
    !/[\n\r]/.test(label) &&
    !ASCII_SHAPE_CHARS.test(label)
  )
}

function parseToken(bodyWithTail: string): Token | null {
  const full = bodyWithTail.replace(/\s+$/, '')
  const tail = bodyWithTail.slice(full.length)
  const body = full

  let hit: ShapeHit | null = null
  for (const shape of SHAPE_ORDER) {
    const spec = SHAPE_SPECS[shape]
    const at = body.indexOf(spec.open)
    if (at < 0 || !body.endsWith(spec.close)) continue
    const labelEnd = body.length - spec.close.length
    if (labelEnd < at + spec.open.length) continue
    if (!hit || at < hit.at || (at === hit.at && spec.open.length > hit.open.length)) {
      hit = { shape, at, open: spec.open, close: spec.close }
    }
  }

  if (hit) {
    let label = body.slice(hit.at + hit.open.length, body.length - hit.close.length)
    // Mermaid 允许用引号包住含特殊字符的标签；剥掉外层引号，避免二次编辑叠加引号
    if (label.length >= 2 && label.startsWith('"') && label.endsWith('"') && !label.slice(1, -1).includes('"')) {
      label = label.slice(1, -1)
    }
    return {
      shape: hit.shape,
      idText: body.slice(0, hit.at),
      label,
      tail,
    }
  }

  // 没有匹配到形状却出现形状符号或:::类名，说明是当前编辑器不认识的写法，宁可只读
  if (ASCII_SHAPE_CHARS.test(body) || body.includes(':::')) return null
  return { shape: 'default', idText: '', label: body, tail }
}

function isDecorationLine(line: string): boolean {
  return line.trimStart().startsWith('::')
}

// 色调、形状、备注与图标写在节点后的注释行里：mermaid 忽略 %% 注释，桌面端也不会被写坏
const TONE_LINE_RE = /^\s*%%\s*(?:色调|tone)\s*[:：]\s*(.*)$/i
const NOTE_LINE_RE = /^\s*%%\s*(?:备注|note)\s*[:：]\s*(.*)$/i
const ICON_LINE_RE = /^\s*%%\s*(?:图标|icon)\s*[:：]\s*(.*)$/i
const SHAPE_LINE_RE = /^\s*%%\s*(?:形状|shape)\s*[:：]\s*(.*)$/i
// 拖动位置：节点相对排版位置的偏移，单位是 SVG 自然坐标（放缩/折叠后仍然对得上）
const POS_LINE_RE = /^\s*%%\s*(?:位置|pos|position)\s*[:：]\s*(-?\d+)\s*[,，]\s*(-?\d+)\s*$/i
// 布局是整张图的属性，不受节点归属影响
const DIRECTION_LINE_RE = /^\s*%%\s*(?:布局|方向|layout|direction)\s*[:：]\s*(.*)$/i

function isMetaLine(line: string): boolean {
  return (
    TONE_LINE_RE.test(line) ||
    NOTE_LINE_RE.test(line) ||
    ICON_LINE_RE.test(line) ||
    SHAPE_LINE_RE.test(line) ||
    POS_LINE_RE.test(line)
  )
}

function parseDirection(value: string): LayoutDirection | null {
  const raw = value.trim()
  const v = raw.toUpperCase()
  if (v === 'TD') return 'TB'
  if (v === 'LR' || v === 'RL' || v === 'TB' || v === 'BT') return v
  if (v === 'RADIAL' || v === 'CENTER' || v === '中心' || raw === '中心扩散') return 'radial'
  return null
}

export function parseMindmap(src: string): ParseResult {
  if (!src.trim()) return { ok: false, reason: '图表源码为空' }
  const lines = src.split('\n')
  let sawMindmap = false
  let mindmapLine = 0
  let mindmapIndent = 0
  let firstNodeLine = -1
  let direction: LayoutDirection = 'radial'
  let directionLine = -1
  const metas: { line: number; indent: number; token: Token }[] = []

  for (let i = 0; i < lines.length; i++) {
    const raw = lines[i]
    const trimmed = raw.trim()
    if (!trimmed) continue
    const dirHit = DIRECTION_LINE_RE.exec(raw)
    if (dirHit) {
      const d = parseDirection(dirHit[1])
      // 布局是文档级配置，只认第一个节点之前、或不深于 mindmap 关键字缩进的注释行；
      // 节点内部说明里写的 %% 布局 不能把整张图带偏
      const indent = (/^[ \t]*/.exec(raw)?.[0] ?? '').length
      if (d && directionLine < 0 && (firstNodeLine < 0 || indent <= mindmapIndent)) {
        direction = d
        directionLine = i
      }
      continue
    }
    const lead = /^[ \t]*/.exec(raw)?.[0] ?? ''
    if (lead.includes('\t')) return { ok: false, reason: '缩进里含 Tab，Mermaid 脑图不接受' }
    if (!sawMindmap) {
      if (trimmed.startsWith('%%')) continue
      if (trimmed === 'mindmap') {
        sawMindmap = true
        mindmapLine = i
        mindmapIndent = lead.length
        continue
      }
      return { ok: false, reason: '不是 mindmap 图表' }
    }
    if (trimmed.startsWith('%%')) continue
    if (isDecorationLine(raw)) {
      if (firstNodeLine < 0) return { ok: false, reason: '装饰行出现在根节点之前' }
      continue
    }
    if (firstNodeLine < 0) firstNodeLine = i
    const token = parseToken(raw.slice(lead.length))
    if (!token) return { ok: false, reason: `第 ${i + 1} 行的写法暂不支持点击编辑` }
    metas.push({ line: i, indent: lead.length, token })
  }

  if (!sawMindmap) return { ok: false, reason: '不是 mindmap 图表' }
  if (metas.length === 0) return { ok: false, reason: '没有可编辑的节点' }

  const nodes: MindmapNode[] = []
  const stack: number[] = []
  for (const meta of metas) {
    while (stack.length && meta.indent <= nodes[stack[stack.length - 1]].indent) stack.pop()
    let parent = -1
    if (stack.length) {
      parent = stack[stack.length - 1]
    } else if (nodes.length > 0) {
      return { ok: false, reason: '存在多个根节点，Mermaid 不支持' }
    }
    const node: MindmapNode = {
      index: nodes.length,
      line: meta.line,
      endLine: meta.line,
      indent: meta.indent,
      depth: parent >= 0 ? nodes[parent].depth + 1 : 0,
      shape: meta.token.shape,
      extShape: '',
      extShapeLine: -1,
      idText: meta.token.idText,
      label: meta.token.label,
      tone: '',
      toneLine: -1,
      note: '',
      noteLine: -1,
      icon: '',
      iconLine: -1,
      posX: 0,
      posY: 0,
      posLine: -1,
      tail: meta.token.tail,
      raw: lines[meta.line],
      parent,
      children: [],
    }
    if (parent >= 0) nodes[parent].children.push(node.index)
    nodes.push(node)
    stack.push(node.index)
  }

  let indentUnit = 0
  for (const node of nodes) {
    if (node.parent < 0) continue
    const diff = node.indent - nodes[node.parent].indent
    if (diff <= 0) return { ok: false, reason: '缩进层级不合法' }
    indentUnit = indentUnit === 0 ? diff : Math.min(indentUnit, diff)
  }
  if (indentUnit === 0) indentUnit = 2

  // 色调/形状/备注/图标/位置行挂到它上面最近的那个节点：和 mermaid 的「装饰行作用于最近节点」语义一致
  let owner = -1
  for (let i = 0; i < lines.length; i++) {
    const tone = TONE_LINE_RE.exec(lines[i])
    const note = NOTE_LINE_RE.exec(lines[i])
    const icon = ICON_LINE_RE.exec(lines[i])
    const shapeHit = SHAPE_LINE_RE.exec(lines[i])
    const pos = POS_LINE_RE.exec(lines[i])
    if (!tone && !note && !icon && !shapeHit && !pos) continue
    while (owner + 1 < nodes.length && nodes[owner + 1].line < i) owner++
    if (owner < 0) continue
    if (tone) {
      nodes[owner].tone = tone[1].trim()
      nodes[owner].toneLine = i
    } else if (note) {
      nodes[owner].note = note[1].trim()
      nodes[owner].noteLine = i
    } else if (icon) {
      nodes[owner].icon = icon[1].trim()
      nodes[owner].iconLine = i
    } else if (shapeHit) {
      const ext = shapeHit[1].trim()
      if (isExtShape(ext)) {
        nodes[owner].extShape = ext
        nodes[owner].extShapeLine = i
      }
    } else if (pos) {
      nodes[owner].posX = Number(pos[1])
      nodes[owner].posY = Number(pos[2])
      nodes[owner].posLine = i
    }
  }

  const indentOf = (line: string) => /^ */.exec(line)?.[0].length ?? 0
  const computeEnd = (index: number): number => {
    const node = nodes[index]
    let last = node.line
    for (const child of node.children) last = Math.max(last, computeEnd(child))
    let end = last
    // 装饰行与色调/备注/图标行按「不浅于当前节点」认领，删除/移动节点时会跟着走
    while (
      end + 1 < lines.length &&
      (isDecorationLine(lines[end + 1]) || isMetaLine(lines[end + 1])) &&
      indentOf(lines[end + 1]) >= node.indent
    ) {
      end++
    }
    node.endLine = end
    return end
  }
  computeEnd(0)

  return { ok: true, doc: { lines, nodes, root: 0, indentUnit, direction, directionLine, mindmapLine } }
}

const MAX_LABEL = 500

function validateLabel(label: string): string | null {
  if (!label.trim()) return '节点名称不能为空'
  if (label.length > MAX_LABEL) return `节点名称不能超过 ${MAX_LABEL} 个字符`
  if (label.includes('"')) return '节点名称里不能包含英文双引号'
  if (label.includes('%%')) return '节点名称里不能包含 %%'
  if (/[\n\r]/.test(label)) return '节点名称不能换行'
  return null
}

function needsQuote(label: string): boolean {
  return ASCII_SHAPE_CHARS.test(label) || label !== label.trim() || label.startsWith('::')
}

function renderLine(node: MindmapNode, label: string, shape: MindmapShape): string {
  const indent = ' '.repeat(node.indent)
  if (shape === 'default') {
    if (!safePlainLabel(label)) throw new Error('纯文本节点名称里不能包含 ( ) [ ] { }')
    return indent + node.idText + label + node.tail
  }
  const spec = SHAPE_SPECS[shape]
  const body = needsQuote(label) ? `"${label}"` : label
  return indent + node.idText + spec.open + body + spec.close + node.tail
}

function singleLineEdit(doc: MindmapDoc, node: MindmapNode, line: string): MindmapEdit {
  const lines = doc.lines.slice()
  lines[node.line] = line
  return { ok: true, lines, focusLine: node.line }
}

function shiftIndent(lines: string[], from: number, to: number, delta: number): string[] {
  const out = lines.slice()
  for (let i = from; i <= to; i++) {
    if (!out[i].trim()) continue
    if (delta > 0) {
      out[i] = ' '.repeat(delta) + out[i]
    } else {
      let cut = 0
      while (cut < -delta && out[i][cut] === ' ') cut++
      out[i] = out[i].slice(cut)
    }
  }
  return out
}

export function renameNode(doc: MindmapDoc, index: number, label: string): MindmapEdit {
  const node = doc.nodes[index]
  if (!node) return { ok: false, reason: '节点不存在' }
  const bad = validateLabel(label)
  if (bad) return { ok: false, reason: bad }
  const shape = node.shape === 'default' && !safePlainLabel(label) ? 'rect' : node.shape
  try {
    return singleLineEdit(doc, node, renderLine(node, label, shape))
  } catch (e) {
    return { ok: false, reason: String((e as Error).message || e) }
  }
}

export function setShape(doc: MindmapDoc, index: number, shape: NodeShape): MindmapEdit {
  const node = doc.nodes[index]
  if (!node) return { ok: false, reason: '节点不存在' }
  if (isExtShape(shape)) {
    // 扩展形状只动注释行：内联形状留作标签载体（引号标签时也用得上），显示以注释行为准
    if (node.extShape === shape) return { ok: true, lines: doc.lines.slice(), focusLine: node.line }
    return metaEdit(doc, node, 'shape', shape)
  }
  if (node.shape === shape && !node.extShape) {
    return { ok: true, lines: doc.lines.slice(), focusLine: node.line }
  }
  let line: string
  try {
    line = renderLine(node, node.label, shape)
  } catch (e) {
    return { ok: false, reason: String((e as Error).message || e) }
  }
  const lines = doc.lines.slice()
  if (node.extShapeLine >= 0) lines.splice(node.extShapeLine, 1)
  lines[node.line] = line
  return { ok: true, lines, focusLine: node.line }
}

export function nodeShapeOf(node: MindmapNode): NodeShape {
  return node.extShape || node.shape
}

export const MAX_NOTE = 400
const ICON_RE = /^[A-Za-z][\w-]{0,23}$/

export function setTone(doc: MindmapDoc, index: number, tone: string): MindmapEdit {
  const node = doc.nodes[index]
  if (!node) return { ok: false, reason: '节点不存在' }
  const next = tone.trim()
  if (next && !CLASS_RE.test(next)) return { ok: false, reason: '色调名不合法' }
  if (next === node.tone) return { ok: true, lines: doc.lines.slice(), focusLine: node.line }
  return metaEdit(doc, node, 'tone', next)
}

/** 色调/形状/备注/图标/位置共用：有则原位替换（保留原缩进），无则插到节点行下一条，空值删行。 */
function metaEdit(
  doc: MindmapDoc,
  node: MindmapNode,
  kind: 'tone' | 'shape' | 'note' | 'icon' | 'pos',
  text: string,
): MindmapEdit {
  const at =
    kind === 'tone'
      ? node.toneLine
      : kind === 'shape'
        ? node.extShapeLine
        : kind === 'note'
          ? node.noteLine
          : kind === 'icon'
            ? node.iconLine
            : node.posLine
  const tag =
    kind === 'tone'
      ? '色调'
      : kind === 'shape'
        ? '形状'
        : kind === 'note'
          ? '备注'
          : kind === 'icon'
            ? '图标'
            : '位置'
  const lines = doc.lines.slice()
  if (!text) {
    if (at >= 0) lines.splice(at, 1)
    return { ok: true, lines, focusLine: node.line }
  }
  if (at >= 0) {
    const indent = /^\s*/.exec(lines[at])?.[0] ?? ''
    lines[at] = `${indent}%% ${tag}: ${text}`
    return { ok: true, lines, focusLine: at }
  }
  // 插在节点行正下方：解析按「最近节点」归属，删除节点时 endLine 也会认领它
  const insertAt = node.line + 1
  lines.splice(insertAt, 0, `${' '.repeat(node.indent + doc.indentUnit)}%% ${tag}: ${text}`)
  return { ok: true, lines, focusLine: insertAt }
}

export function setNote(doc: MindmapDoc, index: number, text: string): MindmapEdit {
  const node = doc.nodes[index]
  if (!node) return { ok: false, reason: '节点不存在' }
  // 注释必须单行；多余空白压掉，超长截断
  const next = text.replace(/[\r\n]+/g, ' ').replace(/\s+/g, ' ').trim().slice(0, MAX_NOTE)
  if (next === node.note) return { ok: true, lines: doc.lines.slice(), focusLine: node.line }
  return metaEdit(doc, node, 'note', next)
}

export function setIcon(doc: MindmapDoc, index: number, icon: string): MindmapEdit {
  const node = doc.nodes[index]
  if (!node) return { ok: false, reason: '节点不存在' }
  const next = icon.trim()
  if (next && !ICON_RE.test(next)) return { ok: false, reason: '图标名不合法' }
  if (next === node.icon) return { ok: true, lines: doc.lines.slice(), focusLine: node.line }
  return metaEdit(doc, node, 'icon', next)
}

export const MAX_POS = 4000

/** 拖到位后写回节点的 %% 位置 注释行；(0,0) 视为回到原位，删掉该行。 */
export function setNodePosition(doc: MindmapDoc, index: number, dx: number, dy: number): MindmapEdit {
  const node = doc.nodes[index]
  if (!node) return { ok: false, reason: '节点不存在' }
  const x = Math.round(dx)
  const y = Math.round(dy)
  if (!Number.isFinite(x) || !Number.isFinite(y) || Math.abs(x) > MAX_POS || Math.abs(y) > MAX_POS) {
    return { ok: false, reason: '拖得太远了，先松手再拖一次' }
  }
  if (x === node.posX && y === node.posY) return { ok: true, lines: doc.lines.slice(), focusLine: node.line }
  return metaEdit(doc, node, 'pos', x || y ? `${x},${y}` : '')
}

/** 清掉单个节点的拖动偏移，回到自动布局的位置。 */
export function resetNodePosition(doc: MindmapDoc, index: number): MindmapEdit {
  const node = doc.nodes[index]
  if (!node) return { ok: false, reason: '节点不存在' }
  if (node.posLine < 0) return { ok: true, lines: doc.lines.slice(), focusLine: node.line }
  const lines = doc.lines.slice()
  lines.splice(node.posLine, 1)
  return { ok: true, lines, focusLine: node.line }
}

/** 一次清掉整张图所有 %% 位置 行，全部回到自动布局。 */
export function resetAllPositions(doc: MindmapDoc): MindmapEdit {
  const at = doc.nodes
    .map((nd) => nd.posLine)
    .filter((line) => line >= 0)
    .sort((a, b) => b - a)
  if (!at.length) return { ok: true, lines: doc.lines.slice(), focusLine: -1 }
  const lines = doc.lines.slice()
  for (const line of at) lines.splice(line, 1)
  return { ok: true, lines, focusLine: doc.root >= 0 ? doc.nodes[doc.root].line : -1 }
}

/**
 * 节点所属的一级分支序号（mermaid 的 section 口径），根返回 -1。
 * 方向视图的配色要按它对齐放射视图：同一分支的两个视图必须同色。
 */
export function mindmapSection(doc: MindmapDoc, index: number): number {
  if (index === doc.root) return -1
  let cur = index
  while (doc.nodes[cur] && doc.nodes[cur].parent !== doc.root) cur = doc.nodes[cur].parent
  if (!doc.nodes[cur]) return -1
  return doc.nodes[doc.root].children.indexOf(cur)
}

/** 布局方向写成 mindmap 关键字下方的 %% 布局: LR 注释行，桌面端忽略注释，不受影响。 */
export function setDirection(doc: MindmapDoc, dir: LayoutDirection): MindmapEdit {
  if (dir === doc.direction) return { ok: true, lines: doc.lines.slice(), focusLine: doc.mindmapLine }
  const lines = doc.lines.slice()
  if (doc.directionLine >= 0) {
    if (dir === 'radial') lines.splice(doc.directionLine, 1)
    else lines[doc.directionLine] = `%% 布局: ${dir}`
    return { ok: true, lines, focusLine: doc.mindmapLine }
  }
  if (dir === 'radial') return { ok: true, lines, focusLine: doc.mindmapLine }
  lines.splice(doc.mindmapLine + 1, 0, `%% 布局: ${dir}`)
  return { ok: true, lines, focusLine: doc.mindmapLine }
}

export function addChild(doc: MindmapDoc, index: number, label = '新节点'): MindmapEdit {
  const node = doc.nodes[index]
  if (!node) return { ok: false, reason: '节点不存在' }
  const bad = validateLabel(label)
  if (bad) return { ok: false, reason: bad }
  const lines = doc.lines.slice()
  const at = node.endLine + 1
  const indent = node.indent + doc.indentUnit
  lines.splice(at, 0, ' '.repeat(indent) + label)
  return { ok: true, lines, focusLine: at }
}

export function addSibling(doc: MindmapDoc, index: number, label = '新节点'): MindmapEdit {
  const node = doc.nodes[index]
  if (!node) return { ok: false, reason: '节点不存在' }
  if (node.parent < 0) return { ok: false, reason: '根节点不能加同级' }
  const bad = validateLabel(label)
  if (bad) return { ok: false, reason: bad }
  const lines = doc.lines.slice()
  const at = node.endLine + 1
  lines.splice(at, 0, ' '.repeat(node.indent) + label)
  return { ok: true, lines, focusLine: at }
}

export function deleteNode(doc: MindmapDoc, index: number): MindmapEdit {
  const node = doc.nodes[index]
  if (!node) return { ok: false, reason: '节点不存在' }
  if (node.parent < 0) return { ok: false, reason: '根节点不能删除' }
  const lines = doc.lines.slice()
  lines.splice(node.line, node.endLine - node.line + 1)
  return { ok: true, lines, focusLine: -1 }
}

export function moveNode(doc: MindmapDoc, index: number, delta: -1 | 1): MindmapEdit {
  const node = doc.nodes[index]
  if (!node) return { ok: false, reason: '节点不存在' }
  if (node.parent < 0) return { ok: false, reason: '根节点不能移动' }
  const siblings = doc.nodes[node.parent].children
  const pos = siblings.indexOf(index)
  const target = pos + delta
  if (target < 0 || target >= siblings.length) {
    return { ok: false, reason: delta < 0 ? '已经是第一个子节点' : '已经是最后一个子节点' }
  }
  const other = doc.nodes[siblings[target]]
  const lines = doc.lines.slice()
  if (delta < 0) {
    const otherBlock = lines.slice(other.line, other.endLine + 1)
    const gap = lines.slice(other.endLine + 1, node.line)
    const nodeBlock = lines.slice(node.line, node.endLine + 1)
    lines.splice(other.line, node.endLine - other.line + 1, ...nodeBlock, ...gap, ...otherBlock)
    return { ok: true, lines, focusLine: other.line }
  }
  const nodeBlock = lines.slice(node.line, node.endLine + 1)
  const gap = lines.slice(node.endLine + 1, other.line)
  const otherBlock = lines.slice(other.line, other.endLine + 1)
  lines.splice(node.line, other.endLine - node.line + 1, ...otherBlock, ...gap, ...nodeBlock)
  return { ok: true, lines, focusLine: node.line + otherBlock.length + gap.length }
}

export function indentNode(doc: MindmapDoc, index: number): MindmapEdit {
  const node = doc.nodes[index]
  if (!node) return { ok: false, reason: '节点不存在' }
  if (node.parent < 0) return { ok: false, reason: '根节点不能缩进' }
  const siblings = doc.nodes[node.parent].children
  const pos = siblings.indexOf(index)
  if (pos <= 0) return { ok: false, reason: '前面没有同级节点，无法缩进' }
  const prev = doc.nodes[siblings[pos - 1]]
  const target = prev.indent + doc.indentUnit
  const delta = target > node.indent ? target - node.indent : doc.indentUnit
  return { ok: true, lines: shiftIndent(doc.lines, node.line, node.endLine, delta), focusLine: node.line }
}

export function outdentNode(doc: MindmapDoc, index: number): MindmapEdit {
  const node = doc.nodes[index]
  if (!node) return { ok: false, reason: '节点不存在' }
  if (node.parent < 0) return { ok: false, reason: '根节点不能反缩进' }
  const parent = doc.nodes[node.parent]
  if (parent.parent < 0) return { ok: false, reason: '已经是根节点的子节点，再提升会出现多个根' }
  const blockLen = node.endLine - node.line + 1
  const block = doc.lines.slice(node.line, node.endLine + 1)
  const shifted = shiftIndent(block, 0, block.length - 1, parent.indent - node.indent)
  const lines = doc.lines.slice()
  const insertAt = parent.endLine + 1 - blockLen
  lines.splice(node.line, blockLen)
  lines.splice(insertAt, 0, ...shifted)
  return { ok: true, lines, focusLine: insertAt }
}

// ===== 视图裁剪：收起/展开子树（只影响渲染，不改源码） =====

export interface MindmapView {
  /** 仍然可见的节点下标，先序，与渲染出的 g.mindmap-node DOM 顺序一致 */
  visible: number[]
  /** 裁掉折叠子树后的源码，交给 mermaid 重新排版 */
  src: string
  /** 可见且有子节点的下标 → 被它藏起来的后代数量 */
  hidden: Map<number, number>
}

/**
 * 折叠状态的身份用「节点源码行去掉缩进后的文本」。
 * 移 node、改缩进、在别处增删都不会让它错位；只有改名/换形状会让这一行变化，调用方负责把标记带过去。
 */
export function collapseKey(node: MindmapNode): string {
  return node.raw.trim()
}

export function countSubtree(doc: MindmapDoc, index: number): number {
  let total = 0
  for (const child of doc.nodes[index].children) total += 1 + countSubtree(doc, child)
  return total
}

export function mindmapView(doc: MindmapDoc, collapsed: Set<string>): MindmapView {
  const visible: number[] = []
  const shown = new Set<number>()
  const hidden = new Map<number, number>()
  const dropped = new Set<number>()
  for (const node of doc.nodes) {
    const parent = node.parent >= 0 ? doc.nodes[node.parent] : null
    const isShown = !parent || (shown.has(parent.index) && !collapsed.has(collapseKey(parent)))
    if (!isShown) {
      for (let l = node.line; l <= node.endLine; l++) dropped.add(l)
      continue
    }
    shown.add(node.index)
    visible.push(node.index)
    if (collapsed.has(collapseKey(node)) && node.children.length > 0) {
      hidden.set(node.index, countSubtree(doc, node.index))
    }
  }
  const src = doc.lines.filter((_, i) => !dropped.has(i)).join('\n')
  return { visible, src, hidden }
}

/**
 * 逐级收/展一次所涉及的节点源码行。
 *
 * 收起：只动当前可见、已展开、且不是根的最深那批分支——每按一次正好藏掉最下面一层。
 * 展开：只动已折叠的可见分支里最浅那批——每按一次正好露出上面的一层，而不是一次放完整张图。
 */
export function stepFoldKeys(doc: MindmapDoc, collapsed: Set<string>, dir: 'in' | 'out'): string[] {
  const { visible } = mindmapView(doc, collapsed)
  if (dir === 'in') {
    const cand = visible.filter((i) => {
      const n = doc.nodes[i]
      return n.depth > 0 && n.children.length > 0 && !collapsed.has(collapseKey(n))
    })
    if (!cand.length) return []
    const deepest = Math.max(...cand.map((i) => doc.nodes[i].depth))
    return cand.filter((i) => doc.nodes[i].depth === deepest).map((i) => collapseKey(doc.nodes[i]))
  }
  const folded = visible.filter((i) => {
    const n = doc.nodes[i]
    return n.children.length > 0 && collapsed.has(collapseKey(n))
  })
  if (!folded.length) return []
  const shallowest = Math.min(...folded.map((i) => doc.nodes[i].depth))
  return folded.filter((i) => doc.nodes[i].depth === shallowest).map((i) => collapseKey(doc.nodes[i]))
}

/** 只留一级：根和它的一级子节点全在，更深的分支一律收起。 */
export function skeletonKeys(doc: MindmapDoc): string[] {
  return doc.nodes.filter((n) => n.depth >= 1 && n.children.length > 0).map(collapseKey)
}

export interface FenceMatch {
  from: number
  to: number
  content: string
}

/**
 * 在整篇编辑区文本里找出内容等于 content 的 mermaid 围栏块。
 * 用内容而不是行号定位：预览有 220ms 防抖，行号可能是旧快照。
 */
export function findMermaidFences(text: string, content: string): FenceMatch[] {
  const lines = text.split('\n')
  const offsets: number[] = []
  let acc = 0
  for (const line of lines) {
    offsets.push(acc)
    acc += line.length + 1
  }
  const wanted = content.replace(/\n$/, '')
  const found: FenceMatch[] = []
  for (let i = 0; i < lines.length; i++) {
    const open = /^(\s*)(`{3,}|~{3,})\s*mermaid\b/i.exec(lines[i])
    if (!open) continue
    const fenceChar = open[2][0]
    const fenceLen = open[2].length
    for (let j = i + 1; j < lines.length; j++) {
      const trimmed = lines[j].trim()
      if (trimmed.length < fenceLen) continue
      let ok = true
      for (let k = 0; k < trimmed.length; k++) {
        if (trimmed[k] !== fenceChar) {
          ok = false
          break
        }
      }
      if (!ok) continue
      const from = offsets[i] + lines[i].length + 1
      const to = offsets[j]
      const block = text.slice(from, to)
      if (block === content || block.replace(/\n$/, '') === wanted) {
        found.push({ from, to, content: block })
      }
      i = j
      break
    }
  }
  return found
}
