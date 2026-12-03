/**
 * 放射视图的径向树布局。
 *
 * mermaid 的 cose-bilkent 只看成一张普通图，边从根放射出去时会扫过同层节点
 * （实测 66 条边里有 11 条穿过非端点节点）。这里按树结构自己摆位置：
 * 每层一个同心圆，子树按切向需求分扇区，父→子的连线只走自己的扇区，
 * 几何上保证节点不重叠、连线不穿过别的节点。
 *
 * 纯函数，不碰 DOM：舞台量好每个节点的自然尺寸后调用。
 */

export interface RadialInput {
  /** 可见父节点槽位，根为 -1 */
  parent: number
  /** 节点自然宽度/高度（含扩展形状外扩） */
  w: number
  h: number
}

export interface RadialLayout {
  /** 每个槽位的中心坐标（已平移到 margin 之内） */
  pos: { x: number; y: number }[]
  root: number
  width: number
  height: number
}

export interface RadialOpts {
  /** 同层相邻节点的切向间距 */
  gapT?: number
  /** 层与层之间的径向间距 */
  gapR?: number
  /** 四周留白 */
  margin?: number
  /** 找洞最多跑几轮，0/缺省=按图规模自动 */
  rounds?: number
}

const TWO_PI = Math.PI * 2
const TAU_SAFE = TWO_PI * 0.98
const START = -Math.PI / 2

const clampMin = (v: number, lo: number) => (v < lo ? lo : v)

/** 角度还没定下来时，先按斜放 45° 估节点占位。 */
const BOOT_ANGLE = -Math.PI / 4

/** 线段是否穿过矩形（Liang–Barsky 裁剪）。 */
function segHitsBox(
  x1: number,
  y1: number,
  x2: number,
  y2: number,
  l: number,
  r: number,
  t: number,
  b: number,
): boolean {
  const dx = x2 - x1
  const dy = y2 - y1
  let t0 = 0
  let t1 = 1
  const p = [-dx, dx, -dy, dy]
  const q = [x1 - l, r - x1, y1 - t, b - y1]
  for (let i = 0; i < 4; i++) {
    if (p[i] === 0) {
      if (q[i] < 0) return false
      continue
    }
    const s = q[i] / p[i]
    if (p[i] < 0) {
      if (s > t1) return false
      if (s > t0) t0 = s
    } else {
      if (s < t0) return false
      if (s < t1) t1 = s
    }
  }
  return t1 > t0
}

