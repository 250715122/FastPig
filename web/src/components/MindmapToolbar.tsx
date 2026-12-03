import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { Icon } from './Icons'
import {
  MAX_NOTE,
  NODE_ICONS,
  NODE_TONES,
  SHAPE_NAMES,
  SHAPE_OPTIONS,
  isExtShape,
  safePlainLabel,
  toneLabel,
  type MindmapDoc,
  type MindmapNode,
  type NodeShape,
} from '../lib/mindmap'

interface Props {
  doc: MindmapDoc
  node: MindmapNode
  anchor: SVGGElement
  seq: number
  autoRename: boolean
  canUndo: boolean
  onClose: () => void
  onRename: (label: string) => void
  onAddChild: () => void
  onAddSibling: () => void
  onDelete: () => void
  onShape: (shape: NodeShape) => void
  onTone: (tone: string) => void
  onIcon: (icon: string) => void
  onNote: (text: string) => void
  onMove: (delta: -1 | 1) => void
  onIndent: () => void
  onOutdent: () => void
  onResetPos: () => void
  foldable: boolean
  folded: boolean
  hiddenCount: number
  onToggleFold: () => void
  onUndo: () => void
}

export default function MindmapToolbar(props: Props) {
  const { doc, node, anchor, seq, autoRename, canUndo } = props
  const [rect, setRect] = useState<DOMRect>(() => anchor.getBoundingClientRect())
  const [renaming, setRenaming] = useState(autoRename)
  const [value, setValue] = useState(node.label)
  const [shapeOpen, setShapeOpen] = useState(false)
  const [toneOpen, setToneOpen] = useState(false)
  const [iconOpen, setIconOpen] = useState(false)
  const [noteOpen, setNoteOpen] = useState(false)
  const [noteText, setNoteText] = useState(node.note)
  const inputRef = useRef<HTMLInputElement>(null)
  const noteRef = useRef<HTMLTextAreaElement>(null)
  const barRef = useRef<HTMLDivElement>(null)
  const [bar, setBar] = useState({ w: 0, h: 0 })
  const cancelledRef = useRef(false)
  const submittedRef = useRef(false)
  const onCloseRef = useRef(props.onClose)
  onCloseRef.current = props.onClose

  useLayoutEffect(() => {
    const update = () => {
      if (!anchor.isConnected) {
        onCloseRef.current()
        return
      }
      setRect(anchor.getBoundingClientRect())
    }
    update()
    const pane = anchor.closest('.preview-pane')
    const stage = anchor.closest('.mmd-viewport')
    pane?.addEventListener('scroll', update, { passive: true })
    stage?.addEventListener('scroll', update, { passive: true })
    window.addEventListener('resize', update)
    return () => {
      pane?.removeEventListener('scroll', update)
      stage?.removeEventListener('scroll', update)
      window.removeEventListener('resize', update)
    }
  }, [anchor])

  useEffect(() => {
    anchor.classList.add('fp-mmd-selected')
    return () => anchor.classList.remove('fp-mmd-selected')
  }, [anchor])

  // 按钮换行会改工具条高度，先量出来，摆位才不会把第一行切到视口外
  useLayoutEffect(() => {
    const el = barRef.current
    if (!el) return
    const w = el.offsetWidth
    const h = el.offsetHeight
    setBar((b) => (b.w === w && b.h === h ? b : { w, h }))
  }, [rect, seq])

  useEffect(() => {
    setValue(node.label)
    setRenaming(autoRename)
    setShapeOpen(false)
    setToneOpen(false)
    setIconOpen(false)
    setNoteOpen(false)
    setNoteText(node.note)
    submittedRef.current = false
  }, [seq, node.label, node.note, autoRename])

  useEffect(() => {
    if (!renaming) return
    const el = inputRef.current
    if (!el) return
    el.focus()
    el.select()
  }, [renaming, seq])

  useEffect(() => {
    if (!noteOpen) return
    const el = noteRef.current
    if (!el) return
    el.focus()
    el.select()
  }, [noteOpen, seq])

  const anyPop = shapeOpen || toneOpen || iconOpen || noteOpen
  useEffect(() => {
    if (!anyPop) return
    const onDown = (e: MouseEvent) => {
      const el = e.target as HTMLElement | null
      if (el?.closest('.mmd-shapes') || el?.closest('.mmd-note-pop') || el?.closest('[data-mmd-pop]')) return
      setShapeOpen(false)
      setToneOpen(false)
      setIconOpen(false)
      setNoteOpen(false)
    }
    document.addEventListener('mousedown', onDown)
    return () => document.removeEventListener('mousedown', onDown)
  }, [anyPop])

  const siblings = node.parent >= 0 ? doc.nodes[node.parent].children : []
  const pos = siblings.indexOf(node.index)
  const canSibling = node.parent >= 0
  const canMoveUp = pos > 0
  const canMoveDown = pos >= 0 && pos < siblings.length - 1
  const canIndent = pos > 0
  const canOutdent = node.parent >= 0 && doc.nodes[node.parent].parent >= 0

  const commit = () => {
    if (cancelledRef.current) {
      cancelledRef.current = false
      return
    }
    // Enter 提交后输入框卸载可能再触发一次 blur，这里只放行第一次
    if (submittedRef.current) return
    const next = value.trim()
    if (!next || next === node.label) {
      setRenaming(false)
      return
    }
    submittedRef.current = true
    props.onRename(next)
    setRenaming(false)
  }

  const curShape: NodeShape = node.extShape || node.shape
  const shapeTitle = (shape: NodeShape) => {
    if (shape === 'default' && !safePlainLabel(node.label)) return '当前名称含括号，不能切回纯文本'
    if (isExtShape(shape)) return `改为${SHAPE_NAMES[shape]}（写 %% 形状 注释行，桌面端保持原样）`
    return `改为${SHAPE_NAMES[shape]}`
  }

  const m = 8
  const vw = window.innerWidth
  const vh = window.innerHeight
  const bw = bar.w || 360
  const bh = bar.h || 40
  // 按实测尺寸判断放上方还是下方：按魔法数估高度，按钮换行后工具条会被切掉前半截
  const above = rect.top - 10 - bh >= m
  const cx = rect.left + rect.width / 2
  const left = Math.min(Math.max(cx, m + bw / 2), Math.max(m + bw / 2, vw - m - bw / 2))
  const top = above ? rect.top - 10 : Math.max(m, Math.min(rect.bottom + 10, vh - m - bh))
  const renameLeft = Math.max(4, Math.min(rect.left - 2, vw - 154))
  const renameW = Math.min(Math.max(rect.width + 4, 150), vw - renameLeft - 4)

  return (
    <>
      <div
        ref={barRef}
        className="mmd-toolbar"
        data-role="mindmap-toolbar"
        role="toolbar"
        aria-label="脑图节点编辑"
        style={{ left, top, transform: above ? 'translate(-50%, -100%)' : 'translateX(-50%)' }}
      >
        <span className="mmd-node-tag mono">
          {node.index + 1}/{doc.nodes.length}
        </span>
        <button className="mmd-btn" onClick={() => setRenaming(true)} title="重命名（也可以双击节点）">
          <Icon name="edit" size={12} /> 改名
        </button>
        <button className="mmd-btn" onClick={props.onAddChild} title="在当前节点下加子节点">
          <Icon name="plus" size={12} /> 子节点
        </button>
        <button className="mmd-btn" onClick={props.onAddSibling} disabled={!canSibling} title="在当前位置后加同级节点">
          <Icon name="plus" size={12} /> 同级
        </button>
        <div className="mmd-shape-wrap">
          <button
            className="mmd-btn"
            data-mmd-pop
            onClick={() => setShapeOpen((v) => !v)}
            title="切换节点形状（后 9 种写 %% 形状 注释行）"
            aria-expanded={shapeOpen}
          >
            {SHAPE_NAMES[curShape]} ▾
          </button>
          {shapeOpen ? (
            <div className="mmd-shapes mmd-shape-grid" role="menu">
              {SHAPE_OPTIONS.map((shape) => (
                <button
                  key={shape}
                  role="menuitem"
                  className={shape === curShape ? 'on' : ''}
                  disabled={shape === 'default' && !safePlainLabel(node.label)}
                  title={shapeTitle(shape)}
                  onClick={() => {
                    setShapeOpen(false)
                    props.onShape(shape)
                  }}
                >
                  {SHAPE_NAMES[shape]}
                </button>
              ))}
            </div>
          ) : null}
        </div>
        <div className="mmd-shape-wrap">
          <button
            className="mmd-btn"
            data-mmd-pop
            onClick={() => setToneOpen((v) => !v)}
            title="节点色调（写成节点后的 %% 色调 注释行，桌面端同样能渲染）"
            aria-expanded={toneOpen}
          >
            <span
              className={`mmd-tone-dot${node.tone ? '' : ' none'}`}
              style={node.tone ? { background: `var(${NODE_TONES.find((t) => t.id === node.tone)?.color ?? '--muted'})` } : undefined}
            />
            {node.tone ? toneLabel(node.tone) : '色调'} ▾
          </button>
          {toneOpen ? (
            <div className="mmd-shapes" role="menu">
              <button
                role="menuitem"
                className={node.tone ? '' : 'on'}
                onClick={() => {
                  setToneOpen(false)
                  props.onTone('')
                }}
              >
                无色调
              </button>
              {NODE_TONES.map((tone) => (
                <button
                  key={tone.id}
                  role="menuitem"
                  className={tone.id === node.tone ? 'on' : ''}
                  onClick={() => {
                    setToneOpen(false)
                    props.onTone(tone.id)
                  }}
                >
                  <span className="mmd-tone-dot" style={{ background: `var(${tone.color})` }} />
                  {tone.label}
                </button>
              ))}
            </div>
          ) : null}
        </div>
        <div className="mmd-shape-wrap">
          <button
            className="mmd-btn"
            data-mmd-pop
            onClick={() => setIconOpen((v) => !v)}
            title="节点图标（网页端叠层显示，不改源码语义）"
            aria-expanded={iconOpen}
          >
            {node.icon ? <Icon name={node.icon} size={12} /> : <Icon name="sparkles" size={12} />} 图标 ▾
          </button>
          {iconOpen ? (
            <div className="mmd-shapes mmd-icon-grid" role="menu">
              <button
                role="menuitem"
                className={`mmd-icon-none${node.icon ? '' : ' on'}`}
                onClick={() => {
                  setIconOpen(false)
                  props.onIcon('')
                }}
              >
                无图标
              </button>
              {NODE_ICONS.map((name) => (
                <button
                  key={name}
                  role="menuitem"
                  className={name === node.icon ? 'on' : ''}
                  title={name}
                  onClick={() => {
                    setIconOpen(false)
                    props.onIcon(name)
                  }}
                >
                  <Icon name={name} size={14} />
                </button>
              ))}
            </div>
          ) : null}
        </div>
        <div className="mmd-shape-wrap">
          <button
            className={`mmd-btn${node.note ? ' has-note' : ''}`}
            data-mmd-pop
            onClick={() => {
              setNoteText(node.note)
              setNoteOpen((v) => !v)
            }}
            title={node.note || '给这个节点写备注，鼠标悬停时显示'}
            aria-expanded={noteOpen}
          >
            <Icon name="info" size={12} /> 备注
          </button>
          {noteOpen ? (
            <div className="mmd-note-pop">
              <textarea
                ref={noteRef}
                rows={3}
                value={noteText}
                maxLength={MAX_NOTE}
                spellCheck={false}
                placeholder="描述这个节点，悬停节点时显示"
                aria-label="节点备注"
                onChange={(e) => setNoteText(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === 'Enter' && !e.shiftKey) {
                    e.preventDefault()
                    props.onNote(noteText)
                    setNoteOpen(false)
                  } else if (e.key === 'Escape') {
                    e.preventDefault()
                    setNoteOpen(false)
                  }
                }}
              />
              <div className="mmd-note-actions">
                <span className="mmd-note-count mono">
                  {noteText.length}/{MAX_NOTE}
                </span>
                <button
                  className="mmd-btn"
                  onClick={() => {
                    props.onNote('')
                    setNoteText('')
                    setNoteOpen(false)
                  }}
                  disabled={!node.note && !noteText}
                >
                  清除
                </button>
                <button
                  className="mmd-btn primary"
                  onClick={() => {
                    props.onNote(noteText)
                    setNoteOpen(false)
                  }}
                >
                  保存
                </button>
              </div>
            </div>
          ) : null}
        </div>
        <span className="mmd-sep" />
        <button
          className="mmd-btn"
          onClick={props.onResetPos}
          disabled={node.posLine < 0}
          title={node.posLine >= 0 ? '清掉这个节点的拖动偏移，回到自动布局' : '这个节点没有被拖动过'}
        >
          复位
        </button>
        <button className="mmd-btn sq" onClick={() => props.onMove(-1)} disabled={!canMoveUp} title="上移">
          ↑
        </button>
        <button className="mmd-btn sq" onClick={() => props.onMove(1)} disabled={!canMoveDown} title="下移">
          ↓
        </button>
        <button className="mmd-btn sq" onClick={props.onIndent} disabled={!canIndent} title="缩进：成为上一同级节点的子节点">
          →
        </button>
        <button className="mmd-btn sq" onClick={props.onOutdent} disabled={!canOutdent} title="反缩进：提升一级">
          ←
        </button>
        <span className="mmd-sep" />
        <button
          className="mmd-btn"
          onClick={props.onToggleFold}
          disabled={!props.foldable}
          title={
            props.foldable
              ? props.folded
                ? `展开这 ${props.hiddenCount} 个下级节点`
                : `收起这 ${props.hiddenCount} 个下级节点`
              : '这个节点没有下级'
          }
        >
          {props.foldable ? (props.folded ? `展开 ${props.hiddenCount}` : `收起 ${props.hiddenCount}`) : '收起'}
        </button>
        <span className="mmd-sep" />
        <button className="mmd-btn" onClick={props.onUndo} disabled={!canUndo} title="撤销上一次脑图修改">
          <Icon name="undo" size={12} /> 撤销
        </button>
        <button className="mmd-btn danger" onClick={props.onDelete} disabled={!canSibling} title="删除节点及其子树">
          <Icon name="trash" size={12} /> 删除
        </button>
        <button className="mmd-btn sq" onClick={props.onClose} title="关闭工具条" aria-label="关闭工具条">
          <Icon name="x" size={12} />
        </button>
      </div>

      {renaming ? (
        <input
          ref={inputRef}
          className="mmd-rename"
          value={value}
          spellCheck={false}
          aria-label="节点名称"
          style={{
            left: renameLeft,
            top: Math.max(4, rect.top - 2),
            width: renameW,
            height: Math.max(rect.height + 4, 28),
          }}
          onChange={(e) => setValue(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === 'Enter') {
              e.preventDefault()
              commit()
            } else if (e.key === 'Escape') {
              e.preventDefault()
              cancelledRef.current = true
              setRenaming(false)
            }
          }}
          onBlur={commit}
        />
      ) : null}
    </>
  )
}
