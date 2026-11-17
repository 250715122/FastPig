import { useState } from 'react'
import { useStore } from '../lib/store'
import { Icon } from './Icons'

/**
 * 混合检索三路一起没接上时的常驻提示条。三路共用同一份 Lucene 索引，
 * 索引打不开就不只是搜不准，而是搜不出。
 *
 * 状态栏那个胶囊只在 title 里放原因，鼠标不悬停就看不见；而最常见的原因
 * （桌面端占着 vector_index 写锁）恰恰是最需要说清楚的——不然人只会觉得
 * 网页端搜索变笨了，想不到是另一台客户端在跑。
 */
export default function IndexNotice() {
  const indexStatus = useStore((s) => s.indexStatus)
  const reconnectIndex = useStore((s) => s.reconnectIndex)
  const [hiddenFor, setHiddenFor] = useState<string | null>(null)

  if (!indexStatus || indexStatus.rebuilding) return null
  const readOnly = indexStatus.readOnly === true
  if (indexStatus.available && !readOnly) return null
  if (hiddenFor === indexStatus.message) return null

  if (readOnly) {
    return (
      <div className="callout info index-notice" role="status">
        <Icon name="alert" size={15} />
        <div className="index-notice-main">
          <b>检索走只读索引</b>
          <div>
            vector_index 的写锁在另一个进程（通常是桌面端 FastPig）手里。读本来就不需要写锁，所以精确、关键词、语义三路照常，
            读的是对端最近一次已提交的索引；唯一的差别是这里保存的笔记暂时不进索引，等对端提交或退出后升回可写即可。
          </div>
        </div>
        <button className="btn sm" onClick={() => void reconnectIndex()}>
          <Icon name="refresh" size={12} /> 尝试升回可写
        </button>
        <button
          className="icon-btn sm"
          onClick={() => setHiddenFor(indexStatus.message)}
          title="关闭提示（状态栏仍会标黄）"
          aria-label="关闭提示"
        >
          <Icon name="x" size={13} />
        </button>
      </div>
    )
  }

  const locked = indexStatus.lockContended === true
  return (
    <div className="callout warn index-notice" role="status">
      <Icon name="alert" size={15} />
      <div className="index-notice-main">
        <b>{locked ? '检索不可用：索引被另一个进程占用' : '检索不可用'}</b>
        <div>
          {locked
            ? 'vector_index 同一时刻只允许一个进程写入，现在写锁多半在另一个 FastPig（通常是桌面端）手里。精确、关键词、语义三路共用这一份索引，锁拿不到就三路一起失效，这里搜不出结果；笔记列表、打开与编辑、顶栏 key 前缀联想都不受影响。退出对端后点「重试接入」即可接上，不必重启本服务，也不会重算索引。'
            : indexStatus.message || '索引未就绪，混合检索暂时不可用。'}
        </div>
      </div>
      <button className="btn sm" onClick={() => void reconnectIndex()}>
        <Icon name="refresh" size={12} /> 重试接入
      </button>
      <button
        className="icon-btn sm"
        onClick={() => setHiddenFor(indexStatus.message)}
        title="关闭提示（状态栏仍会标红）"
        aria-label="关闭提示"
      >
        <Icon name="x" size={13} />
      </button>
    </div>
  )
}
