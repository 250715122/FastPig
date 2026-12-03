import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type MouseEvent } from 'react'
import { useStore } from '../lib/store'
import { Icon } from './Icons'
import {
  extractToc,
  renderMarkdown,
  renderMermaidIn,
  renderMermaidSvg,
  sampleMindmapPalette,
  sectionRange,
} from '../lib/markdown'
import { byteLength, splitHeader } from '../lib/format'
import { useFind } from '../lib/find'
import { getEditorView } from '../lib/editor-bridge'
import {
  DIRECTION_NAMES,
  addChild,
  addSibling,
  collapseKey,
  countSubtree,
  deleteNode,
  findMermaidFences,
  indentNode,
  mindmapSection,
  mindmapView,
  moveNode,
  outdentNode,
  parseMindmap,
  renameNode,
  resetAllPositions,
  resetNodePosition,
  setDirection,
  setIcon,
  setNodePosition,
  setNote,
  setShape,
  setTone,
  skeletonKeys,
  stepFoldKeys,
  type LayoutDirection,
  type MindmapDoc,
  type MindmapEdit,
} from '../lib/mindmap'
import { collectFlowNodes, flowFoldSide, mindmapFlowView } from '../lib/mindmap-flow'
import {
  forgetMindmapView,
  forgetMindmapViews,
  mindmapJustPanned,
  mountMindmapStage,
  type StageNode,
} from '../lib/mindmap-stage'
import MindmapToolbar from './MindmapToolbar'

/** 找到正文里离目标行最近的块元素，用于滚动同步与精确跳转。 */
function nearestBlock(root: HTMLElement, line: number): HTMLElement | null {
  const nodes = Array.from(root.querySelectorAll<HTMLElement>('[data-line]'))
  let best: HTMLElement | null = null
  let bestLine = -1
  for (const n of nodes) {
    const l = Number(n.dataset.line ?? '-1')
    if (Number.isNaN(l) || l > line) continue
    if (l >= bestLine) {
      bestLine = l
      best = n
    }
  }
  return best ?? nodes[0] ?? null
}

type HighlightRegistryLike = { set: (name: string, value: unknown) => void; delete: (name: string) => void }
type HighlightCtor = new (...ranges: Range[]) => unknown

interface MmdSelection {
  wrap: HTMLElement
  el: SVGGElement
  src: string
  doc: MindmapDoc
  nodeIndex: number
  seq: number
  autoRename: boolean
  folded: boolean
}

interface PendingSelection {
  wrapIndex: number
  line: number
  rename: boolean
}

const EMPTY_FOLD = new Set<string>()