export function radialLayout(nodes: RadialInput[], opts: RadialOpts = {}): RadialLayout {
  const n = nodes.length
  if (n <= 0) return { pos: [], root: -1, width: 1, height: 1 }
  const gapT = opts.gapT ?? 26
  const gapR = opts.gapR ?? 34
  const margin = opts.margin ?? 28
  const pad = Math.min(gapT, gapR) / 2

  const root = nodes.findIndex((nd) => nd.parent < 0)
  const pos = nodes.map(() => ({ x: 0, y: 0 }))
  if (root < 0) return { pos, root: -1, width: 1, height: 1 }

  const children: number[][] = Array.from({ length: n }, () => [])
  const depth = new Array<number>(n).fill(-1)
  const order: number[] = [root]
  depth[root] = 0
  for (let qi = 0; qi < order.length; qi++) {
    const i = order[qi]
    for (let j = 0; j < n; j++) {
      if (j !== i && nodes[j].parent === i && depth[j] < 0) {
        depth[j] = depth[i] + 1
        children[i].push(j)
        order.push(j)
      }
    }
  }
  // 数据异常（父链成环）时够不到的节点挂到根下，宁可挤一排也不要丢节点
  for (let j = 0; j < n; j++) {
    if (depth[j] < 0) {
      depth[j] = 1
      children[root].push(j)
      order.push(j)
    }
  }

  const maxDepth = Math.max(...depth)
  if (maxDepth <= 0) {
    pos[root] = { x: margin + nodes[root].w / 2, y: margin + nodes[root].h / 2 }
    return { pos, root, width: nodes[root].w + margin * 2, height: nodes[root].h + margin * 2 }
  }

  // 矩形在极坐标下占的是「切向半宽 + 径向半宽」，按各自角度算，
  // 比整块按外接圆留位省一半以上空间（长标签节点尤其明显）。
  const angle = new Array<number>(n).fill(BOOT_ANGLE)
  angle[root] = START
  const halfT = (i: number) =>
    (nodes[i].w * Math.abs(Math.sin(angle[i])) + nodes[i].h * Math.abs(Math.cos(angle[i]))) / 2
  const halfR = (i: number) =>
    (nodes[i].w * Math.abs(Math.cos(angle[i])) + nodes[i].h * Math.abs(Math.sin(angle[i]))) / 2

  const ring = new Array<number>(maxDepth + 1).fill(0)
  const layerMax = (d: number, f: (i: number) => number) => {
    let m = 0
    for (let i = 0; i < n; i++) if (depth[i] === d) m = Math.max(m, f(i))
    return m
  }
  const baseRing = new Array<number>(maxDepth + 1).fill(0)
  for (let d = 1; d <= maxDepth; d++) {
    baseRing[d] = baseRing[d - 1] + layerMax(d - 1, halfR) + gapR + layerMax(d, halfR)
  }
  for (let d = 1; d <= maxDepth; d++) ring[d] = baseRing[d]

  /** 子树要占的角宽：叶子按自己那层圆周的切向宽度，父按各子之和。 */
  const demand = (): number[] => {
    const need = new Array<number>(n).fill(0)
    for (let oi = order.length - 1; oi >= 0; oi--) {
      const i = order[oi]
      const own = depth[i] > 0 ? (2 * halfT(i) + gapT) / clampMin(ring[depth[i]], 1) : 0
      if (!children[i].length) {
        need[i] = own
        continue
      }
      let sum = 0
      for (const c of children[i]) sum += need[c]
      need[i] = Math.max(own, sum)
    }
    return need
  }

  /** 按需求把父节点的扇区切给子节点，子节点落在自己扇区的角平分线上。 */
  const sector = new Array<number>(n).fill(0)
  const allocate = (need: number[]) => {
    sector.fill(0)
    sector[root] = TWO_PI
    const stack: number[] = [root]
    while (stack.length) {
      const i = stack.pop() as number
      const kids = children[i]
      if (!kids.length) continue
      let sum = 0
      for (const c of kids) sum += need[c]
      let cursor = angle[i] - sector[i] / 2
      for (const c of kids) {
        const span = sum > 0 ? (sector[i] * need[c]) / sum : sector[i] / kids.length
        angle[c] = cursor + span / 2
        sector[c] = span
        cursor += span
        stack.push(c)
      }
    }
  }

  /**
   * 半径按层撑开：哪一层切向挤了只撑那一层。wedge=true 时再按每个节点自己
   * 的扇区角宽撑——那一版数学上就不会撞，留作兜底；默认按整圈摊，紧得多，
   * 挤出来的少数重叠交给下面的整支校验搜索解决。角度↔半径互相影响，交替跑几轮。
   */
  const inflate = (wedge: boolean) => {
    for (let d = 1; d <= maxDepth; d++) {
      let tang = 0
      for (let i = 0; i < n; i++) if (depth[i] === d) tang += 2 * halfT(i) + gapT
      const spread = tang / TAU_SAFE
      const prevHalf = d > 1 ? layerMax(d - 1, halfR) : halfR(root)
      let r = Math.max(ring[d], spread, (d > 1 ? ring[d - 1] : 0) + prevHalf + gapR + layerMax(d, halfR))
      if (wedge) {
        for (let i = 0; i < n; i++) {
          if (depth[i] !== d) continue
          r = Math.max(r, (2 * halfT(i) + gapT) / Math.max(sector[i], 0.02))
        }
      }
      ring[d] = r
    }
  }

  const par = new Array<number>(n).fill(-1)
  for (const i of order) for (const c of children[i]) par[c] = i
  const cosA = new Float64Array(n)
  const sinA = new Float64Array(n)
  for (let i = 0; i < n; i++) {
    cosA[i] = Math.cos(angle[i])
    sinA[i] = Math.sin(angle[i])
  }

  /* 每个节点只沿自己的射线挪，一次挪一整支（含所有子孙），每个候选位都全局
     校验一遍：框不互压、自己新画的边不压别人的框、别人的边不压自己的新框。
     先按整支往最里侧找洞，找不到再单点找洞——只沿射线动不改角度，边收边让
     一定收敛，收下来的画布比按层一刀切小一大截。 */
  const rho = new Float64Array(n)
  const curL = new Float64Array(n)
  const curR = new Float64Array(n)
  const curT = new Float64Array(n)
  const curB = new Float64Array(n)
  const candX = new Float64Array(n)
  const candY = new Float64Array(n)
  const candL = new Float64Array(n)
  const candR = new Float64Array(n)
  const candT = new Float64Array(n)
  const candB = new Float64Array(n)
  const stamp = new Int32Array(n).fill(-1)
  let gen = 0
  /** 该节点与父节点之间真正画出来的那段（贴边收缩后） */
  const edgeOf = new Array<[number, number, number, number] | null>(n).fill(null)
  const edgeBox = new Float64Array(n * 4)

  const gx = (k: number) => (stamp[k] === gen ? candX[k] : pos[k].x)
  const gy = (k: number) => (stamp[k] === gen ? candY[k] : pos[k].y)
  const gl = (k: number) => (stamp[k] === gen ? candL[k] : curL[k])
  const gr = (k: number) => (stamp[k] === gen ? candR[k] : curR[k])
  const gt = (k: number) => (stamp[k] === gen ? candT[k] : curT[k])
  const gb = (k: number) => (stamp[k] === gen ? candB[k] : curB[k])

  /** 两端贴边框外 4px，和 radialEdgePath 画的是同一条直线。 */
  const drawnXY = (
    a: number,
    b: number,
    ax: number,
    ay: number,
    bx: number,
    by: number,
  ): [number, number, number, number] | null => {
    const dx = bx - ax
    const dy = by - ay
    const len = Math.hypot(dx, dy)
    if (len < 2) return null
    const ux = dx / len
    const uy = dy / len
    const p1 = anchor(ax, ay, nodes[a].w, nodes[a].h, ux, uy)
    const p2 = anchor(bx, by, nodes[b].w, nodes[b].h, -ux, -uy)
    const gap = Math.min(4, len / 8)
    return [p1.x + ux * gap, p1.y + uy * gap, p2.x - ux * gap, p2.y - uy * gap]
  }
  const drawn = (a: number, b: number) => drawnXY(a, b, gx(a), gy(a), gx(b), gy(b))

  const syncEdge = (k: number) => {
    const s = k === root ? null : drawnXY(par[k], k, pos[par[k]].x, pos[par[k]].y, pos[k].x, pos[k].y)
    edgeOf[k] = s
    if (s) {
      edgeBox[k * 4] = Math.min(s[0], s[2])
      edgeBox[k * 4 + 1] = Math.max(s[0], s[2])
      edgeBox[k * 4 + 2] = Math.min(s[1], s[3])
      edgeBox[k * 4 + 3] = Math.max(s[1], s[3])
    }
  }

  const commit = (i: number, r: number) => {
    rho[i] = r
    pos[i].x = cosA[i] * r
    pos[i].y = sinA[i] * r
    const hw = nodes[i].w / 2 + pad
    const hh = nodes[i].h / 2 + pad
    curL[i] = pos[i].x - hw
    curR[i] = pos[i].x + hw
    curT[i] = pos[i].y - hh
    curB[i] = pos[i].y + hh
    // 子节点的连线另一端就在自己身上，i 一动它们也得跟着重画，
    // 否则校验用的是旧线段，好位置会被误判成被挡住。
    syncEdge(i)
    for (const c of children[i]) syncEdge(c)
  }

  const subOf = (i: number): number[] => {
    const out: number[] = []
    const stack: number[] = [i]
    while (stack.length) {
      const m = stack.pop() as number
      out.push(m)
      for (const c of children[m]) stack.push(c)
    }
    return out
  }

  /** 整支沿各自射线挪 delta 之后是否仍然干净（先父后子，子孙一定在支内）。 */
  const fits = (sub: number[], delta: number): boolean => {
    gen++
    for (const k of sub) {
      const r = rho[k] + delta
      if (r <= 1) return false
      stamp[k] = gen
      candX[k] = cosA[k] * r
      candY[k] = sinA[k] * r
      const hw = nodes[k].w / 2 + pad
      const hh = nodes[k].h / 2 + pad
      candL[k] = candX[k] - hw
      candR[k] = candX[k] + hw
      candT[k] = candY[k] - hh
      candB[k] = candY[k] + hh
    }
    for (const m of sub) {
      for (let k = 0; k < n; k++) {
        if (k === m) continue
        if (candL[m] < gr(k) && candR[m] > gl(k) && candT[m] < gb(k) && candB[m] > gt(k)) return false
      }
    }
    /* 端点会动的边：支内节点自己的入边，加上支内节点的孩子（单点收时孩子不跟着动，
       但那根线的另一端确实在挪）。这些一律按新坐标重画再判，其余边用缓存的。 */
    const moved: number[] = []
    for (const m of sub) {
      moved.push(m)
      for (const c of children[m]) if (stamp[c] !== gen) moved.push(c)
    }
    for (const m of moved) {
      if (m === root) continue
      const s = drawn(par[m], m)
      if (!s) continue
      const xa = Math.min(s[0], s[2])
      const xb = Math.max(s[0], s[2])
      const ya = Math.min(s[1], s[3])
      const yb = Math.max(s[1], s[3])
      for (let k = 0; k < n; k++) {
        if (k === m || k === par[m]) continue
        if (xb < gl(k) || xa > gr(k) || yb < gt(k) || ya > gb(k)) continue
        if (segHitsBox(s[0], s[1], s[2], s[3], gl(k), gr(k), gt(k), gb(k))) return false
      }
    }
    for (const m of sub) {
      for (let k = 0; k < n; k++) {
        if (k === root || stamp[k] === gen || stamp[par[k]] === gen) continue
        const s = edgeOf[k]
        if (!s) continue
        if (edgeBox[k * 4 + 1] < candL[m] || edgeBox[k * 4] > candR[m]) continue
        if (edgeBox[k * 4 + 3] < candT[m] || edgeBox[k * 4 + 2] > candB[m]) continue
        if (segHitsBox(s[0], s[1], s[2], s[3], candL[m], candR[m], candT[m], candB[m])) return false
      }
    }
    return true
  }

  let sweepDist = 0
  const apply = (sub: number[], delta: number) => {
    sweepDist += Math.abs(delta) * sub.length
    for (const k of sub) commit(k, rho[k] + delta)
  }

  const step = 6
  const inner = (sub: number[], lo: number): number | null => {
    for (let d = lo; d <= -step; d += step) if (fits(sub, d)) return d
    return null
  }
  const nearest = (sub: number[], from: number, to: number, dir: number): number | null => {
    for (let d = from; dir < 0 ? d >= to : d <= to; d += dir * step) if (fits(sub, d)) return d
    return null
  }

  /**
   * 收完之后再整体核一遍：判定用节点框外扩 2px，比"真的压上"稍严一点，
   * 又不至于为搜索时留的 pad 余量把整张图退回宽松布局。
   */
  const settled = (): boolean => {
    const inset = pad - 2
    for (let i = 0; i < n; i++) {
      for (let j = i + 1; j < n; j++) {
        if (curL[i] + inset < curR[j] - inset && curT[i] + inset < curB[j] - inset) return false
      }
      const s = edgeOf[i]
      if (!s) continue
      for (let k = 0; k < n; k++) {
        if (k === i || k === par[i]) continue
        if (segHitsBox(s[0], s[1], s[2], s[3], curL[k] + inset, curR[k] - inset, curT[k] + inset, curB[k] - inset)) {
          return false
        }
      }
    }
    return true
  }

  const sweep = () => {
    let touched = 0
    sweepDist = 0
    for (let oi = order.length - 1; oi >= 0; oi--) {
      const i = order[oi]
      if (i === root) continue
      const sub = subOf(i)
      const lo = Math.min(rho[par[i]] + gapR * 0.4 - rho[i], -step)
      if (fits(sub, 0)) {
        const d1 = inner([i], lo)
        if (d1 !== null) {
          apply([i], d1)
          touched++
          continue
        }
        const d2 = inner(sub, lo)
        if (d2 !== null) {
          apply(sub, d2)
          touched++
        }
        continue
      }
      // 当前位被占：整支内收 → 单点内收 → 单点外让 → 整支外让，取离现在最近的空位
      const tries: [number[], number, number, number][] = [
        [[i], -step, lo, -1],
        [sub, -step, lo, -1],
        [[i], step, 5000, 1],
        [sub, step, 5000, 1],
      ]
      for (const [s, from, to, dir] of tries) {
        const d = nearest(s, from, to, dir)
        if (d === null) continue
        apply(s, d)
        touched++
        break
      }
    }
    return touched
  }

  const placeAll = (wedge: boolean) => {
    for (let d = 1; d <= maxDepth; d++) ring[d] = baseRing[d]
    allocate(demand())
    for (let pass = 0; pass < 3; pass++) {
      inflate(wedge)
      allocate(demand())
    }
    for (let i = 0; i < n; i++) {
      cosA[i] = Math.cos(angle[i])
      sinA[i] = Math.sin(angle[i])
    }
    for (const i of order) commit(i, i === root ? 0 : ring[depth[i]])
    // 内收的上限按父节点"当前"半径算，父节点自己还在往外挪时，深层子节点根本没机会贴着它落位。
    // 4 轮会在收敛前截断，最外圈新增的子节点就被丢在几倍层间距的半径上（demo 实测新边 1257px = 5.2× 中位数）。
    // 但一轮 sweep 的代价随 n² 涨（134 节点约 60ms，335 节点约 2.7s），大图不能再加，否则每次改节点都要卡几秒。
    // 折中：中小图放开到跑满，大图保持 4 轮；两边都在"整轮平均每节点挪不到层间距的 1/8"时提前收手。
    const maxRound = opts.rounds && opts.rounds > 0 ? opts.rounds : n > 150 ? 4 : 12
    const jitter = (n * gapR) / 8
    for (let round = 0; round < maxRound; round++) {
      if (!sweep()) break
      if (sweepDist < jitter) break
    }
  }

  placeAll(false)
  if (!settled()) placeAll(true)

  let minX = Infinity
  let minY = Infinity
  let maxX = -Infinity
  let maxY = -Infinity
  for (let i = 0; i < n; i++) {
    minX = Math.min(minX, pos[i].x - nodes[i].w / 2)
    minY = Math.min(minY, pos[i].y - nodes[i].h / 2)
    maxX = Math.max(maxX, pos[i].x + nodes[i].w / 2)
    maxY = Math.max(maxY, pos[i].y + nodes[i].h / 2)
  }
  const dx = margin - minX
  const dy = margin - minY
  for (let i = 0; i < n; i++) {
    pos[i].x += dx
    pos[i].y += dy
  }
  return { pos, root, width: maxX - minX + margin * 2, height: maxY - minY + margin * 2 }
}

