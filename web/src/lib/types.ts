export interface NoteMeta {
  id: string
  key: string
  title: string
  desc: string
  domain: string | null
  topic: string | null
  noteType: string | null
  layer: string | null
  visibility: string | null
  aliases: string[] | null
  tags: string[] | null
  encrypted: boolean
  locked: boolean
  deleted: boolean
  createdAt: number
  updatedAt: number
  version: number
  blockCount: number
  contentHash: string | null
  folder: string | null
}

export interface CryptoPayload {
  cipherIv: string | null
  pwdSalt: string | null
  pwdIv: string | null
  pwdWrappedDek: string | null
  masterSalt: string | null
  masterIv: string | null
  masterWrappedDek: string | null
}

export interface NoteDetail {
  meta: NoteMeta
  bodyMd: string | null
  cipherBody: string | null
  crypto: CryptoPayload | null
  assets: string[] | null
}

export interface BlockInsertion {
  line: number
  text: string
}

export interface BlockIdResult {
  body: string | null
  assigned: number
  reassigned: number
  insertions: BlockInsertion[]
}

export interface SaveOutcome {
  note: NoteDetail
  ids: BlockIdResult
  created: boolean
}

export interface BlockSummary {
  blockId: string
  noteKey: string
  title: string
  level: number
  startLine: number
  endLine: number
}

export interface BlockDetail {
  blockId: string
  noteKey: string
  title: string
  level: number
  path: string[]
  body: string
  startLine: number
  endLine: number
  status: string | null
  file: string | null
  fileStartLine: number
  fileEndLine: number
  /** 标了敏感：三路检索都搜不到这个块，AI 档位的正文里也会剔掉它。 */
  secret: boolean
  /** 空串是人写的，'ai' 是 AI 沉淀的。归属决定 AI 能不能直接改它。 */
  author: string
  /** AI 当前能不能直接改写这一块（总开关 + 归属 + 逐条授权算出来的结果）。 */
  aiWritable: boolean
  /** 分级敏感度：none/medium/high。secret 更强，单独走 secret 字段。 */
  sensitivity: string
  /** 块类型；空串表示继承所属笔记的 noteType。 */
  type: string
  /** 适用范围（自由文本），空串表示不限。 */
  scope: string
  /** 取代者块 ID，空串表示没标取代关系。 */
  supersededBy: string
  /** 结构化来源块 ID。 */
  sources: string[]
}

/** 块治理属性的一次性修改；字段缺省表示不改，空串/空数组表示摘掉。 */
export interface BlockAttrsPatch {
  type?: string
  scope?: string
  supersededBy?: string
  sources?: string[]
}

export interface SensitiveHit {
  rule: string
  level: string
  /** 已按规则打码的命中样例，可以直接展示。 */
  sample: string
  start: number
  end: number
}

/** 敏感扫描的一条命中：scanned 是这次扫出来的，marked 是笔记里已标的，effective 取两者更强。 */
export interface SensitiveFinding {
  blockId: string
  title: string
  startLine: number
  endLine: number
  scanned: string
  marked: string
  effective: string
  hits: SensitiveHit[]
}

export interface BlockHistoryEntry {
  id: number
  blockId: string
  noteKey: string
  savedAt: number
  noteVersion: number
  title: string
  body: string
  type: string
  status: string
  scope: string
  supersededBy: string
  sources: string[]
  sensitivity: string
}

export interface BlockRollbackOutcome {
  changed: boolean
  noteKey: string
  blockId: string
  version: number
  title: string
  message: string
}

export interface Suggestion {
  key: string
  desc: string
  domain: string | null
  topic: string | null
  encrypted: boolean
  blockCount: number
  match: string
}

export type Channel = 'EXACT' | 'BM25' | 'VECTOR'

export interface SearchHit {
  docId: string
  noteKey: string
  noteDesc: string
  blockId: string | null
  h1Title: string | null
  sectionTitle: string | null
  path: string | null
  startLine: number
  content: string
  status: string | null
  supersededBy: string | null
  scope: string | null
  sources: string[]
  updatedAt: number
  channels: Channel[]
  score: number
  /** local=本机知识库，其余是 kb.sources 挂载的只读知识源别名 */
  source: string
}

export interface SearchResponse {
  query: string
  tier: 'human' | 'ai'
  hits: SearchHit[]
  total: number
  tookMs: number
  available: boolean
  message: string | null
  weights: Record<string, number>
  topK: number
  candidates: number
  perNoteQuota: number
  fullBody: boolean
}

export interface TaxonomyTopic {
  name: string
  aliases: string[]
}

export interface TaxonomyDomain {
  name: string
  topics: TaxonomyTopic[]
}

export interface Taxonomy {
  version: number
  domains: TaxonomyDomain[]
  noteTypes: string[]
  layers: string[]
  visibilities: string[]
}

export interface TreeNote {
  key: string
  title: string
  domain: string | null
  topic: string | null
  encrypted: boolean
  blockCount: number
}

export interface TreeTopic {
  domain: string
  topic: string
  notes: TreeNote[]
}

export interface TreeDomain {
  name: string
  topics: TreeTopic[]
  noteCount: number
}

