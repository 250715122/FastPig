import { useCallback, useEffect, useState } from 'react'
import { useStore } from '../lib/store'
import { Icon } from './Icons'
import { api } from '../lib/api'
import { absDate, relTime } from '../lib/format'
import type { AiFeedback, AiOverview, ProposalView } from '../lib/types'

const VERDICT_LABEL: Record<string, string> = {
  useful: '有用',
  wrong: '内容是错的',
  outdated: '已过时',
}

/** AI 接口面板：接入方式、待审提议、块反馈。采纳与驳回只有这里能做，agent 令牌进不来。 */
export default function AiPanel() {
  const setAiOpen = useStore((s) => s.setAiOpen)
  const setSettings = useStore((s) => s.setSettings)
  const openBlock = useStore((s) => s.openBlock)
  const toast = useStore((s) => s.toast)
  const notes = useStore((s) => s.notes)
  const system = useStore((s) => s.system)
  const config = useStore((s) => s.config)
  const refreshNotes = useStore((s) => s.refreshNotes)

  const [overview, setOverview] = useState<AiOverview | null>(null)
  const [proposals, setProposals] = useState<ProposalView[]>([])
  const [feedback, setFeedback] = useState<AiFeedback[]>([])
  const [targets, setTargets] = useState<Record<string, string>>({})
  const [busy, setBusy] = useState<string | null>(null)
  const [loading, setLoading] = useState(true)

  const load = useCallback(async () => {
    setLoading(true)
    try {
      const [o, p, f] = await Promise.all([api.aiOverview(), api.aiProposals(), api.aiFeedback(50)])
      setOverview(o)
      setProposals(p)
      setFeedback(f)
      setTargets((prev) => {
        const next = { ...prev }
        for (const item of p) {
          if (next[item.proposal.id] === undefined) {
            next[item.proposal.id] = item.proposal.noteKey ?? item.suggestedKey ?? ''
          }
        }
        return next
      })
    } catch (e) {
      toast({ kind: 'error', text: '读取 AI 接口状态失败', detail: String(e) })
    } finally {
      setLoading(false)
    }
  }, [toast])

  useEffect(() => {
    void load()
  }, [load])

  const close = () => setAiOpen(false)
  const baseDir = system?.baseDir ?? '<数据目录>'
  const port = config?.web.port ?? 8787
  const token = config?.items.find((i) => i.key === 'mcp.token')?.value ?? ''
  const stdioCmd = `java -cp <FastPig.jar 路径> com.gt.mcp.McpMain --base="${baseDir}" --client=cursor`
  const httpUrl = `http://localhost:${port}/mcp`

  const copy = async (text: string, label: string) => {
    try {
      await navigator.clipboard.writeText(text)
      toast({ kind: 'success', text: `已复制${label}`, ttl: 1500 })
    } catch {
      toast({ kind: 'warn', text: '复制失败，请手动选中复制' })
    }
  }

  const accept = async (id: string) => {
    setBusy(id)
    try {
      const out = await api.aiAccept(id, targets[id] ?? '')
      toast({ kind: 'success', text: out.message })
      await Promise.all([load(), refreshNotes()])
    } catch (e) {
      toast({ kind: 'error', text: '采纳失败', detail: String(e) })
    } finally {
      setBusy(null)
    }
  }

  const reject = async (id: string) => {
    setBusy(id)
    try {
      const out = await api.aiReject(id)
      toast({ kind: 'info', text: out.message })
      await load()
    } catch (e) {
      toast({ kind: 'error', text: '驳回失败', detail: String(e) })
    } finally {
      setBusy(null)
    }
  }

  // 面板是浮层，跳过去之前先关掉，否则打开的笔记与跳转都被它盖住。
  const viewBlock = async (blockId: string) => {
    close()
    await openBlock(blockId)
  }

  const pendingFeedback = feedback.filter((f) => f.verdict !== 'useful')

  return (
    <div className="overlay" onClick={close}>
      <div className="modal" onClick={(e) => e.stopPropagation()} role="dialog" aria-label="AI 接口">
        <div className="modal-head">
          <h2>
            <Icon name="sparkles" size={17} style={{ color: 'var(--violet)' }} />
            AI 接口
          </h2>
          <span className={`badge ${overview?.mcpEnabled ? 'acid' : 'violet'}`}>
            {overview?.mcpEnabled ? '已启用' : '未启用'}
          </span>
          <span className="spacer" />
          <button className="icon-btn" onClick={close} aria-label="关闭">
            <Icon name="x" size={16} />
          </button>
        </div>

        <div className="modal-body">
          <div className="col" style={{ gap: 14 }}>
            {overview && !overview.mcpEnabled ? (
              <div className="callout warn">
                <Icon name="alert" size={15} />
                <div>
                  <b>AI 接口是关闭的（mcp.enabled=false）</b>
                  <div>在设置 → AI 接口里打开后重启网页服务，agent 才能连上。开启即等于把开放给 AI 的那部分知识交给本机 agent。</div>
                </div>
              </div>
            ) : null}

            {overview && overview.aiNoteCount === 0 ? (
              <div className="callout warn">
                <Icon name="info" size={15} />
                <div>
                  <b>还没有笔记开放给 AI</b>
                  <div>
                    agent 只能看到 visibility=ai 的笔记。现在这样的笔记是 0 篇，所以它查什么都是空的。
                    在笔记抽屉里把「可见性」改成 ai 即可开放；私密笔记与个人域、随笔类不允许开放。
                  </div>
                </div>
              </div>
            ) : null}

            <dl className="kv">
              <dt>AI 可见笔记</dt>
              <dd>{overview ? `${overview.aiNoteCount} 篇` : '—'}</dd>
              <dt>AI 可见块</dt>
              <dd>{overview ? `${overview.aiBlockCount} 块` : '—'}</dd>
              <dt>待审提议</dt>
              <dd>{overview ? `${overview.pending} 条` : '—'}</dd>
              <dt>待处理反馈</dt>
              <dd>
                {overview ? `错 ${overview.feedbackWrong} · 过时 ${overview.feedbackOutdated}` : '—'}
              </dd>
              <dt>AI 写入</dt>
              <dd>{overview?.writeEnabled ? '允许提议与反馈（仍需人工采纳）' : '只读'}</dd>
              <dt>收件箱</dt>
              <dd style={{ wordBreak: 'break-all' }}>{overview?.inboxFile ?? '—'}</dd>
            </dl>

            <div className="sync-grid">
              <div className="sync-card">
                <h4>
                  <Icon name="terminal" size={15} style={{ color: 'var(--cyan)' }} />
                  stdio（推荐）
                </h4>
                <p>
                  Cursor 等客户端按命令行拉起一个只读进程，与桌面端同时运行也不抢索引写锁。
                  java 要 21+，PATH 里那个可能是旧版本，用安装目录自带的 runtime\bin\java.exe 最稳。
                </p>
                <pre className="code-block">{stdioCmd}</pre>
                <button className="btn block" onClick={() => void copy(stdioCmd, '启动命令')}>
                  <Icon name="copy" size={14} /> 复制命令
                </button>
              </div>

              <div className="sync-card">
                <h4>
                  <Icon name="link" size={15} style={{ color: 'var(--violet)' }} />
                  内嵌 HTTP
                </h4>
                <p>与网页端共用一个端口和索引，POST 一条 JSON-RPC 请求回一条结果，需要 agent 令牌。</p>
                <pre className="code-block">{httpUrl}</pre>
                <button className="btn block" onClick={() => void copy(httpUrl, '端点地址')}>
                  <Icon name="copy" size={14} /> 复制地址
                </button>
                <button
                  className="btn ghost block"
                  disabled={!token}
                  onClick={() => void copy(token, ' agent 令牌')}
                  style={{ marginTop: 6 }}
                >
                  <Icon name="key" size={14} /> {token ? '复制令牌' : '启用后生成令牌'}
                </button>
              </div>
            </div>

            <div className="callout">
              <Icon name="shield" size={15} />
              <div>
                <b>agent 令牌只能读</b>
                <div>
                  它只放开 /api/ai/ 下的检索与块接口，且一律按 AI 档位过滤：human/private 笔记、
                  标了敏感的块、deprecated/archived 块都返回「不存在」。写笔记、改配置、同步、删除都做不到。
                  登录口令仍是全权身份，别把它填进 agent 配置。
                </div>
              </div>
            </div>

            <h3 className="settings-section-title">待审提议（{proposals.length}）</h3>
            {proposals.length === 0 ? (
              <p className="settings-section-sub">
                {overview?.writeEnabled
                  ? '队列是空的。agent 用 kb_propose_block 提议后会出现在这里。'
                  : 'AI 写入当前关闭，agent 只能检索，不会提议。'}
              </p>
            ) : (
              proposals.map(({ proposal: p, suggestedKey, suggestedDesc }) => (
                <div className="sync-card" key={p.id}>
                  <h4>
                    <Icon name="sparkles" size={15} style={{ color: 'var(--violet)' }} />
                    {p.title}
                  </h4>
                  <p>
                    <span className="badge">{p.actor}</span> <span className="badge">{relTime(p.ts)}</span>{' '}
                    {p.domain || p.topic ? (
                      <span className="badge violet">
                        {p.domain ?? '待分类'} / {p.topic ?? '待分类'}
                      </span>
                    ) : null}
                  </p>
                  <pre className="code-block" style={{ maxHeight: 220, overflow: 'auto' }}>
                    {p.body}
                    {p.scope ? `\n\n适用：${p.scope}` : ''}
                    {p.sources?.length ? `\n来源：${p.sources.join('、')}` : ''}
                  </pre>
                  <div className="field">
                    <label className="field-label" htmlFor={`ai-target-${p.id}`}>
                      采纳到哪篇笔记
                    </label>
                    <input
                      id={`ai-target-${p.id}`}
                      className="input mono"
                      list="ai-note-keys"
                      value={targets[p.id] ?? ''}
                      placeholder={suggestedKey ? `建议：${suggestedKey}` : '填一个快捷命令'}
                      onChange={(e) => setTargets((prev) => ({ ...prev, [p.id]: e.target.value }))}
                    />
                    <span className="field-hint">
                      {suggestedKey
                        ? `${p.noteKey === suggestedKey ? '提议指定的落点' : '按分类找到的落点'}：${suggestedKey}${suggestedDesc ? `（${suggestedDesc}）` : ''}`
                        : '这个分类下没有开放给 AI 的 curated 笔记，需要指定一篇。'}
                    </span>
                  </div>
                  <div className="row" style={{ gap: 8 }}>
                    <button
                      className="btn primary"
                      disabled={busy !== null || !(targets[p.id] ?? '').trim()}
                      onClick={() => void accept(p.id)}
                    >
                      <Icon name="check" size={14} /> 采纳为 draft
                    </button>
                    <button className="btn" disabled={busy !== null} onClick={() => void reject(p.id)}>
                      <Icon name="x" size={14} /> 驳回
                    </button>
                  </div>
                </div>
              ))
            )}
            <datalist id="ai-note-keys">
              {notes.map((n) => (
                <option key={n.key} value={n.key}>
                  {n.desc}
                </option>
              ))}
            </datalist>

            <h3 className="settings-section-title">块反馈（{pendingFeedback.length} 条待处理 / 共 {feedback.length} 条）</h3>
            {feedback.length === 0 ? (
              <p className="settings-section-sub">还没有反馈。agent 用 kb_feedback 标记「错了 / 过时了」后会出现在这里。</p>
            ) : (
              <div className="col" style={{ gap: 8 }}>
                {feedback.map((f, i) => (
                  <div className="callout" key={`${f.ts}-${i}`}>
                    <Icon name={f.verdict === 'useful' ? 'check' : 'alert'} size={15} />
                    <div style={{ flex: 1 }}>
                      <b>
                        <span className={`badge ${f.verdict === 'useful' ? 'acid' : 'amber'}`}>
                          {VERDICT_LABEL[f.verdict] ?? f.verdict}
                        </span>{' '}
                        {f.noteKey} · {absDate(f.ts)} · {f.actor}
                      </b>
                      <div>{f.comment || '（没有说明）'}</div>
                      <button className="btn ghost sm" onClick={() => void viewBlock(f.blockId)}>
                        <Icon name="eye" size={13} /> 查看 {f.blockId}
                      </button>
                    </div>
                  </div>
                ))}
              </div>
            )}
          </div>
        </div>

        <div className="modal-foot">
          <button className="btn ghost sm" onClick={() => void load()} disabled={loading}>
            <Icon name="refresh" size={13} className={loading ? 'spin' : ''} /> 刷新
          </button>
          <button
            className="btn ghost sm"
            onClick={() => {
              close()
              setSettings(true)
            }}
          >
            <Icon name="settings" size={13} /> AI 接口设置
          </button>
          <span className="spacer" />
          <button className="btn" onClick={close}>
            关闭
          </button>
        </div>
      </div>
    </div>
  )
}