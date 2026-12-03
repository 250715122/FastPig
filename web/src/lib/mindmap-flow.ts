/**
 * 脑图的方向视图：把 mindmap 树按可见节点换算成 mermaid flowchart 源码。
 *
 * mindmap 布局固定为中心放射、也没有方向配置，所以根在左/右/上/下这几种视角
 * 改用 flowchart 的 LR/RL/TB/BT 渲染。节点 id 固定写成 mm<完整源码下标>，
 * 渲染出的 g.node id 形如 <renderId>-flowchart-mm12-3，叠层和点击编辑靠它找回源码节点。
 * 形状也都映射到 flowchart 原生语法，扩展形状（%% 形状 注释行）在这里不用叠层。
 */

import { mindmapView, type LayoutDirection, type MindmapDoc, type MindmapView, type NodeShape } from './mindmap.ts'

export type FlowDirection = Exclude<LayoutDirection, 'radial'>

export interface MindmapFlowView extends MindmapView {
  direction: FlowDirection
}

function escapeLabel(label: string): string {
  // flowchart 的引号标签里双引号写成实体；<br/> 之类的标签原样保留
  return label.replace(/"/g, '#quot;')
}

function nodeToken(index: number, label: string, shape: NodeShape): string {
  const id = `mm${index}`
  const text = `"${escapeLabel(label)}"`
  switch (shape) {
    case 'default':
    case 'rect':
      return `${id}[${text}]`
    case 'rounded':
      return `${id}(${text})`
    case 'circle':
      return `${id}((${text}))`
    case 'hexagon':
      return `${id}{{${text}}}`
    case 'bang':
      return `${id}@{ shape: bang, label: ${text} }`
    case 'cloud':
      return `${id}@{ shape: cloud, label: ${text} }`
    case 'stadium':
      return `${id}([${text}])`
    case 'diamond':
      return `${id}{${text}}`
    case 'cylinder':
      return `${id}[(${text})]`
    case 'subroutine':
      return `${id}[[${text}]]`
    case 'double-circle':
      return `${id}(((${text})))`
    case 'parallelogram':
      return `${id}[/${text}/]`
    case 'trapezoid':
      return `${id}[/${text}\\]`
    case 'asymmetric':
      return `${id}>${text}]`
    case 'document':
      return `${id}@{ shape: doc, label: ${text} }`
  }
}

export function mindmapFlowView(
  doc: MindmapDoc,
  collapsed: Set<string>,
  direction: FlowDirection,
): MindmapFlowView {
  const view = mindmapView(doc, collapsed)
  const shown = new Set(view.visible)
  const lines = [`graph ${direction}`]
  for (const i of view.visible) {
    const node = doc.nodes[i]
    lines.push(`  ${nodeToken(i, node.label, node.extShape || node.shape)}`)
  }
  for (const i of view.visible) {
    const parent = doc.nodes[i].parent
    if (parent >= 0 && shown.has(parent)) lines.push(`  mm${parent} --- mm${i}`)
  }
  return { ...view, src: lines.join('\n'), direction }
}

/** 渲染出来的 g.node id：<renderId>-flowchart-mm<节点下标>-<序号> */
const FLOW_NODE_ID = /flowchart-mm(\d+)-\d+$/

/** 按可见节点顺序取出每张图对应的 g.node；缺任何一个都返回 null，调用方降级只读。 */
export function collectFlowNodes(svgRoot: ParentNode, visible: number[]): SVGGElement[] | null {
  const byIndex = new Map<number, SVGGElement>()
  for (const el of Array.from(svgRoot.querySelectorAll<SVGGElement>('g.node'))) {
    const hit = FLOW_NODE_ID.exec(el.id)
    if (hit) byIndex.set(Number(hit[1]), el)
  }
  const els: SVGGElement[] = []
  for (const i of visible) {
    const el = byIndex.get(i)
    if (!el) return null
    els.push(el)
  }
  return els
}

/** 折叠徽标挂在子节点那一侧 */
export function flowFoldSide(direction: FlowDirection): 'left' | 'right' | 'down' | 'up' {
  return direction === 'LR' ? 'right' : direction === 'RL' ? 'left' : direction === 'TB' ? 'down' : 'up'
}
