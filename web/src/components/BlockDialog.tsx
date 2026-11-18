import { useEffect, useMemo, useRef, useState, type MouseEvent } from 'react'
import { useStore } from '../lib/store'
import { Icon } from './Icons'
import { api } from '../lib/api'
import { renderMarkdown, renderMermaidIn } from '../lib/markdown'
import { BLOCK_STATUS, BLOCK_STATUS_ORDER, byteLength } from '../lib/format'

export default function BlockDialog() {
  const block = useStore((s) => s.blockDetail)
  const currentKey = useStore((s) => s.currentKey)
  const theme = useStore((s) => s.theme)
  const notes = useStore((s) => s.notes)
  const setBlockDetail = useStore((s) => s.setBlockDetail)
  const requestJump = useStore((s) => s.requestJump)
  const openNote = useStore((s) => s.openNote)
  const toggleBlockSecret = useStore((s) => s.toggleBlockSecret)
  const setBlockStatus = useStore((s) => s.setBlockStatus)
  const setViewMode = useStore((s) => s.setViewMode)
  const toast = useStore((s) => s.toast)

  const [mode, setMode] = useState<'source' | 'render'>('render')
  const [copied, setCopied] = useState<string | null>(null)
  const [blockGranted, setBlockGranted] = useState(false)
  const [aiBusy, setAiBusy] = useState(false)
  const renderRef = useRef<HTMLDivElement>(null)

  const html = useMemo(
    () => (block ? renderMarkdown(block.body, block.noteKey).html : ''),
    [block],
  )

  useEffect(() => {
    if (mode === 'render' && renderRef.current) void renderMermaidIn(renderRef.current, theme)
  }, [html, mode, theme])

  useEffect(() => {
    setMode('render')
    setCopied(null)
  }, [block?.blockId])

  // 授权落在知识块上，二次切分段要归回父块才比得上；总开关全开时清单里并没有这一条。
  useEffect(() => {
    const id = block?.blockId.split('#')[0]
    if (!id) return
    let alive = true
    api
      .aiGrants()
      .then((gs) => {
        if (alive) setBlockGranted(gs.some((g) => g.kind === 'block' && g.target === id && !g.expired))
      })
      .catch(() => {
        if (alive) setBlockGranted(false)
      })
    return () => {
      alive = false
    }
  }, [block?.blockId])

  if (!block) return null

  const close = () => setBlockDetail(null)
  const status = BLOCK_STATUS[block.status ?? 'draft'] ?? BLOCK_STATUS.draft
  const note = notes.find((n) => n.key === block.noteKey)
  const lines = block.body.split('\n').length

  const copy = async (text: string, what: string) => {
    try {
      await navigator.clipboard.writeText(text)
      setCopied(what)
      window.setTimeout(() => setCopied((c) => (c === what ? null : c)), 1600)
    } catch {
      toast({ kind: 'warn', text: '复制失败', detail: '浏览器拒绝了剪贴板访问，请手动选中复制。' })
    }
  }

  const jump = () => {
    setViewMode('split')
    requestJump(block.startLine + 1, 0, block.endLine + 1)
    close()
  }

  const toggleAiWrite = async () => {
    setAiBusy(true)
    try {
      if (blockGranted) {
        const out = await api.aiRevoke('block', block.blockId)
        toast({ kind: 'info', text: out.message })
      } else {
        const g = await api.aiGrant('block', block.blockId, '在块详情里点名授权')
        toast({ kind: 'success', text: `已授权 AI 直接改 ${g.target}` })
      }
      setBlockGranted(!blockGranted)
      setBlockDetail(await api.block(block.blockId))
    } catch (e) {
      toast({ kind: 'error', text: blockGranted ? '撤销授权失败' : '授权失败', detail: String(e) })
    } finally {
      setAiBusy(false)
    }
  }

  const onRenderClick = (e: MouseEvent<HTMLDivElement>) => {
    const btn = (e.target as HTMLElement).closest<HTMLButtonElement>('[data-copy]')
    if (!btn) return
    const code = btn.closest('.code-wrap')?.querySelector('code')?.textContent ?? ''
    void copy(code, 'code')
    btn.textContent = '已复制'
    btn.classList.add('done')
    window.setTimeout(() => {
      btn.textContent = '复制'
      btn.classList.remove('done')
    }, 1400)
  }

  return (
    <div className="overlay" onClick={close}>
      <div className="modal" onClick={(e) => e.stopPropagation()} role="dialog" aria-label="知识块详情">
        <div className="modal-head">
          <h2>
            <Icon name="layers" size={17} style={{ color: 'var(--violet)' }} />
            知识块
          </h2>
          <span className="badge violet mono">H{block.level}</span>
          <span className={`badge ${status.cls}`}>
            <Icon name={status.icon} size={11} />
            {status.label}
          </span>
          <span className={`badge ${block.author === 'ai' ? 'violet' : ''}`}>
            {block.author === 'ai' ? 'AI 沉淀' : '人工'}
          </span>
          {block.aiWritable ? (
            <span className="badge acid">
              <Icon name="key" size={11} />
              AI 可改
            </span>
          ) : null}
          {block.secret ? (
            <span className="badge private">
              <Icon name="shield" size={11} />
              不进检索
            </span>
          ) : null}
          <span className="spacer" />
          <button className="icon-btn" onClick={close} aria-label="关闭">
            <Icon name="x" size={16} />
          </button>
        </div>

        <div className="modal-body">
          <div className="block-detail">
            <div className="block-path">
              {block.path.map((p, i) => (
                <span key={`${p}-${i}`} className="row" style={{ gap: 5 }}>
                  {i > 0 ? <Icon name="chevronRight" size={11} className="sep" /> : null}
                  <span style={i === block.path.length - 1 ? { color: 'var(--text)', fontWeight: 600 } : undefined}>
                    {p}
                  </span>
                </span>
              ))}
            </div>

            <div className="row" style={{ gap: 7 }}>
              <span className="mono faint" style={{ fontSize: 12 }}>
                {'#'.repeat(Math.max(1, Math.min(6, block.level)))}
              </span>
              <b style={{ fontSize: 14.5, fontFamily: 'var(--font-display)' }}>{block.title || '(无标题)'}</b>
            </div>

            <div className="row" style={{ gap: 6 }}>
              <span className="badge cyan mono" style={{ maxWidth: '100%', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                {block.blockId}
              </span>
              <button
                className="icon-btn sm"
                title="复制块 ID"
                aria-label="复制块 ID"
                onClick={() => void copy(block.blockId, 'id')}
              >
                <Icon name={copied === 'id' ? 'check' : 'copy'} size={13} />
              </button>
              <span className="spacer" />
              <div className="seg">
                <button className={mode === 'render' ? 'on' : ''} onClick={() => setMode('render')}>
                  <Icon name="eye" size={12} /> 渲染
                </button>
                <button className={mode === 'source' ? 'on' : ''} onClick={() => setMode('source')}>
                  <Icon name="code" size={12} /> 源码
                </button>
              </div>
            </div>

            {mode === 'source' ? (
              <div className="block-body">{block.body || '(这个块没有正文)'}</div>
            ) : (
              <div
                className="preview-inner block-render"
                ref={renderRef}
                onClick={onRenderClick}
                dangerouslySetInnerHTML={{ __html: html }}
              />
            )}

            <dl className="kv">
              <dt>所属笔记</dt>
              <dd>
                <button
                  className="hit-key"
                  style={{ padding: 0 }}
                  onClick={() => {
                    close()
                    if (block.noteKey !== currentKey) void openNote(block.noteKey)
                  }}
                  title="打开这篇笔记"
                >
                  {block.noteKey}
                </button>
                {note?.desc ? <span className="faint"> · {note.desc}</span> : null}
                {note?.encrypted ? (
                  <span className="badge private" style={{ marginLeft: 6 }}>
                    <Icon name="lock" size={10} /> 私密
                  </span>
                ) : null}
              </dd>
              <dt>编辑器行</dt>
              <dd>
                {block.startLine + 1} – {block.endLine + 1}
              </dd>
              <dt>文件行</dt>
              <dd>
                {block.fileStartLine} – {block.fileEndLine}
              </dd>
              <dt>正文规模</dt>
              <dd>
                {lines} 行 · {byteLength(block.body)} 字节
              </dd>
              <dt>文件</dt>
              <dd>{block.file ?? '—'}</dd>
            </dl>

            {note?.encrypted ? null : (
              <div className="row" style={{ gap: 8, marginTop: 10, flexWrap: 'wrap' }}>
                <span className="faint" style={{ fontSize: 12 }}>
                  治理状态
                </span>
                <div className="seg">
                  {BLOCK_STATUS_ORDER.map((v) => (
                    <button
                      key={v}
                      className={(block.status ?? 'draft') === v ? 'on' : ''}
                      title={BLOCK_STATUS[v].detail}
                      onClick={() => void setBlockStatus(block.blockId, v)}
                    >
                      {BLOCK_STATUS[v].label}
                    </button>
                  ))}
                </div>
                <span className="faint" style={{ fontSize: 11.5 }}>
                  {status.detail}
                </span>
              </div>
            )}

            {note?.encrypted ? null : (
              <div className="row" style={{ gap: 8, marginTop: 8, flexWrap: 'wrap' }}>
                <span className="faint" style={{ fontSize: 12 }}>
                  AI 直接改写
                </span>
                <span className={`badge ${block.aiWritable ? 'acid' : ''}`}>
                  {block.aiWritable ? '允许' : '只读'}
                </span>
                <span className="faint" style={{ fontSize: 11.5 }}>
                  {block.author === 'ai'
                    ? 'AI 沉淀的块，它自己能维护（kb.ai.write.ai.own）'
                    : blockGranted
                      ? '人写的块，已点名授权给 AI'
                      : block.aiWritable
                        ? '人写的块，kb.ai.write.human 总开关全开'
                        : '人写的块默认只读，授权后 AI 才能直接改'}
                </span>
                {block.author === 'ai' ? null : (
                  <button
                    className="btn ghost sm"
                    disabled={aiBusy || (block.aiWritable && !blockGranted)}
                    title={
                      block.aiWritable && !blockGranted
                        ? '当前是总开关放行的，没有单块授权可撤；要收回请关掉 kb.ai.write.human'
                        : undefined
                    }
                    onClick={() => void toggleAiWrite()}
                  >
                    <Icon name="key" size={13} />
                    {blockGranted ? '撤销这一块授权' : '授权 AI 改这一块'}
                  </button>
                )}
              </div>
            )}

            {block.secret ? (
              <div className="callout info">
                <Icon name="shield" size={15} />
                <div>
                  这个块已退出检索：精确、关键词、语义三路都搜不到它，AI 档位拿到的正文里也会剔掉这一段。
                  标记写在这段的块 ID 行上，跟着笔记文件一起同步，另一端的索引重建后同样生效。
                </div>
              </div>
            ) : null}

            {block.status === 'deprecated' ? (
              <div className="callout warn">
                <Icon name="alert" size={15} />
                <div>这个块标记为已废弃，人用档位检索会按降权系数压低它的排名，但仍可被召回。</div>
              </div>
            ) : null}
          </div>
        </div>

        <div className="modal-foot">
          <button className="btn ghost sm" onClick={() => void copy(block.body, 'body')}>
            <Icon name={copied === 'body' ? 'check' : 'copy'} size={13} />
            {copied === 'body' ? '已复制正文' : '复制正文'}
          </button>
          {note?.encrypted ? null : (
            <button
              className="btn ghost sm"
              onClick={() => void toggleBlockSecret(block.blockId)}
              title={
                block.secret
                  ? '取消标记，这个块重新进检索'
                  : '标记为敏感：三路检索搜不到这个块，AI 档位的正文里也会剔掉它'
              }
            >
              <Icon name="shield" size={13} />
              {block.secret ? '恢复进检索' : '标记为不进检索'}
            </button>
          )}
          <span className="spacer" />
          <button className="btn ghost" onClick={close}>
            关闭
          </button>
          <button className="btn primary" onClick={jump}>
            <Icon name="target" size={14} /> 跳到编辑器
          </button>
        </div>
      </div>
    </div>
  )
}