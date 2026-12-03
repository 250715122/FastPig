import type { EditorView } from '@codemirror/view'

let current: EditorView | null = null

export function setEditorView(view: EditorView | null): void {
  current = view
}

export function getEditorView(): EditorView | null {
  return current
}