export default function PreviewPane() {
  const editorText = useStore((s) => s.editorText)
  const currentKey = useStore((s) => s.currentKey)
  const detail = useStore((s) => s.detail)
  const unlockedKeys = useStore((s) => s.unlockedKeys)
  const caretLine = useStore((s) => s.caretLine)
  const jump = useStore((s) => s.jump)
  const theme = useStore((s) => s.theme)
  const viewMode = useStore((s) => s.viewMode)
  const system = useStore((s) => s.system)
  const setPrivateTarget = useStore((s) => s.setPrivateTarget)
  const requestJump = useStore((s) => s.requestJump)
  const toast = useStore((s) => s.toast)

  const findOpen = useFind((s) => s.open)
  const findQuery = useFind((s) => s.query)
  const findCase = useFind((s) => s.caseSensitive)
  const findIndex = useFind((s) => s.index)
  const reportFind = useFind((s) => s.report)
  const findScrolledRef = useRef('')
  const findFallbackRef = useRef<HTMLElement | null>(null)

  const scrollRef = useRef<HTMLDivElement>(null)
  const innerRef = useRef<HTMLElement>(null)
  const shownKeyRef = useRef<string | null>(currentKey)
  const userScrollAt = useRef(0)
  /** 脑图改完的那一会儿：正文要整体重排，光标跟随式滚动会把人从图上拽走，先把位置按住 */
  const keepScroll = useRef<{ top: number; until: number } | null>(null)
  /** 第 k 张脑图外壳上一次量到的高度（按笔记分开记）：正文一改，React 会把 wrap 换成空壳再换成裸图，高度来回跳就是页面抖一下 */
  const mmdHeights = useRef(new Map<string, number>())
  /** 上一版外壳的静态副本：新外壳画好之前先盖回去，裸 mermaid 那版布局和缩放不露脸 */
  const mmdGhostRef = useRef(new Map<string, { html: string; sl: number; st: number }>())
  const [shownBody, setShownBody] = useState('')
  const [fullOverride, setFullOverride] = useState(false)
  const [sectioned, setSectioned] = useState(false)
  const [progress, setProgress] = useState(0)
  const [lightbox, setLightbox] = useState<string | null>(null)
  const [mmdSel, setMmdSel] = useState<MmdSelection | null>(null)
  const [mmdEpoch, setMmdEpoch] = useState(0)
  // 哪一张脑图正铺满屏幕（按 DOM 里的序号），null 表示没有
  const [mmdFull, setMmdFull] = useState<number | null>(null)
  const mmdSeqRef = useRef(0)
  const pendingMmdRef = useRef<PendingSelection | null>(null)
  const undoMmdRef = useRef<{ before: string; after: string }[]>([])
  /** 折叠状态：`${笔记 key}\0${第几张图}` → 被折叠节点的源码行文本 */
  const mmdCollapsedRef = useRef(new Map<string, Set<string>>())
  /** 当前 DOM 里第 k 个 g.mindmap-node 对应完整源码里的第几个节点 */
  const mmdViewRef = useRef(new WeakMap<HTMLElement, number[]>())
  /** 容器里现在这张 SVG 是由哪份源码渲染出来的，决定要不要重画 */
  const mmdRenderedRef = useRef(new WeakMap<HTMLElement, string>())
  /** 每个 wrap 上排队执行的装饰任务 */
  const mmdBusyRef = useRef(new WeakMap<HTMLElement, Promise<void>>())
  const mmdSelRef = useRef<MmdSelection | null>(null)
  mmdSelRef.current = mmdSel
  const mmdFullRef = useRef<number | null>(null)
  mmdFullRef.current = mmdFull
  /** 外壳里的全局换向/节点拖动/还原位置回调，挂在 ref 上避免每次正文重渲染都换掉外壳闭包 */
  const stageActionRef = useRef<{
    direction: (wrap: HTMLElement, dir: LayoutDirection) => void
    move: (wrap: HTMLElement, index: number, dx: number, dy: number) => boolean
    resetPositions: (wrap: HTMLElement) => void
    blocked: () => void
  } | null>(null)

  const { key: liveKey, desc: liveDesc, rest: body } = splitHeader(editorText)
  const locked = detail?.meta.encrypted ? !unlockedKeys.includes(detail.meta.key) : false

  // 打字时节流渲染；换笔记时立刻刷新，避免闪出上一篇的内容
  useEffect(() => {
    if (shownKeyRef.current !== currentKey) {
      shownKeyRef.current = currentKey
      setShownBody(body)
      setFullOverride(false)
      setSectioned(false)
      setProgress(0)
      if (scrollRef.current) scrollRef.current.scrollTop = 0
      return
    }
    const t = window.setTimeout(() => setShownBody(body), 220)
    return () => window.clearTimeout(t)
  }, [body, currentKey])

  const sizeKb = useMemo(() => byteLength(shownBody) / 1024, [shownBody])
  const onKb = system?.previewSectionOnKb ?? 50
  const offKb = system?.previewSectionOffKb ?? 45

  useEffect(() => {
    if (sizeKb >= onKb) setSectioned(true)
    else if (sizeKb < offKb) setSectioned(false)
  }, [sizeKb, onKb, offKb])

  const fullToc = useMemo(() => extractToc(shownBody), [shownBody])
  const totalLines = useMemo(() => shownBody.split('\n').length, [shownBody])
  const caretBodyLine = Math.max(0, caretLine - 1)

  const range = useMemo(() => {
    if (!sectioned || fullOverride) return null
    return sectionRange(fullToc, caretBodyLine, totalLines)
  }, [sectioned, fullOverride, fullToc, caretBodyLine, totalLines])

  const offset = range?.from ?? 0
  const sliceTo = range?.to ?? -1
  const html = useMemo(() => {
    if (locked) return ''
    const src = sliceTo >= 0 ? shownBody.split('\n').slice(offset, sliceTo).join('\n') : shownBody
    return renderMarkdown(src, currentKey).html
  }, [shownBody, currentKey, offset, sliceTo, locked])

  // ===== 脑图视图：折叠裁剪 + 拖拽/缩放外壳 =====

  const foldKey = useCallback((wrapIndex: number) => `${currentKey ?? ''}\u0000${wrapIndex}`, [currentKey])
  /** 全屏和窗口内的可用尺寸差很多，缩放/平移记忆分开存，来回切换不会互相顶掉视图 */
  const stageKey = useCallback(
    (wrapIndex: number) => (mmdFullRef.current === wrapIndex ? `${foldKey(wrapIndex)}\u0000f` : foldKey(wrapIndex)),
    [foldKey],
  )
  const collapsedFor = useCallback(
    (wrapIndex: number, create = false): Set<string> => {
      const key = foldKey(wrapIndex)
      let set = mmdCollapsedRef.current.get(key)
      if (!set && create) {
        set = new Set<string>()
        mmdCollapsedRef.current.set(key, set)
      }
      return set ?? EMPTY_FOLD
    },
    [foldKey],
  )

  /** 摘掉重画期间盖着的上一版外壳 */
  const clearGhost = useCallback((wrap: HTMLElement) => {
    wrap.removeAttribute('data-mmd-pending')
    wrap.querySelector(':scope > .mmd-ghost')?.remove()
  }, [])

  const applyDecorate = useCallback(
    async (wrap: HTMLElement, wrapIndex: number) => {
      const src = wrap.querySelector('.mermaid-src')?.textContent ?? ''
      const parsed = parseMindmap(src)
      const holder = wrap.querySelector<HTMLElement>('.mermaid')
      // 覆盖渲染会让外壳连着 svg 一起消失，降级时不能留下悬空的控制条
      const demote = () => {
        clearGhost(wrap)
        wrap.classList.remove('mmd-full')
        if (mmdFullRef.current === wrapIndex) setMmdFull(null)
        wrap.dataset.mmdEditable = 'false'
        delete wrap.dataset.mmdFlow
        wrap.querySelectorAll(':scope > .mmd-viewbar').forEach((el) => el.remove())
        wrap.querySelector('.mmd-viewport')?.remove()
      }
      if (!parsed.ok || !holder || !holder.querySelector('svg')) {
        demote()
        return
      }
      const isFull = mmdFullRef.current === wrapIndex
      // 先落类名再挂外壳：fit 按全屏后的宽度算，否则进全屏还是窗口里那套缩放
      wrap.classList.toggle('mmd-full', isFull)
      const doc = parsed.doc
      if (!mmdRenderedRef.current.has(holder)) mmdRenderedRef.current.set(holder, src)
      const view = mindmapView(doc, collapsedFor(wrapIndex))
      const flowDir = doc.direction === 'radial' ? null : doc.direction
      const flow = flowDir ? mindmapFlowView(doc, collapsedFor(wrapIndex), flowDir) : null
      const renderSrc = flow ? flow.src : view.src
      // 容器里现成的 SVG 可能来自上一次的裁剪或另一种布局，换源时要重画
      if (renderSrc !== mmdRenderedRef.current.get(holder)) {
        const svg = await renderMermaidSvg(renderSrc, theme)
        if (svg) {
          holder.innerHTML = svg
          mmdRenderedRef.current.set(holder, renderSrc)
          const el = holder.querySelector<SVGSVGElement>('svg')
          if (el) {
            el.style.maxWidth = 'none'
            el.removeAttribute('height')
          }
        }
      }
      const visible = flow ? flow.visible : view.visible
      const els = flow
        ? collectFlowNodes(holder, visible)
        : Array.from(holder.querySelectorAll<SVGGElement>('g.mindmap-node'))
      if (!els || els.length !== visible.length || visible.length === 0) {
        demote()
        return
      }
      wrap.dataset.mmdEditable = 'true'
      wrap.dataset.mmdFlow = flow ? '1' : '0'
      mmdViewRef.current.set(wrap, visible)
      const nodes: StageNode[] = visible.map((i) => ({
        index: i,
        parent: doc.nodes[i].parent,
        hasChildren: doc.nodes[i].children.length > 0,
        collapsed: view.hidden.has(i),
        hiddenCount: view.hidden.get(i) ?? 0,
        icon: doc.nodes[i].icon,
        note: doc.nodes[i].note,
        tone: doc.nodes[i].tone,
        // 方向视图里扩展形状由 mermaid 自己画好，不再叠层
        extShape: flow ? '' : doc.nodes[i].extShape,
        section: mindmapSection(doc, i),
        depth: doc.nodes[i].depth,
        posX: doc.nodes[i].posX,
        posY: doc.nodes[i].posY,
      }))
      const palette = flow ? await sampleMindmapPalette(theme) : null
      // 采样期间外壳可能已被下一次装饰顶掉，旧的别再挂上去
      if (!wrap.isConnected) return
      mountMindmapStage(wrap, {
        stateKey: stageKey(wrapIndex),
        collapsible: true,
        nodes,
        els: flow ? els : undefined,
        foldSide: flow ? flowFoldSide(flow.direction) : 'auto',
        fullscreen: isFull,
        flow: !!flow,
        palette,
        direction: doc.direction,
        hasPositions: doc.nodes.some((nd) => nd.posLine >= 0),
        onDirection: (dir) => stageActionRef.current?.direction(wrap, dir),
        onResetPositions: () => stageActionRef.current?.resetPositions(wrap),
        onNodeMove: (index, dx, dy) => stageActionRef.current?.move(wrap, index, dx, dy) ?? false,
        onNodeBlocked: () => stageActionRef.current?.blocked(),
        onToggle: (index) => void foldActionRef.current?.toggle(wrap, wrapIndex, index),
        onFoldStep: (dir) => void foldActionRef.current?.step(wrap, wrapIndex, dir),
        onSkeleton: () => void foldActionRef.current?.skeleton(wrap, wrapIndex),
        onExpandAll: () => void foldActionRef.current?.all(wrap, wrapIndex),
        onFullscreen: () => void foldActionRef.current?.fullscreen(wrapIndex),
      })
      // 新外壳已就位，把临时盖着的旧图摘掉
      clearGhost(wrap)
    },
    [clearGhost, collapsedFor, stageKey, theme],
  )

  /** 冻结一份当前外壳：控制条 + 画布 + 缩放后的尺寸，平移位置单独记，盖上去才能对得上（全屏那张也要，副本按全屏布局铺） */
  const snapshotGhost = useCallback((wrap: HTMLElement, key: string) => {
    const vp = wrap.querySelector<HTMLElement>(':scope > .mermaid > .mmd-viewport')
    if (!vp) return
    const bar = wrap.querySelector(':scope > .mmd-viewbar')
    mmdGhostRef.current.set(key, {
      html: `${bar?.outerHTML ?? ''}<div class="mermaid">${vp.outerHTML}</div>`,
      sl: vp.scrollLeft,
      st: vp.scrollTop,
    })
    if (mmdGhostRef.current.size > 12) {
      const oldest = mmdGhostRef.current.keys().next()
      if (!oldest.done && oldest.value !== key) mmdGhostRef.current.delete(oldest.value)
    }
  }, [])

  /**
   * 装饰收尾：松开钉子、量这一次的真实高度留给下一轮。
   * 只有装过脑图外壳的 wrap 参与，普通流程图/时序图不钉，免得把长图裁掉。
   */
  const settleWrap = useCallback(
    (wrap: HTMLElement, wrapIndex: number) => {
      const key = foldKey(wrapIndex)
      wrap.style.height = ''
      wrap.style.overflow = ''
      if (!wrap.querySelector('.mmd-viewport')) {
        mmdHeights.current.delete(key)
        mmdGhostRef.current.delete(key)
        return
      }
      const h = Math.round(wrap.getBoundingClientRect().height)
      if (h > 80) {
        mmdHeights.current.set(key, h)
        snapshotGhost(wrap, key)
      } else {
        mmdHeights.current.delete(key)
        mmdGhostRef.current.delete(key)
      }
    },
    [foldKey, snapshotGhost],
  )

  /** 折叠、正文重渲染都可能同时来装饰同一个 wrap，串起来跑，后一次才不会把前一次的外壳踩掉 */
  const decorateWrap = useCallback(
    (wrap: HTMLElement, wrapIndex: number) => {
      const prev = mmdBusyRef.current.get(wrap) ?? Promise.resolve()
      const run = () => applyDecorate(wrap, wrapIndex)
      const settle = () => settleWrap(wrap, wrapIndex)
      // 装饰炸了也要把钉子松开，不然 wrap 会一直卡在旧高度把图裁掉
      const next = prev.then(run, run).then(settle, settle)
      mmdBusyRef.current.set(wrap, next)
      return next
    },
    [applyDecorate, settleWrap],
  )

  const decorateAll = useCallback(
    async (root: HTMLElement) => {
      const wraps = Array.from(root.querySelectorAll<HTMLElement>('.mermaid-wrap'))
      for (let i = 0; i < wraps.length; i++) await decorateWrap(wraps[i], i)
    },
    [decorateWrap],
  )

  /** 折叠可能把当前选中的节点整个藏掉，节点不在 DOM 里时工具条必须跟着关。 */
  const dropSelectionOutsideView = useCallback((wrap: HTMLElement) => {
    const cur = mmdSelRef.current
    if (cur && cur.wrap === wrap && !cur.el.isConnected) setMmdSel(null)
  }, [])

  // mermaid 本地渲染：失败自动降级为源码，不阻断预览
  useEffect(() => {
    const root = innerRef.current
    if (!root || locked) return
    let alive = true
    void renderMermaidIn(root, theme, currentKey ?? '').then(async () => {
      if (!alive) return
      await decorateAll(root)
      if (!alive) return
      // 没换成外壳的 wrap（解析失败、宽度不够）把旧图摘掉，别让冻结副本一直盖着
      root.querySelectorAll<HTMLElement>('.mermaid-wrap[data-mmd-pending]').forEach(clearGhost)
      // 正文重排可能把全屏那张图整块删掉了，没有元素承载 mmd-full 时得把页面滚动还回去
      if (mmdFullRef.current !== null && !root.querySelector('.mermaid-wrap.mmd-full')) {
        mmdFullRef.current = null
        setMmdFull(null)
      }
      setMmdEpoch((n) => n + 1)
    })
    return () => {
      alive = false
    }
  }, [html, theme, locked, viewMode, decorateAll, clearGhost])

  /**
   * React 一改正文就把每个 wrap 换成空壳，mermaid 画完再换成裸图，最后才套上脑图外壳——
   * 这三步高度各不相同，下面的内容跟着上下蹿，看着就是页面闪一下。这里在绘制前先把
   * wrap 钉回上一次量到的高度，画好再由 settleWrap 松开。
   */
  useLayoutEffect(() => {
    const root = innerRef.current
    if (!root) return
    const wraps = Array.from(root.querySelectorAll<HTMLElement>('.mermaid-wrap'))
    wraps.forEach((w, i) => {
      if (w.querySelector('.mmd-viewport')) return
      const key = foldKey(i)
      const full = mmdFullRef.current === i
      if (full) {
        // 重建出来的是普通块级图，第一帧就得按全屏摆回去，不能先缩回页面里再弹出来
        w.classList.add('mmd-full')
      } else if (w.classList.contains('mmd-full')) {
        return
      }
      if (!full) {
        const h = mmdHeights.current.get(key)
        if (!h) return
        w.style.height = `${h}px`
        w.style.overflow = 'hidden'
      }
      const ghost = mmdGhostRef.current.get(key)
      if (!ghost || w.querySelector(':scope > .mmd-ghost')) return
      const box = document.createElement('div')
      box.className = 'mmd-ghost'
      box.innerHTML = ghost.html
      w.appendChild(box)
      const gvp = box.querySelector<HTMLElement>('.mmd-viewport')
      if (gvp) {
        // 先逼一次布局，否则 scrollLeft 会被钳在 0，平移过的图盖上去会跳到左上角
        void gvp.scrollHeight
        gvp.scrollLeft = ghost.sl
        gvp.scrollTop = ghost.st
      }
      w.dataset.mmdPending = '1'
    })
  }, [foldKey, html, locked, viewMode])

  // 平移、缩放、点工具条之后刷新冻结副本：下次正文重建盖上的是用户正在看的位置，不是开图时的视角
  useEffect(() => {
    const root = innerRef.current
    if (!root) return
    const timers = new Map<HTMLElement, number>()
    const schedule = (target: EventTarget | null) => {
      const el = target instanceof Element ? target.closest<HTMLElement>('.mermaid-wrap') : null
      if (!el) return
      window.clearTimeout(timers.get(el))
      timers.set(
        el,
        window.setTimeout(() => {
          timers.delete(el)
          if (!el.isConnected) return
          const wraps = Array.from(root.querySelectorAll<HTMLElement>('.mermaid-wrap'))
          const idx = wraps.indexOf(el)
          if (idx >= 0) snapshotGhost(el, foldKey(idx))
        }, 140),
      )
    }
    const onEvent = (e: Event) => schedule(e.target)
    root.addEventListener('scroll', onEvent, true)
    root.addEventListener('click', onEvent)
    root.addEventListener('wheel', onEvent, { passive: true })
    return () => {
      root.removeEventListener('scroll', onEvent, true)
      root.removeEventListener('click', onEvent)
      root.removeEventListener('wheel', onEvent)
      timers.forEach((t) => window.clearTimeout(t))
    }
  }, [foldKey, snapshotGhost])

  /** 改完整份折叠集合后统一走这条路：重画 + 关掉被藏掉的选中节点的工具条 */
  const refold = useCallback(
    async (wrap: HTMLElement, wrapIndex: number, mutate: (doc: MindmapDoc, set: Set<string>) => boolean) => {
      const parsed = parseMindmap(wrap.querySelector('.mermaid-src')?.textContent ?? '')
      if (!parsed.ok) return
      const set = collapsedFor(wrapIndex, true)
      if (!mutate(parsed.doc, set)) return
      await decorateWrap(wrap, wrapIndex)
      dropSelectionOutsideView(wrap)
    },
    [collapsedFor, decorateWrap, dropSelectionOutsideView],
  )

  const toggleFold = useCallback(
    (wrap: HTMLElement, wrapIndex: number, nodeIndex: number) =>
      refold(wrap, wrapIndex, (doc, set) => {
        const key = collapseKey(doc.nodes[nodeIndex])
        if (set.has(key)) set.delete(key)
        else set.add(key)
        return true
      }),
    [refold],
  )

  /** 收起/展开一层：一次只动最深（或最浅）那批分支，不会一步收到只剩根 */
  const stepFold = useCallback(
    (wrap: HTMLElement, wrapIndex: number, dir: 'in' | 'out') =>
      refold(wrap, wrapIndex, (doc, set) => {
        const keys = stepFoldKeys(doc, set, dir)
        if (!keys.length) {
          toast({
            kind: 'info',
            text: dir === 'in' ? '已经收到只剩一级了' : '已经全部展开',
            ttl: 1600,
          })
          return false
        }
        for (const key of keys) {
          if (dir === 'in') set.add(key)
          else set.delete(key)
        }
        return true
      }),
    [refold, toast],
  )

  const foldSkeleton = useCallback(
    (wrap: HTMLElement, wrapIndex: number) =>
      refold(wrap, wrapIndex, (doc, set) => {
        set.clear()
        for (const key of skeletonKeys(doc)) set.add(key)
        return true
      }),
    [refold],
  )

  const expandAll = useCallback(
    (wrap: HTMLElement, wrapIndex: number) =>
      refold(wrap, wrapIndex, (_doc, set) => {
        if (!set.size) return false
        set.clear()
        return true
      }),
    [refold],
  )

  const toggleFullscreen = useCallback(
    async (wrapIndex: number) => {
      const root = innerRef.current
      if (!root) return
      const wraps = Array.from(root.querySelectorAll<HTMLElement>('.mermaid-wrap'))
      const wrap = wraps[wrapIndex]
      if (!wrap) return
      const on = mmdFullRef.current !== wrapIndex
      mmdFullRef.current = on ? wrapIndex : null
      wraps.forEach((el, i) => el.classList.toggle('mmd-full', on && i === wrapIndex))
      // 退出全屏时正文可能还在重建：全屏尺寸的副本留在普通大小的 wrap 里会错位，直接摘掉
      if (!on) clearGhost(wrap)
      // 要进的那一档可用尺寸不同，丢掉记忆让外壳按新宽度重新适配
      forgetMindmapView(stageKey(wrapIndex))
      setMmdFull(mmdFullRef.current)
      await decorateWrap(wrap, wrapIndex)
      const cur = mmdSelRef.current
      if (cur && cur.wrap === wrap) setMmdSel({ ...cur, seq: ++mmdSeqRef.current })
    },
    [clearGhost, decorateWrap, stageKey],
  )

  const foldActionRef = useRef<{
    toggle: (wrap: HTMLElement, wrapIndex: number, nodeIndex: number) => Promise<void>
    step: (wrap: HTMLElement, wrapIndex: number, dir: 'in' | 'out') => Promise<void>
    skeleton: (wrap: HTMLElement, wrapIndex: number) => Promise<void>
    all: (wrap: HTMLElement, wrapIndex: number) => Promise<void>
    fullscreen: (wrapIndex: number) => Promise<void>
  } | null>(null)
  foldActionRef.current = {
    toggle: toggleFold,
    step: stepFold,
    skeleton: foldSkeleton,
    all: expandAll,
    fullscreen: toggleFullscreen,
  }

  const wrapIndexOf = useCallback((wrap: HTMLElement) => {
    const wraps = Array.from(innerRef.current?.querySelectorAll<HTMLElement>('.mermaid-wrap') ?? [])
    return wraps.indexOf(wrap)
  }, [])

  /** 工具条里收起/展开：节点自己不会消失，折叠后把工具条挪到新画出的那个节点上。 */
  const foldSelected = useCallback(() => {
    const cur = mmdSelRef.current
    if (!cur) return
    const wi = wrapIndexOf(cur.wrap)
    if (wi < 0) return
    void toggleFold(cur.wrap, wi, cur.nodeIndex).then(() => {
      const visible = mmdViewRef.current.get(cur.wrap)
      const slot = visible ? visible.indexOf(cur.nodeIndex) : -1
      const el =
        slot >= 0
          ? (cur.wrap.querySelector<SVGGElement>(`[data-mmd-index="${cur.nodeIndex}"]`) ?? undefined)
          : undefined
      if (!el) {
        setMmdSel(null)
        return
      }
      setMmdSel({ ...cur, el, folded: !cur.folded, seq: ++mmdSeqRef.current })
    })
  }, [toggleFold, wrapIndexOf])

  /** 折叠标记认的是节点源码行：改名/换形状要把标记搬到新行文本，加子节点则先把自己展开。 */
  const carryFold = useCallback(
    (sel: MmdSelection, edit: MindmapEdit, uncollapse: boolean) => {
      const wi = wrapIndexOf(sel.wrap)
      if (wi < 0) return
      const set = collapsedFor(wi)
      if (!set.size) return
      const node = sel.doc.nodes[sel.nodeIndex]
      const key = collapseKey(node)
      if (!set.has(key)) return
      if (uncollapse) {
        set.delete(key)
        return
      }
      if (!edit.ok || edit.lines.length !== sel.doc.lines.length) return
      const next = (edit.lines[node.line] ?? '').trim()
      if (next && next !== key) {
        set.delete(key)
        set.add(next)
      }
    },
    [collapsedFor, wrapIndexOf],
  )

  // ===== 脑图点击编辑：SVG 节点 ↔ mermaid 源码 =====

  const openMindmapNode = useCallback(
    (el: SVGGElement, autoRename: boolean) => {
      const wrap = el.closest<HTMLElement>('.mermaid-wrap')
      if (!wrap) return
      const src = wrap.querySelector('.mermaid-src')?.textContent ?? ''
      const parsed = parseMindmap(src)
      if (!parsed.ok) {
        toast({ kind: 'warn', text: '这张脑图暂不支持点击编辑', detail: parsed.reason })
        return
      }
      const flow = wrap.dataset.mmdFlow === '1'
      const all = Array.from(wrap.querySelectorAll<SVGGElement>(flow ? 'g.node' : 'g.mindmap-node'))
      const visible = mmdViewRef.current.get(wrap) ?? parsed.doc.nodes.map((n) => n.index)
      if (wrap.dataset.mmdEditable !== 'true' || all.length !== visible.length) {
        toast({
          kind: 'warn',
          text: '这张脑图暂不支持点击编辑',
          detail: '预览里的节点与源码对不上，可能是 Mermaid 版本差异。',
        })
        return
      }
      const fromAttr = el.dataset.mmdIndex
      const nodeIndex = fromAttr !== undefined ? Number(fromAttr) : visible[all.indexOf(el)]
      if (nodeIndex === undefined) return
      pendingMmdRef.current = null
      setMmdSel({
        wrap,
        el,
        src,
        doc: parsed.doc,
        nodeIndex,
        seq: ++mmdSeqRef.current,
        autoRename,
        folded: collapsedFor(wrapIndexOf(wrap)).has(collapseKey(parsed.doc.nodes[nodeIndex])),
      })
    },
    [collapsedFor, toast, wrapIndexOf],
  )

  /** 把一份脑图编辑写回编辑区；节点工具条和外壳（换向/拖动）共用这一条路。 */
  const writeFenceEdit = useCallback(
    (
      wrap: HTMLElement,
      src: string,
      edit: MindmapEdit,
      opts: { follow?: boolean; renameNew?: boolean; uncollapse?: boolean; sel?: MmdSelection | null } = {},
    ): boolean => {
      if (!edit.ok) {
        toast({ kind: 'warn', text: '脑图未修改', detail: edit.reason })
        return false
      }
      const view = getEditorView()
      if (!view) {
        toast({ kind: 'warn', text: '编辑区还没准备好', detail: '切回编辑或分栏模式后再试一次。' })
        return false
      }
      const fences = findMermaidFences(view.state.doc.toString(), src)
      if (fences.length !== 1) {
        toast({
          kind: 'warn',
          text: '没找到要修改的脑图',
          detail:
            fences.length === 0
              ? '这张图在编辑区里已经被改动过，等预览刷新后再点一次节点。'
              : '这篇笔记里有内容完全相同的多张脑图，无法确定改哪一张，请直接改源码。',
        })
        setMmdSel(null)
        return false
      }
      const nextContent = edit.lines.join('\n')
      const fence = fences[0]
      // 无变化（比如点了当前色调）就不要推撤销栈、也别重开工具条
      if (nextContent === fence.content.replace(/\n$/, '')) return true
      if (opts.sel) carryFold(opts.sel, edit, !!opts.uncollapse)
      const scroller = scrollRef.current
      if (scroller) keepScroll.current = { top: scroller.scrollTop, until: Date.now() + 6000 }
      view.dispatch({ changes: { from: fence.from, to: fence.to, insert: nextContent } })
      undoMmdRef.current.push({ before: fence.content, after: nextContent })
      if (undoMmdRef.current.length > 40) undoMmdRef.current.shift()
      pendingMmdRef.current =
        opts.follow === false
          ? null
          : {
              wrapIndex: wrapIndexOf(wrap),
              line: edit.focusLine,
              rename: !!opts.renameNew,
            }
      setMmdSel(null)
      return true
    },
    [carryFold, toast, wrapIndexOf],
  )

  const applyMindmapEdit = useCallback(
    (
      sel: MmdSelection,
      edit: MindmapEdit,
      opts: { follow?: boolean; renameNew?: boolean; uncollapse?: boolean } = {},
    ): boolean => writeFenceEdit(sel.wrap, sel.src, edit, { ...opts, sel }),
    [writeFenceEdit],
  )

  const undoMindmap = useCallback(() => {
    const last = undoMmdRef.current[undoMmdRef.current.length - 1]
    const view = getEditorView()
    if (!last) return
    if (!view) {
      toast({ kind: 'warn', text: '编辑区还没准备好' })
      return
    }
    const fences = findMermaidFences(view.state.doc.toString(), last.after)
    if (fences.length !== 1) {
      toast({ kind: 'warn', text: '撤销失败', detail: '这处脑图内容已再次变动，请直接改源码或在编辑区撤销。' })
      undoMmdRef.current = []
      return
    }
    const fence = fences[0]
    view.dispatch({ changes: { from: fence.from, to: fence.to, insert: last.before } })
    undoMmdRef.current.pop()
    pendingMmdRef.current = null
    setMmdSel(null)
    toast({ kind: 'info', text: '已撤销脑图改动', ttl: 2000 })
  }, [toast])

  /** 全局换向：改整张图的 %% 布局 注释行，和点哪个节点无关。 */
  const applyDirection = useCallback(
    (wrap: HTMLElement, dir: LayoutDirection) => {
      const src = wrap.querySelector('.mermaid-src')?.textContent ?? ''
      const parsed = parseMindmap(src)
      if (!parsed.ok) {
        toast({ kind: 'warn', text: '这张脑图暂不支持换向', detail: parsed.reason })
        return
      }
      if (dir === parsed.doc.direction) return
      if (!writeFenceEdit(wrap, src, setDirection(parsed.doc, dir), { follow: false })) return
      toast({
        kind: 'info',
        text: `布局已切换为「${DIRECTION_NAMES[dir]}」`,
        detail: '源码里多了一行 %% 布局 注释，桌面端忽略它仍画中心扩散。',
        action: { label: '撤销', run: undoMindmap },
      })
    },
    [toast, undoMindmap, writeFenceEdit],
  )

  /** 节点拖动松手：把偏移写回 %% 位置 注释行；返回 false 时外壳会把它退回原处。 */
  const moveNodeBy = useCallback(
    (wrap: HTMLElement, index: number, dx: number, dy: number): boolean => {
      const src = wrap.querySelector('.mermaid-src')?.textContent ?? ''
      const parsed = parseMindmap(src)
      if (!parsed.ok) return false
      return writeFenceEdit(wrap, src, setNodePosition(parsed.doc, index, dx, dy), { follow: false })
    },
    [writeFenceEdit],
  )

  /** 还原位置：一次清掉这张图的所有 %% 位置 行，节点和连线回到自动布局。 */
  const resetPositions = useCallback(
    (wrap: HTMLElement) => {
      const src = wrap.querySelector('.mermaid-src')?.textContent ?? ''
      const parsed = parseMindmap(src)
      if (!parsed.ok) return
      if (!parsed.doc.nodes.some((nd) => nd.posLine >= 0)) return
      if (!writeFenceEdit(wrap, src, resetAllPositions(parsed.doc), { follow: false })) return
      toast({
        kind: 'info',
        text: '已还原节点位置',
        detail: '手动拖动的偏移清掉了，源码里的 %% 位置 行也随之删除。',
        action: { label: '撤销', run: undoMindmap },
      })
    },
    [toast, undoMindmap, writeFenceEdit],
  )

  stageActionRef.current = {
    direction: (wrap, dir) => applyDirection(wrap, dir),
    move: (wrap, index, dx, dy) => moveNodeBy(wrap, index, dx, dy),
    resetPositions: (wrap) => resetPositions(wrap),
    blocked: () =>
      toast({
        kind: 'info',
        text: '这个落点会和别的节点重叠',
        detail: '往空一点的地方再挪一次。',
        ttl: 1800,
      }),
  }

  // 换笔记时清掉选择与撤销栈，避免把改动写到另一篇的同名块上
  useEffect(() => {
    setMmdSel(null)
    pendingMmdRef.current = null
    undoMmdRef.current = []
    keepScroll.current = null
    mmdHeights.current.clear()
    mmdCollapsedRef.current.clear()
    mmdFullRef.current = null
    setMmdFull(null)
    forgetMindmapViews('')
  }, [currentKey])

  // 回到编辑模式或笔记上锁时，预览里的脑图不复存在，全屏要跟着退出
  useEffect(() => {
    if (viewMode === 'editor') setMmdSel(null)
    if (viewMode !== 'editor' && !locked) return
    mmdFullRef.current = null
    setMmdFull(null)
  }, [viewMode, locked])

  // 全屏时 Esc 的层次：改名输入 > 工具条（另一个 effect 处理）> 退出全屏
  useEffect(() => {
    if (mmdFull === null) return
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== 'Escape') return
      const t = e.target as HTMLElement | null
      if (t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.isContentEditable)) return
      if (mmdSelRef.current) return
      e.preventDefault()
      void toggleFullscreen(mmdFull)
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [mmdFull, toggleFullscreen])

  // 编辑生效 → 预览重渲染后按行号找回节点；新增节点直接进入改名输入
  useEffect(() => {
    const pending = pendingMmdRef.current
    const root = innerRef.current
    if (!pending || !root) return
    const wraps = Array.from(root.querySelectorAll<HTMLElement>('.mermaid-wrap'))
    const wrap = wraps[pending.wrapIndex]
    if (!wrap || wrap.dataset.mmdEditable !== 'true') return
    const src = wrap.querySelector('.mermaid-src')?.textContent ?? ''
    const parsed = parseMindmap(src)
    if (!parsed.ok) return
    const node = parsed.doc.nodes.find((n) => n.line === pending.line)
    const flow = wrap.dataset.mmdFlow === '1'
    const all = wrap.querySelectorAll<SVGGElement>(flow ? 'g.node' : 'g.mindmap-node')
    const visible = mmdViewRef.current.get(wrap) ?? parsed.doc.nodes.map((n) => n.index)
    const el = node ? wrap.querySelector<SVGGElement>(`[data-mmd-index="${node.index}"]`) : null
    if (!node || !el || all.length !== visible.length) return
    pendingMmdRef.current = null
    setMmdSel({
      wrap,
      el,
      src,
      doc: parsed.doc,
      nodeIndex: node.index,
      seq: ++mmdSeqRef.current,
      autoRename: pending.rename,
      folded: collapsedFor(pending.wrapIndex).has(collapseKey(node)),
    })
  }, [mmdEpoch, collapsedFor])

  // 工具条打开时：Esc 关闭，Ctrl+Z 撤销脑图改动；输入框与编辑区内的按键不抢
  useEffect(() => {
    if (!mmdSel) return
    const onKey = (e: KeyboardEvent) => {
      const t = e.target as HTMLElement | null
      const typing = !!t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.isContentEditable)
      if (e.key === 'Escape' && !typing) {
        e.preventDefault()
        setMmdSel(null)
        return
      }
      if ((e.ctrlKey || e.metaKey) && !e.shiftKey && !e.altKey && e.key.toLowerCase() === 'z' && !typing) {
        e.preventDefault()
        undoMindmap()
      }
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [mmdSel, undoMindmap])

  // 页内查找：对渲染后的文本节点命中用 CSS Highlight API 上色，当前命中滚动到视野内
  useEffect(() => {
    const root = innerRef.current
    const scroller = scrollRef.current
    if (!root || !scroller) return
    const registry =
      typeof CSS !== 'undefined'
        ? ((CSS as unknown as { highlights?: HighlightRegistryLike }).highlights ?? null)
        : null
    const HighlightApi = (window as unknown as { Highlight?: HighlightCtor }).Highlight ?? null
    const clear = () => {
      registry?.delete('fp-find')
      registry?.delete('fp-find-current')
      if (findFallbackRef.current) {
        findFallbackRef.current.classList.remove('fp-find-hit')
        findFallbackRef.current = null
      }
    }
    if (!findOpen || !findQuery || locked) {
      clear()
      reportFind('preview', { count: 0, active: 0 })
      findScrolledRef.current = ''
      return clear
    }
    const needle = findCase ? findQuery : findQuery.toLowerCase()
    const ranges: Range[] = []
    const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT)
    let node = walker.nextNode()
    while (node && ranges.length < 1500) {
      // 复制按钮之类的界面文案不算正文
      if (!node.parentElement?.closest('button')) {
        const value = node.nodeValue ?? ''
        const hay = findCase ? value : value.toLowerCase()
        let from = 0
        while (ranges.length < 1500) {
          const i = hay.indexOf(needle, from)
          if (i < 0) break
          const r = document.createRange()
          r.setStart(node, i)
          r.setEnd(node, i + needle.length)
          ranges.push(r)
          from = i + Math.max(1, needle.length)
        }
      }
      node = walker.nextNode()
    }
    const active = ranges.length ? Math.min(findIndex, ranges.length - 1) : 0
    const cur = ranges[active]
    if (registry && HighlightApi) {
      registry.set('fp-find', new HighlightApi(...ranges))
      if (cur) registry.set('fp-find-current', new HighlightApi(cur))
      else registry.delete('fp-find-current')
    } else if (cur) {
      const host = cur.startContainer.parentElement?.closest<HTMLElement>('[data-line]') ?? null
      if (findFallbackRef.current && findFallbackRef.current !== host) {
        findFallbackRef.current.classList.remove('fp-find-hit')
      }
      if (host) {
        host.classList.add('fp-find-hit')
        findFallbackRef.current = host
      }
    }
    reportFind('preview', { count: ranges.length, active })
    const key = `${findQuery}\u0000${findCase}\u0000${findIndex}`
    if (cur && key !== findScrolledRef.current) {
      findScrolledRef.current = key
      const rect = cur.getBoundingClientRect()
      const box = scroller.getBoundingClientRect()
      const top = scroller.scrollTop + rect.top - box.top - scroller.clientHeight * 0.35
      scroller.scrollTo({ top: Math.max(0, top), behavior: 'smooth' })
    }
    return clear
  }, [html, findOpen, findQuery, findCase, findIndex, locked, reportFind])

  // 编辑区光标 / 外部跳转 → 预览滚动
  useEffect(() => {
    if (locked || viewMode === 'editor') return
    const root = innerRef.current
    const scroller = scrollRef.current
    if (!root || !scroller) return
    if (Date.now() - userScrollAt.current < 1400) return
    const keep = keepScroll.current
    if (keep && Date.now() < keep.until) {
      if (Math.abs(scroller.scrollTop - keep.top) > 2) scroller.scrollTo({ top: keep.top, behavior: 'auto' })
      return
    }
    const target = nearestBlock(root, caretBodyLine - offset)
    if (!target) return
    const top = target.offsetTop - scroller.clientHeight * 0.32
    scroller.scrollTo({ top: Math.max(0, top), behavior: 'auto' })
  }, [caretBodyLine, offset, locked, viewMode, html])

  useEffect(() => {
    if (!jump || locked) return
    const root = innerRef.current
    const scroller = scrollRef.current
    if (!root || !scroller) return
    const line = jump.line - 1 - offset
    if (line < 0) return
    const keep = keepScroll.current
    // 刚在预览里改完脑图节点，保存回填块 ID 带来的"把光标跟住"跳转会把人从图上掀下去
    if (jump.keepCaret && keep && Date.now() < keep.until) return
    const target = nearestBlock(root, line)
    if (!target) return
    userScrollAt.current = 0
    scroller.scrollTo({ top: Math.max(0, target.offsetTop - 70), behavior: 'smooth' })
    target.classList.add('fp-flash')
    window.setTimeout(() => target.classList.remove('fp-flash'), 1200)
  }, [jump, locked, offset])

  const onScroll = useCallback(() => {
    const el = scrollRef.current
    if (!el) return
    const keep = keepScroll.current
    // 人自己滚走了就别再把他拽回去
    if (keep && Math.abs(el.scrollTop - keep.top) > 4) keepScroll.current = null
    userScrollAt.current = Date.now()
    const max = el.scrollHeight - el.clientHeight
    setProgress(max > 0 ? Math.min(100, (el.scrollTop / max) * 100) : 0)
  }, [])

  const onClick = async (e: MouseEvent<HTMLElement>) => {
    const el = e.target as HTMLElement

    // 刚拖完图就来的 click 是拖拽尾巴，别当成选中
    if (mindmapJustPanned(el)) return

    const mmdEl = el.closest?.('g.mindmap-node, [data-mmd-index]') as SVGGElement | null
    if (mmdEl) {
      e.stopPropagation()
      openMindmapNode(mmdEl, false)
      return
    }
    if (mmdSel) setMmdSel(null)

    const copyBtn = el.closest<HTMLButtonElement>('.code-copy')
    if (copyBtn) {
      const code = copyBtn.closest('.code-wrap')?.querySelector('code')?.textContent ?? ''
      try {
        await navigator.clipboard.writeText(code)
        copyBtn.textContent = '已复制'
        copyBtn.classList.add('done')
        window.setTimeout(() => {
          copyBtn.textContent = '复制'
          copyBtn.classList.remove('done')
        }, 1400)
      } catch {
        toast({ kind: 'warn', text: '复制失败', detail: '浏览器拒绝了剪贴板访问。' })
      }
      return
    }

    const img = el.closest<HTMLImageElement>('.preview-inner img')
    if (img) {
      setLightbox(img.currentSrc || img.src)
      return
    }

    if (el.closest('a')) return

    const block = el.closest<HTMLElement>('[data-line]')
    if (block && viewMode !== 'preview') {
      const line = Number(block.dataset.line ?? '0') + offset
      requestJump(line + 1)
    }
  }

  const onDoubleClick = (e: MouseEvent<HTMLElement>) => {
    if (mindmapJustPanned(e.target as Element)) return
    const mmdEl = (e.target as HTMLElement).closest?.('g.mindmap-node, [data-mmd-index]') as SVGGElement | null
    if (!mmdEl) return
    e.stopPropagation()
    openMindmapNode(mmdEl, true)
  }

  if (locked && detail) {
    return (
      <section className="preview-pane" aria-label="预览区">
        <div className="empty">
          <div className="lock-ring" style={{ marginBottom: 4 }}>
            <Icon name="lock" size={26} />
          </div>
          <h3>预览已上锁</h3>
          <p>
            这篇笔记的正文是密文。解锁后预览、大纲与检索摘要都只在这台浏览器里生成，
            服务端拿不到明文。
          </p>
          <button className="btn primary" onClick={() => setPrivateTarget({ mode: 'unlock', key: detail.meta.key })}>
            <Icon name="unlock" size={14} /> 解锁后预览
          </button>
        </div>
      </section>
    )
  }

  return (
    <section className="preview-pane" ref={scrollRef} onScroll={onScroll} aria-label="预览区">
      <div
        aria-hidden="true"
        style={{
          position: 'sticky',
          top: 0,
          height: 2,
          zIndex: 21,
          background: 'var(--line-soft)',
          opacity: progress > 0.5 ? 1 : 0,
          transition: 'opacity 200ms var(--ease)',
        }}
      >
        <i
          style={{
            display: 'block',
            height: '100%',
            width: `${progress}%`,
            background: 'linear-gradient(90deg, var(--cyan), var(--violet), var(--magenta))',
          }}
        />
      </div>

      <article
        className="preview-inner"
        ref={innerRef}
        onClick={(e) => void onClick(e)}
        onDoubleClick={onDoubleClick}
      >
        {liveKey ? (
          <div className="preview-command">
            <Icon name="zap" size={15} style={{ color: 'var(--acid)' }} />
            <span className="pk">{liveKey}</span>
            <span className="pd">{liveDesc}</span>
            {detail?.meta.encrypted ? (
              <span className="badge private">
                <Icon name="shield" size={10} /> 端到端加密
              </span>
            ) : null}
            {detail?.meta.domain ? (
              <span className="badge violet">
                {detail.meta.domain}
                {detail.meta.topic ? ` · ${detail.meta.topic}` : ''}
              </span>
            ) : null}
            <span className="spacer" />
            <span className="eyebrow">{fullToc.length} 个标题 · {sizeKb.toFixed(1)} KB</span>
          </div>
        ) : null}

        {range ? (
          <div className="section-banner">
            <Icon name="layers" size={14} />
            <span>
              大文档分节预览 · 当前章节 <b>{range.title}</b>
            </span>
            <button onClick={() => setFullOverride(true)}>显示全文</button>
          </div>
        ) : null}

        {shownBody.trim() ? (
          <div dangerouslySetInnerHTML={{ __html: html }} />
        ) : (
          <div className="preview-empty">
            <Icon name="edit" size={22} style={{ opacity: 0.5, marginBottom: 8 }} />
            <div>左侧写点什么，这里会实时渲染。</div>
            <div className="eyebrow" style={{ marginTop: 8 }}>
              支持表格 · 代码高亮 · KaTeX 公式 · Mermaid 图表 · 任务列表
            </div>
          </div>
        )}

        {sectioned && fullOverride ? (
          <div className="section-banner" style={{ position: 'static', margin: '18px 0 0' }}>
            <Icon name="layers" size={14} />
            <span>已临时展开全文（{sizeKb.toFixed(1)} KB），滚动可能变慢</span>
            <button onClick={() => setFullOverride(false)}>回到分节</button>
          </div>
        ) : null}
      </article>

      {mmdSel && !locked ? (
        <MindmapToolbar
          key={mmdSel.seq}
          doc={mmdSel.doc}
          node={mmdSel.doc.nodes[mmdSel.nodeIndex]}
          anchor={mmdSel.el}
          seq={mmdSel.seq}
          autoRename={mmdSel.autoRename}
          canUndo={undoMmdRef.current.length > 0}
          onClose={() => setMmdSel(null)}
          onRename={(label) =>
            void applyMindmapEdit(mmdSel, renameNode(mmdSel.doc, mmdSel.nodeIndex, label))
          }
          onAddChild={() =>
            void applyMindmapEdit(mmdSel, addChild(mmdSel.doc, mmdSel.nodeIndex), {
              renameNew: true,
              uncollapse: true,
            })
          }
          onAddSibling={() =>
            void applyMindmapEdit(mmdSel, addSibling(mmdSel.doc, mmdSel.nodeIndex), { renameNew: true })
          }
          onDelete={() => {
            const label = mmdSel.doc.nodes[mmdSel.nodeIndex].label
            const short = label.length > 24 ? `${label.slice(0, 24)}…` : label
            if (!applyMindmapEdit(mmdSel, deleteNode(mmdSel.doc, mmdSel.nodeIndex), { follow: false })) return
            toast({
              kind: 'info',
              text: `已删除节点「${short}」`,
              detail: '改动还在编辑区里，保存后才会落盘。',
              action: { label: '撤销', run: undoMindmap },
            })
          }}
          onShape={(shape) =>
            void applyMindmapEdit(mmdSel, setShape(mmdSel.doc, mmdSel.nodeIndex, shape))
          }
          onTone={(tone) =>
            void applyMindmapEdit(mmdSel, setTone(mmdSel.doc, mmdSel.nodeIndex, tone))
          }
          onIcon={(icon) =>
            void applyMindmapEdit(mmdSel, setIcon(mmdSel.doc, mmdSel.nodeIndex, icon))
          }
          onNote={(text) =>
            void applyMindmapEdit(mmdSel, setNote(mmdSel.doc, mmdSel.nodeIndex, text))
          }
          onMove={(delta) => void applyMindmapEdit(mmdSel, moveNode(mmdSel.doc, mmdSel.nodeIndex, delta))}
          onIndent={() => void applyMindmapEdit(mmdSel, indentNode(mmdSel.doc, mmdSel.nodeIndex))}
          onOutdent={() => void applyMindmapEdit(mmdSel, outdentNode(mmdSel.doc, mmdSel.nodeIndex))}
          onResetPos={() =>
            void applyMindmapEdit(mmdSel, resetNodePosition(mmdSel.doc, mmdSel.nodeIndex))
          }
          foldable={mmdSel.doc.nodes[mmdSel.nodeIndex].children.length > 0}
          folded={mmdSel.folded}
          hiddenCount={countSubtree(mmdSel.doc, mmdSel.nodeIndex)}
          onToggleFold={foldSelected}
          onUndo={undoMindmap}
        />
      ) : null}

      {lightbox ? (
        <div className="lightbox" onClick={() => setLightbox(null)} role="dialog" aria-label="图片放大">
          <img src={lightbox} alt="放大预览" />
        </div>
      ) : null}
    </section>
  )
}