/**
 * 知识图谱展示算法，借鉴 WeKnora 的 wikiGraphLayout：
 * - 节点半径按度数平方根缩放，叶子小、枢纽大
 * - 连通分量先做生成树播种（径向扇形），再按包围盒货架式排布
 * - 力导向使用网格分桶斥力 + 边弹簧 + 碰撞消解，不使用全局向心力（避免挤成球）
 * - 标签按优先级贪心避让，只显示能放下的部分
 */

/** 度数到半径：平方根缩放，限制在 6–24，保证中文标签下仍可读 */
export function nodeRadius(linkCount = 0) {
  const deg = Math.max(0, linkCount)
  return Math.max(6, Math.min(24, 4 + Math.sqrt(deg) * 1.8))
}

/** 关系强度（1–10）映射为线宽 */
export function edgeWidth(weight = 1) {
  return 1.1 + Math.min(3.6, Math.max(0, weight - 1) * 0.42)
}

/** 节点名称显示：过长截断，避免单个标签占满画布 */
export function labelText(name, max = 14) {
  return name && name.length > max ? name.slice(0, max) + '…' : name || ''
}

/** 关系标签是否显示：选中/悬停的关系必显，其余只显示强关系 */
export function edgeLabelVisible(edge, selectedName, hoveredName, threshold = 5.5) {
  if (selectedName && (edge.source === selectedName || edge.target === selectedName)) return true
  if (hoveredName && (edge.source === hoveredName || edge.target === hoveredName)) return true
  return (edge.weight || 1) >= threshold
}

/**
 * 计算整张图的坐标与半径。
 *
 * @param {Array} nodes 节点（就地写入 linkCount/x/y/r）
 * @param {Array} edges 边
 * @param {number} width 画布宽
 * @param {number} height 画布高
 */
export function layoutGraph(nodes, edges, width, height) {
  if (!nodes || !nodes.length) return
  const byName = new Map(nodes.map((n) => [n.name, n]))
  const adjacency = buildAdjacency(nodes, edges, byName)
  const degree = new Map(nodes.map((n) => [n.name, 0]))
  edges.forEach((e) => {
    if (byName.has(e.source) && byName.has(e.target)) {
      degree.set(e.source, (degree.get(e.source) || 0) + 1)
      degree.set(e.target, (degree.get(e.target) || 0) + 1)
    }
  })

  nodes.forEach((n) => {
    n.linkCount = degree.get(n.name) || 0
    n.r = nodeRadius(n.linkCount)
    n.vx = 0
    n.vy = 0
  })

  const components = connectedComponents(nodes, adjacency, degree)
  const groups = components.map((names) => seedComponent(names, adjacency, degree, nodes, byName))
  packComponents(groups)
  // 播种/排布结果回写到真实节点，后续力导向与渲染都基于这里的坐标
  groups.forEach((group) => group.forEach((p) => {
    const node = byName.get(p.name)
    node.x = p.x
    node.y = p.y
  }))

  refine(nodes, edges, byName)

  fitToCanvas(nodes, width, height)
}

/** 邻接表（仅保留出现在节点列表里的端点） */
function buildAdjacency(nodes, edges, byName) {
  const adjacency = new Map(nodes.map((n) => [n.name, []]))
  edges.forEach((e) => {
    if (byName.has(e.source) && byName.has(e.target) && e.source !== e.target) {
      adjacency.get(e.source).push(e.target)
      adjacency.get(e.target).push(e.source)
    }
  })
  return adjacency
}

/** 连通分量，按节点数从大到小返回 */
function connectedComponents(nodes, adjacency, degree) {
  const visited = new Set()
  const comps = []
  const ordered = [...nodes].sort((a, b) => (degree.get(b.name) || 0) - (degree.get(a.name) || 0))
  ordered.forEach((start) => {
    if (visited.has(start.name)) return
    const names = []
    const queue = [start.name]
    visited.add(start.name)
    for (let i = 0; i < queue.length; i++) {
      const cur = queue[i]
      names.push(cur)
      adjacency.get(cur).forEach((nb) => {
        if (!visited.has(nb)) {
          visited.add(nb)
          queue.push(nb)
        }
      })
    }
    comps.push(names)
  })
  return comps
}

