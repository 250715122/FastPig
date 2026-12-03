/**
 * 放射视图里的扩展形状叠层。
 *
 * mindmap 只认 7 种内联形状，%% 形状: xxx 的扩展形状靠这里画：
 * 在节点 g 里插一条 path（盖住原位底色，位于文字之下），再把 mermaid 自己画的底色隐掉。
 * 填充/描边照抄底色的计算样式，色调叠加层照常生效，轮廓样式保持一致。
 */

import type { ExtShape } from './mindmap'

const NS = 'http://www.w3.org/2000/svg'

function roundRect(x: number, y: number, w: number, h: number, r: number): string {
  const rr = Math.max(0, Math.min(r, w / 2, h / 2))
  return [
    `M ${x + rr} ${y}`,
    `H ${x + w - rr}`,
    `A ${rr} ${rr} 0 0 1 ${x + w} ${y + rr}`,
    `V ${y + h - rr}`,
    `A ${rr} ${rr} 0 0 1 ${x + w - rr} ${y + h}`,
    `H ${x + rr}`,
    `A ${rr} ${rr} 0 0 1 ${x} ${y + h - rr}`,
    `V ${y + rr}`,
    `A ${rr} ${rr} 0 0 1 ${x + rr} ${y}`,
    'Z',
  ].join(' ')
}

export function extShapePath(shape: ExtShape, x: number, y: number, w: number, h: number): string {
  const cx = x + w / 2
  const cy = y + h / 2
  switch (shape) {
    case 'stadium':
      return roundRect(x, y, w, h, h / 2)
    case 'diamond':
      return `M ${cx} ${y} L ${x + w} ${cy} L ${cx} ${y + h} L ${x} ${cy} Z`
    case 'cylinder': {
      const ry = Math.min(h / 4, 9)
      return [
        `M ${x} ${y + ry}`,
        `A ${w / 2} ${ry} 0 0 1 ${x + w} ${y + ry}`,
        `V ${y + h - ry}`,
        `A ${w / 2} ${ry} 0 0 1 ${x} ${y + h - ry}`,
        'Z',
        // 顶面那条下半弧，让轮廓读起来是个圆柱
        `M ${x} ${y + ry}`,
        `A ${w / 2} ${ry} 0 0 0 ${x + w} ${y + ry}`,
      ].join(' ')
    }
    case 'subroutine': {
      const inset = Math.min(6, w / 5)
      return [
        roundRect(x, y, w, h, 2),
        `M ${x + inset} ${y} V ${y + h}`,
        `M ${x + w - inset} ${y} V ${y + h}`,
      ].join(' ')
    }
    case 'double-circle': {
      const outer = roundRect(x, y, w, h, h / 2)
      const inner = roundRect(x + 4, y + 4, w - 8, h - 8, Math.max(2, h / 2 - 4))
      return `${outer} ${inner}`
    }
    case 'parallelogram': {
      const dx = Math.min(w * 0.2, h * 0.6)
      return `M ${x + dx} ${y} H ${x + w} L ${x + w - dx} ${y + h} H ${x} Z`
    }
    case 'trapezoid': {
      const dx = Math.min(w * 0.16, h * 0.5)
      return `M ${x + dx} ${y} H ${x + w - dx} L ${x + w} ${y + h} H ${x} Z`
    }
    case 'asymmetric': {
      const dx = Math.min(w * 0.16, h * 0.6)
      return `M ${x + dx} ${y} H ${x + w} V ${y + h} H ${x + dx} L ${x} ${cy} Z`
    }
    case 'document': {
      const wave = Math.min(8, h / 4)
      return [
        `M ${x} ${y}`,
        `H ${x + w}`,
        `V ${y + h - wave}`,
        `C ${x + w * 0.8} ${y + h + wave * 0.4}, ${x + w * 0.62} ${y + h - wave * 2}, ${cx} ${y + h - wave}`,
        `S ${x + w * 0.16} ${y + h + wave * 0.4}, ${x} ${y + h - wave}`,
        'Z',
      ].join(' ')
    }
  }
}

/** 幂等：同一个节点重复挂壳只画一次。 */
export function paintExtShape(el: SVGGElement, shape: ExtShape): void {
  if (el.querySelector(':scope > .mmd-xshape')) return
  const bg = el.querySelector<SVGElement>(':scope > .node-bkg, :scope > .label-container')
  if (!bg) return
  const bbox = (bg as SVGGraphicsElement).getBBox()
  if (!(bbox.width > 0) || !(bbox.height > 0)) return

  // 菱形/斜框/梯形的文字角会顶出原位框，横向留一点；但 mermaid 给节点留的间距只有
  // 十来像素，外扩太多会压到相邻节点上，所以按行高的一小部分收着留
  const sidePad =
    shape === 'diamond' || shape === 'parallelogram' || shape === 'trapezoid'
      ? Math.max(bbox.height * 0.28, bbox.width * 0.08)
      : 3

  const style = getComputedStyle(bg)
  const path = document.createElementNS(NS, 'path')
  path.setAttribute(
    'd',
    extShapePath(shape, bbox.x - sidePad, bbox.y - 3, bbox.width + sidePad * 2, bbox.height + 6),
  )
  path.setAttribute('class', 'mmd-xshape')
  path.style.fill = style.fill && style.fill !== 'none' ? style.fill : 'transparent'
  path.style.stroke = style.stroke && style.stroke !== 'none' ? style.stroke : 'none'
  path.style.strokeWidth = style.strokeWidth || '1px'
  if (style.strokeDasharray && style.strokeDasharray !== 'none') {
    path.style.strokeDasharray = style.strokeDasharray
  }
  path.style.pointerEvents = 'none'

  const label = el.querySelector(':scope > .label')
  if (label) el.insertBefore(path, label)
  else el.appendChild(path)
  bg.style.opacity = '0'
}
