import { useEffect, useRef } from 'react'
import { useStore } from '../lib/store'
import { useFind } from '../lib/find'
import { Icon } from './Icons'

/** 页内查找栏：编辑与预览共用一套查询，各面板自行高亮并回报命中数。 */
export default function FindBar() {
  const open = useFind((s) => s.open)
  const query = useFind((s) => s.query)
  const caseSensitive = useFind((s) => s.caseSensitive)
  const editor = useFind((s) => s.editor)
  const preview = useFind((s) => s.preview)
  const setQuery = useFind((s) => s.setQuery)
  const toggleCase = useFind((s) => s.toggleCase)
  const step = useFind((s) => s.step)
  const closeFind = useFind((s) => s.closeFind)

  const viewMode = useStore((s) => s.viewMode)
  const currentKey = useStore((s) => s.currentKey)
  const detail = useStore((s) => s.detail)
  const unlockedKeys = useStore((s) => s.unlockedKeys)
  const locked = detail?.meta.encrypted ? !unlockedKeys.includes(detail.meta.key) : false

  const inputRef = useRef<HTMLInputElement>(null)
  const report = viewMode === 'preview' ? preview : editor

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (!(e.ctrlKey || e.metaKey) || e.altKey || e.shiftKey) return
      if (e.key.toLowerCase() !== 'f') return
      if (locked) return
      e.preventDefault()
      useFind.getState().openFind()
      inputRef.current?.focus()
      inputRef.current?.select()
    }
    document.addEventListener('keydown', onKey)
    return () => document.removeEventListener('keydown', onKey)
  }, [locked])

  useEffect(() => {
    if (!open) return
    inputRef.current?.focus()
    inputRef.current?.select()
  }, [open])

  useEffect(() => {
    if (!open) return
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.preventDefault()
        closeFind()
      }
    }
    document.addEventListener('keydown', onKey)
    return () => document.removeEventListener('keydown', onKey)
  }, [open, closeFind])

  // 换笔记清空查询；离开笔记时收起，避免下次打开残留上一次的命中
  useEffect(() => {
    useFind.getState().reset()
  }, [currentKey])
  useEffect(() => () => useFind.getState().reset(), [])

  useEffect(() => {
    if (open && locked) closeFind()
  }, [open, locked, closeFind])

  if (!open || locked) return null

  return (
    <div className="find-bar" role="search" aria-label="页内查找">
      <Icon name="search" size={14} style={{ color: 'var(--cyan)', flex: 'none' }} />
      <input
        ref={inputRef}
        className="find-input"
        value={query}
        placeholder="在当前笔记中查找…"
        onChange={(e) => setQuery(e.target.value)}
        onKeyDown={(e) => {
          if (e.key === 'Enter') {
            e.preventDefault()
            step(e.shiftKey ? -1 : 1, report.count)
          } else if (e.key === 'Escape') {
            e.preventDefault()
            closeFind()
          }
        }}
        aria-label="查找内容"
        spellCheck={false}
        autoComplete="off"
      />
      <span className={`find-count${query && report.count === 0 ? ' empty' : ''}`} aria-live="polite">
        {query ? (report.count ? `${report.active + 1} / ${report.count}` : '无结果') : ''}
      </span>
      <button
        className={`icon-btn sm${caseSensitive ? ' on' : ''}`}
        title={caseSensitive ? '区分大小写：开' : '区分大小写：关'}
        aria-label="区分大小写"
        aria-pressed={caseSensitive}
        onClick={toggleCase}
      >
        <span className="find-aa">Aa</span>
      </button>
      <button
        className="icon-btn sm"
        title="上一处 (Shift+Enter)"
        aria-label="上一处"
        disabled={!report.count}
        onClick={() => step(-1, report.count)}
      >
        <Icon name="chevronUp" size={13} />
      </button>
      <button
        className="icon-btn sm"
        title="下一处 (Enter)"
        aria-label="下一处"
        disabled={!report.count}
        onClick={() => step(1, report.count)}
      >
        <Icon name="chevronDown" size={13} />
      </button>
      <button className="icon-btn sm" title="关闭 (Esc)" aria-label="关闭查找" onClick={closeFind}>
        <Icon name="x" size={13} />
      </button>
    </div>
  )
}