/**
 * 单个分量的径向生成树播种：以度数最高的节点为根，
 * 子节点按子树规模瓜分父节点的角度扇形，半径随深度递增。
 */
function seedComponent(names, adjacency, degree, nodes, byName) {
  const set = new Set(names)
  const root = names.reduce((best, n) =>
    (degree.get(n) || 0) >= (degree.get(best) || 0) ? n : best, names[0])

  // BFS 生成树，避免无向图成环导致重复挂载
  const children = new Map(names.map((n) => [n, []]))
  const visited = new Set([root])
  const order = [root]
  for (let i = 0; i < order.length; i++) {
    const cur = order[i]
    adjacency.get(cur).forEach((nb) => {
      if (set.has(nb) && !visited.has(nb)) {
        visited.add(nb)
        children.get(cur).push(nb)
        order.push(nb)
      }
    })
  }

  // 自底向上统计子树规模，用于分配扇形宽度
  const subtree = new Map()
  for (let i = order.length - 1; i >= 0; i--) {
    const name = order[i]
    let size = 1
    children.get(name).forEach((c) => { size += subtree.get(c) || 1 })
    subtree.set(name, size)
  }

  const positions = new Map()
  const place = (name, cx, cy, angleStart, angleEnd, depth) => {
    positions.set(name, { x: cx, y: cy })
    const kids = children.get(name)
    if (!kids.length) return
    const total = kids.reduce((s, k) => s + (subtree.get(k) || 1), 0)
    // 距离随层级增长；子树越大分支越长，避免大分支被挤在小扇区里
    const base = 145 + depth * 10
    let a = angleStart
    kids.forEach((kid) => {
      const span = ((angleEnd - angleStart) * (subtree.get(kid) || 1)) / total
      const mid = a + span / 2
      const share = (subtree.get(kid) || 1) / total
      const dist = base * (0.75 + 0.5 * Math.min(1, share * 2))
      place(kid, cx + Math.cos(mid) * dist, cy + Math.sin(mid) * dist,
        a, a + span, depth + 1)
      a += span
    })
  }
  place(root, 0, 0, -Math.PI / 2 + Math.PI * 0.25, Math.PI * 1.5, 0)

  return names.map((name) => {
    const p = positions.get(name) || { x: 0, y: 0 }
    return { name, x: p.x, y: p.y, r: byName.get(name).r }
  })
}

/** 分量包围盒货架排布：按面积从大到小逐行摆放，整体居中到原点 */
function packComponents(groups) {
  if (!groups.length) return
  const boxes = groups.map((g) => {
    let minX = Infinity
    let minY = Infinity
    let maxX = -Infinity
    let maxY = -Infinity
    g.forEach((p) => {
      minX = Math.min(minX, p.x - p.r)
      minY = Math.min(minY, p.y - p.r)
      maxX = Math.max(maxX, p.x + p.r)
      maxY = Math.max(maxY, p.y + p.r)
    })
    return { group: g, minX, minY, maxX, maxY, w: maxX - minX, h: maxY - minY }
  })
  boxes.sort((a, b) => b.w * b.h - a.w * a.h)

  const totalArea = boxes.reduce((s, b) => s + b.w * b.h, 0)
  const rowWidth = Math.max(760, Math.sqrt(Math.max(1, totalArea)) * 2.4)
  const gap = 120
  let cursorX = 0
  let cursorY = 0
  let rowHeight = 0
  boxes.forEach((b) => {
    const w = Math.max(2 * b.group[0].r, b.w)
    if (cursorX > 0 && cursorX + w > rowWidth) {
      cursorX = 0
      cursorY += rowHeight + gap
      rowHeight = 0
    }
    const dx = cursorX - b.minX
    const dy = cursorY - b.minY
    b.group.forEach((p) => {
      p.packedX = p.x + dx
      p.packedY = p.y + dy
    })
    cursorX += w + gap
    rowHeight = Math.max(rowHeight, b.h)
  })

  // 整体居中，避免坐标绝对值过大
  let cx = 0
  let cy = 0
  let count = 0
  groups.forEach((g) => g.forEach((p) => { cx += p.packedX; cy += p.packedY; count++ }))
  cx = count ? cx / count : 0
  cy = count ? cy / count : 0
  groups.forEach((g) => g.forEach((p) => {
    p.x = p.packedX - cx
    p.y = p.packedY - cy
  }))
}