const round2 = (v: number) => Math.round(v * 100) / 100

/** 从节点中心沿方向到矩形边框的落点。 */
function anchor(
  cx: number,
  cy: number,
  w: number,
  h: number,
  dx: number,
  dy: number,
): { x: number; y: number } {
  const ax = Math.abs(dx)
  const ay = Math.abs(dy)
  const tx = ax > 1e-9 ? w / 2 / ax : Infinity
  const ty = ay > 1e-9 ? h / 2 / ay : Infinity
  const t = Math.min(tx, ty)
  return { x: cx + dx * t, y: cy + dy * t }
}

/**
 * 父→子连线：两端贴在节点边框外 4px，走直线。
 * 直线只在父子两人之间，不会扫出扇区去碰别的节点。
 */
export function radialEdgePath(
  cx: number[],
  cy: number[],
  w: number[],
  h: number[],
  a: number,
  b: number,
): string {
  const ux = cx[b] - cx[a]
  const uy = cy[b] - cy[a]
  const len = Math.hypot(ux, uy)
  if (!Number.isFinite(len) || len < 2) return ''
  const u = { x: ux / len, y: uy / len }
  const p1 = anchor(cx[a], cy[a], w[a], h[a], u.x, u.y)
  const p2 = anchor(cx[b], cy[b], w[b], h[b], -u.x, -u.y)
  const gap = Math.min(4, len / 8)
  const s1 = { x: p1.x + u.x * gap, y: p1.y + u.y * gap }
  const s2 = { x: p2.x - u.x * gap, y: p2.y - u.y * gap }
  const k = len * 0.32
  const c1 = { x: s1.x + u.x * k, y: s1.y + u.y * k }
  const c2 = { x: s2.x - u.x * k, y: s2.y - u.y * k }
  return `M ${round2(s1.x)} ${round2(s1.y)} C ${round2(c1.x)} ${round2(c1.y)}, ${round2(c2.x)} ${round2(c2.y)}, ${round2(s2.x)} ${round2(s2.y)}`
}