export interface TreeSnapshot {
  domains: TreeDomain[]
  noteCount: number
  topicCount: number
  blockCount: number
}

export interface ConfigItem {
  key: string
  label: string
  category: string
  categoryLabel: string
  value: string
  def: string
  type: 'string' | 'int' | 'double' | 'boolean'
  min: number | null
  max: number | null
  needsReindex: boolean
  /** 值已遮蔽，真值要经 /api/config/secret 单独取回 */
  secret: boolean
}

export interface IndexStatus {
  state: string
  message: string
  available: boolean
  /** 起不来的原因是 vector_index 写锁被另一个进程（通常是桌面端）占用。 */
  lockContended?: boolean
  /** 写锁在别的进程手里，但盘上有对端提交的索引：检索照常，本端不写索引。 */
  readOnly?: boolean
  indexedCount: number
  schemaOutdated: boolean
  rebuilding: boolean
  current: number
  total: number
  modelDownloaded: boolean
  provider: string
  dimension: number
  weights: Record<string, number>
}

export interface SyncStatus {
  enabled: boolean
  configured: boolean
  provider: string
  remotePath: string
  autoUploadMinutes: number
  syncOnStart: boolean
  syncOnExit: boolean
  message: string | null
}

export interface WebInfo {
  enabled: boolean
  bind: string
  port: number
  sessionTtl: number
  syncEnabled: boolean
  sessions: number
  subscribers: number
}

export interface ConfigResponse {
  items: ConfigItem[]
  categories: string[]
  masterPasswordSet: boolean
  web: WebInfo
  index: IndexStatus
}

export interface SystemInfo {
  app: string
  baseDir: string
  notesDir: string
  dbPath: string
  noteCount: number
  topicCount: number
  domainCount: number
  blockCount: number
  javaVersion: string
  startedAt: number
  uptimeMs: number
  lastSyncAt: number
  index: IndexStatus
  sync: SyncStatus
  masterPasswordSet: boolean
  autosaveSeconds: number
  previewSectionOnKb: number
  previewSectionOffKb: number
}

export interface AuthStatus {
  authenticated: boolean
  setupRequired: boolean
  loopback: boolean
  masterPasswordSet: boolean
  passwordMinLength: number
}

export interface DeleteOutcome {
  key: string
  undoUntil: number
}

export interface AssetOutcome {
  name: string
  url: string
  size: number
}

export interface GuessResult {
  domain: string | null
  topic: string | null
  source: string
}

export interface SyncOutcome {
  ok: boolean
  message: string
  tookMs: number
}

export interface SaveRequest {
  key?: string
  desc?: string
  title?: string
  bodyMd?: string
  domain?: string | null
  topic?: string | null
  noteType?: string | null
  layer?: string | null
  visibility?: string | null
  aliases?: string[]
  tags?: string[]
  expectedVersion?: number
  encrypted?: boolean
  cipherIv?: string | null
  pwdSalt?: string | null
  pwdIv?: string | null
  pwdWrappedDek?: string | null
  masterSalt?: string | null
  masterIv?: string | null
  masterWrappedDek?: string | null
  assets?: string[]
  plaintextHash?: string
}
export interface AiOverview {
  mcpEnabled: boolean
  writeEnabled: boolean
  pending: number
  feedbackWrong: number
  feedbackOutdated: number
  aiNoteCount: number
  aiBlockCount: number
  inboxFile: string
  writePolicy: AiWritePolicy
}

/** 一条 AI 直接写入授权。until=0 表示永久；expired 由服务端按当前时间算好。 */
export interface AiGrantView {
  kind: 'note' | 'block'
  target: string
  desc: string
  by: string
  at: number
  until: number
  reason: string
  expired: boolean
}

/**
 * AI 写入权限的全貌。面板拿到的是全量授权清单，agent 通过 /api/ai/write-policy
 * 拿到的只列它自己够得着的目标——否则授权清单就成了存在性探针。
 */
export interface AiWritePolicy {
  writeEnabled: boolean
  aiOwnWritable: boolean
  humanAllWritable: boolean
  appendDirect: boolean
  grantsEnabled: boolean
  grantTtlDays: number
  maxChars: number
  grants: AiGrantView[]
}

export interface AiProposal {
  id: string
  ts: number
  actor: string
  noteKey: string | null
  domain: string | null
  topic: string | null
  title: string
  body: string
  scope: string | null
  sources: string[] | null
}

export interface ProposalView {
  proposal: AiProposal
  suggestedKey: string | null
  suggestedDesc: string | null
}

export interface AcceptOutcome {
  noteKey: string
  blockId: string | null
  version: number
  message: string
}

export interface AiFeedback {
  ts: number
  blockId: string
  noteKey: string
  verdict: string
  comment: string | null
  actor: string
}

export interface HealthFinding {
  blockId: string
  noteKey: string
  title: string
  startLine: number
  otherBlockId: string | null
  otherNoteKey: string | null
  otherTitle: string | null
  detail: string
}

export interface HealthSection {
  key: string
  title: string
  summary: string
  findings: HealthFinding[]
}

export interface HealthReport {
  generatedAt: string
  file: string
  markdown: string
  notes: number
  blocks: number
  sections: HealthSection[]
}