/** 力导向细化：网格分桶斥力、按度数归一化的边弹簧、位置更新限幅与阻尼 */
function refine(nodes, edges, byName) {
  const positions = nodes
  const validEdges = edges.filter((e) => byName.has(e.source) && byName.has(e.target) && e.source !== e.target)
  const iterations = positions.length > 120 ? 70 : positions.length > 60 ? 95 : 120
  const reach = 300
  const cell = reach

  for (let iter = 0; iter < iterations; iter++) {
    const alpha = 1 - iter / iterations

    // 网格分桶，只与邻近 9 格内节点计算斥力
    const buckets = new Map()
    positions.forEach((n) => {
      const key = `${Math.floor(n.x / cell)}:${Math.floor(n.y / cell)}`
      let list = buckets.get(key)
      if (!list) buckets.set(key, (list = []))
      list.push(n)
    })
    positions.forEach((n) => {
      const bx = Math.floor(n.x / cell)
      const by = Math.floor(n.y / cell)
      for (let ox = -1; ox <= 1; ox++) {
        for (let oy = -1; oy <= 1; oy++) {
          const list = buckets.get(`${bx + ox}:${by + oy}`)
          if (!list) continue
          list.forEach((m) => {
            if (m === n) return
            let dx = n.x - m.x
            let dy = n.y - m.y
            let d2 = dx * dx + dy * dy
            if (d2 < 1) {
              dx = (m.name.length % 7) - 3.5 || 1
              dy = (m.name.length % 5) - 2 || 1
              d2 = dx * dx + dy * dy
            }
            const d = Math.sqrt(d2)
            if (d > reach) return
            const f = (12000 * alpha) / Math.max(400, d2)
            n.vx += (dx / d) * f
            n.vy += (dy / d) * f
          })
        }
      }
    })

    // 边弹簧：理想长度 140，度数越高的节点越"重"，位移越小
    validEdges.forEach((e) => {
      const a = byName.get(e.source)
      const b = byName.get(e.target)
      const dx = b.x - a.x
      const dy = b.y - a.y
      const d = Math.max(1, Math.sqrt(dx * dx + dy * dy))
      const f = ((d - 140) * 0.003 * alpha) / Math.sqrt(Math.max(1, Math.min(a.linkCount, b.linkCount)))
      a.vx += (dx / d) * f
      a.vy += (dy / d) * f
      b.vx -= (dx / d) * f
      b.vy -= (dy / d) * f
    })

    // 限幅 + 阻尼；不做全局向心力，保持分量自身形状
    positions.forEach((n) => {
      n.x += Math.max(-20, Math.min(20, n.vx))
      n.y += Math.max(-20, Math.min(20, n.vy))
      n.vx *= 0.6
      n.vy *= 0.6
    })
  }

  // 碰撞消解：3 轮半径 + 16 的最小间距
  for (let round = 0; round < 3; round++) {
    for (let i = 0; i < positions.length; i++) {
      for (let j = i + 1; j < positions.length; j++) {
        const a = positions[i]
        const b = positions[j]
        const min = a.r + b.r + 16
        let dx = b.x - a.x
        let dy = b.y - a.y
        if (dx === 0 && dy === 0) {
          dx = 0.01
          dy = 0.01
        }
        const d = Math.sqrt(dx * dx + dy * dy)
        if (d >= min) continue
        const push = (min - d) / 2
        const ux = dx / d
        const uy = dy / d
        a.x -= ux * push
        a.y -= uy * push
        b.x += ux * push
        b.y += uy * push
      }
    }
  }
}

