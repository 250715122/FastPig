import { create } from 'zustand'

export type FindMatch = { from: number; to: number }
export type FindSurface = 'editor' | 'preview'
export type FindReport = { count: number; active: number }

const EMPTY: FindReport = { count: 0, active: 0 }

type FindStore = {
  open: boolean
  query: string
  caseSensitive: boolean
  /** 请求跳转的命中序号；各面板按自己的命中数截断，不要求完全一致 */
  index: number
  editor: FindReport
  preview: FindReport
  openFind: () => void
  closeFind: () => void
  reset: () => void
  setQuery: (q: string) => void
  toggleCase: () => void
  step: (delta: number, count: number) => void
  report: (surface: FindSurface, report: FindReport) => void
}

export const useFind = create<FindStore>((set, get) => ({
  open: false,
  query: '',
  caseSensitive: false,
  index: 0,
  editor: EMPTY,
  preview: EMPTY,
  openFind: () => set({ open: true }),
  closeFind: () => set({ open: false, editor: EMPTY, preview: EMPTY }),
  reset: () => set({ open: false, query: '', caseSensitive: false, index: 0, editor: EMPTY, preview: EMPTY }),
  setQuery: (query) => set({ query, index: 0 }),
  toggleCase: () => set((s) => ({ caseSensitive: !s.caseSensitive, index: 0 })),
  step: (delta, count) =>
    set((s) => ({ index: count > 0 ? (((s.index + delta) % count) + count) % count : 0 })),
  report: (surface, r) => {
    const cur = surface === 'editor' ? get().editor : get().preview
    if (cur.count !== r.count || cur.active !== r.active) {
      set(surface === 'editor' ? { editor: r } : { preview: r })
    }
  },
}))

/** 纯文本命中位置，编辑器与预览共用同一套口径（按 UTF-16 偏移）。 */
export function findMatches(text: string, query: string, caseSensitive: boolean, limit = 2000): FindMatch[] {
  if (!query) return []
  const hay = caseSensitive ? text : text.toLowerCase()
  const needle = caseSensitive ? query : query.toLowerCase()
  const out: FindMatch[] = []
  let from = 0
  while (out.length < limit) {
    const i = hay.indexOf(needle, from)
    if (i < 0) break
    out.push({ from: i, to: i + needle.length })
    from = i + Math.max(1, needle.length)
  }
  return out
}