/** 整体等比缩放并平移到画布内，保留标签空间 */
function fitToCanvas(nodes, width, height, padding = 56) {
  let minX = Infinity
  let minY = Infinity
  let maxX = -Infinity
  let maxY = -Infinity
  nodes.forEach((n) => {
    const labelSpace = 26
    minX = Math.min(minX, n.x - n.r)
    minY = Math.min(minY, n.y - n.r)
    maxX = Math.max(maxX, n.x + n.r)
    maxY = Math.max(maxY, n.y + n.r + labelSpace)
  })
  const bw = Math.max(1, maxX - minX)
  const bh = Math.max(1, maxY - minY)
  const availableW = Math.max(100, width - padding * 2)
  const availableH = Math.max(100, height - padding * 2)
  // 只缩小不放大：小图保持正常气泡大小，大图压缩进画布
  const scale = Math.max(0.25, Math.min(1, Math.min(availableW / bw, availableH / bh)))
  const offsetX = (width - bw * scale) / 2 - minX * scale
  const offsetY = (height - bh * scale) / 2 - minY * scale
  nodes.forEach((n) => {
    n.x = n.x * scale + offsetX
    n.y = n.y * scale + offsetY
    n.r = Math.max(5, n.r * Math.max(0.6, Math.min(1.5, scale)))
  })
}

/**
 * 标签贪心避让：按优先级（选中 > 悬停 > 度数 > 被引用块数）尝试放置标签，
 * 前若干高优先级标签视为必需，始终显示；其余与已放置标签或节点圆相交时隐藏。
 *
 * @returns {Set<string>} 需要显示标签的节点名
 */
export function visibleLabels(nodes, options = {}) {
  const shown = new Set()
  if (!nodes || !nodes.length) return shown
  const { selected = null, hovered = null, maxRequired = 12, width = 1000, height = 620 } = options

  const score = (n) => {
    if (selected && n.name === selected) return Number.MAX_SAFE_INTEGER
    if (hovered && n.name === hovered) return Number.MAX_SAFE_INTEGER - 1
    return (n.linkCount || 0) * 1000 + (n.mentions || 0)
  }

  const candidates = nodes.map((n) => {
    const text = labelText(n.name)
    const w = measureText(text) + 10
    const h = 17
    return {
      node: n,
      name: n.name,
      score: score(n),
      rect: { x: n.x - w / 2, y: n.y + n.r + 6, w, h },
    }
  }).sort((a, b) => b.score - a.score)

  const circles = nodes.map((n) => ({ x: n.x, y: n.y, r: n.r }))
  const accepted = []
  let requiredLeft = maxRequired

  candidates.forEach((cand) => {
    const rect = cand.rect
    const isRequired = requiredLeft > 0
    if (isRequired) {
      requiredLeft -= 1
      accepted.push(rect)
      shown.add(cand.name)
      return
    }
    const outOfCanvas = rect.x < 2 || rect.y < 2 ||
      rect.x + rect.w > width - 2 || rect.y + rect.h > height - 2
    if (outOfCanvas) return
    if (accepted.some((r) => rectsOverlap(rect, r, 3))) return
    if (circles.some((c) => c !== cand.node && rectCircleOverlap(rect, c))) return
    accepted.push(rect)
    shown.add(cand.name)
  })
  return shown
}

function measureText(text) {
  let w = 0
  for (const ch of text) {
    w += ch.charCodeAt(0) < 0x2e80 ? 6.8 : 12
  }
  return w
}

function rectsOverlap(a, b, pad = 0) {
  return a.x - pad < b.x + b.w && a.x + a.w + pad > b.x &&
    a.y - pad < b.y + b.h && a.y + a.h + pad > b.y
}

function rectCircleOverlap(rect, circle) {
  const cx = Math.max(rect.x, Math.min(circle.x, rect.x + rect.w))
  const cy = Math.max(rect.y, Math.min(circle.y, rect.y + rect.h))
  const dx = circle.x - cx
  const dy = circle.y - cy
  return dx * dx + dy * dy < circle.r * circle.r
}
