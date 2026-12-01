import { useState } from 'react'
import type { Score, SortedSetSnapshot } from '../types'
import type { SortedSetState } from '../useSortedSet'

const COLUMN = 76
const ROW = 26
const BOX_WIDTH = 30
const BOX_HEIGHT = 18
const PAD_X = 16
const PAD_TOP = 14
/** 맨 아래 멤버 이름과 점수 자리 */
const LABEL_HEIGHT = 38

interface Step {
  from: number
  level: number
  span: number
}

/**
 * 고른 Sorted Set 내부 구조 - listpack 띠 또는 스킵 리스트 그림
 * 스킵 리스트 0번 칸 = 머리 노드
 * 노드 hover 시 순위 계산 경로 강조
 */
export function SortedSetView({ state, name, onClose }: { state: SortedSetState | null; name: string; onClose: () => void }) {
  const [hovered, setHovered] = useState<number | null>(null)
  const snapshot = state?.snapshot

  return (
    <section className="zset">
      <header className="zset-head">
        <h3># {name}</h3>
        <span className="dim">{snapshot ? summary(snapshot) : ''}</span>
        <button type="button" onClick={onClose}>
          close
        </button>
      </header>

      {snapshot?.status === 'missing' && <p className="nil">(nil)</p>}
      {snapshot?.status === 'wrongType' && <p className="nil err">-WRONGTYPE</p>}
      {state && state.snapshot.encoding === 'listpack' && (
        <ListpackStrip snapshot={state.snapshot} changed={state.changed} />
      )}
      {state && state.snapshot.encoding === 'skiplist' && (
        <>
          <PathCaption snapshot={state.snapshot} target={hovered} />
          <div className="zset-canvas">
            <Diagram snapshot={state.snapshot} changed={state.changed} hovered={hovered} onHover={setHovered} />
          </div>
        </>
      )}
    </section>
  )
}

/** zset-max-listpack-entries, zset-max-listpack-value 기본값 */
const MAX_LISTPACK_ENTRIES = 128
const MAX_LISTPACK_VALUE = 64

function summary(snapshot: SortedSetSnapshot): string {
  if (snapshot.status !== 'ok') {
    return ''
  }
  const shown = snapshot.nodes.length
  const truncated = shown < snapshot.length ? '  showing ' + shown : ''
  if (snapshot.encoding === 'listpack') {
    return 'encoding listpack  zcard ' + snapshot.length + '/' + MAX_LISTPACK_ENTRIES + '  ' + snapshot.bytes + 'B' + truncated
  }
  return 'encoding skiplist  zcard ' + snapshot.length + '  level ' + snapshot.level + truncated
}

/** 한도 초과 시 skiplist 전환 - 되돌림 없음 */
function ListpackStrip({ snapshot, changed }: { snapshot: SortedSetSnapshot; changed: Set<string> }) {
  const shown = snapshot.nodes.length
  return (
    <>
      <p className="caption dim">
        zset-max-listpack-entries {MAX_LISTPACK_ENTRIES}  zset-max-listpack-value {MAX_LISTPACK_VALUE}
      </p>
      <div className="zset-canvas">
        <div className="listpack-strip">
          <span className="lp-cell lp-header">tot-bytes 4B</span>
          <span className="lp-cell lp-header">num-elements 2B</span>
          {snapshot.nodes.map((node) => (
            <span
              key={node.member + '@' + String(node.score)}
              className={changed.has(node.member) ? 'lp-pair fresh' : 'lp-pair'}
            >
              <span className="lp-cell lp-member" title={node.member}>
                {shorten(node.member)}
              </span>
              <span className="lp-cell lp-score">{formatScore(node.score)}</span>
            </span>
          ))}
          {shown < snapshot.length && <span className="lp-cell lp-more">…</span>}
          <span className="lp-cell lp-end">0xFF</span>
        </div>
      </div>
    </>
  )
}
function PathCaption({ snapshot, target }: { snapshot: SortedSetSnapshot; target: number | null }) {
  if (target === null) {
    return <p className="caption dim">ZRANK</p>
  }
  const steps = pathTo(snapshot, target)
  return (
    <p className="caption">
      ZRANK {snapshot.key} <b>{snapshot.nodes[target - 1].member}</b> = {steps.map((step) => step.span).join('+')} − 1 ={' '}
      <b>{target - 1}</b>
      <span className="dim">
        {'  '}hops {steps.length} / {target}
      </span>
    </p>
  )
}

function Diagram({
  snapshot,
  changed,
  hovered,
  onHover,
}: {
  snapshot: SortedSetSnapshot
  changed: Set<string>
  hovered: number | null
  onHover: (column: number | null) => void
}) {
  const { level, header, nodes } = snapshot
  const shown = nodes.length
  const truncated = shown < snapshot.length
  // 잘린 경우 너머 화살표용 "…" 칸 추가, 맨 끝 칸은 nil
  const moreColumn = shown + 1
  const nilColumn = shown + (truncated ? 2 : 1)

  const path = hovered === null ? [] : pathTo(snapshot, hovered)
  const walked = new Set(path.map((step) => step.from + ':' + step.level))

  const x = (column: number) => PAD_X + column * COLUMN
  const y = (floor: number) => PAD_TOP + (level - 1 - floor) * ROW
  const width = x(nilColumn) + 40
  const height = PAD_TOP + level * ROW + LABEL_HEIGHT

  // 도착 칸이 화면 밖이면 "…" 칸으로
  const arrows = (column: number, spans: number[]) =>
    spans.map((span, floor) => {
      const target = span === -1 ? nilColumn : Math.min(column + span, truncated ? moreColumn : shown)
      const lineY = y(floor) + BOX_HEIGHT / 2
      const x1 = x(column) + BOX_WIDTH
      const x2 = x(target) - 3
      const onPath = walked.has(column + ':' + floor)
      return (
        <g key={'a' + column + ':' + floor} className={span === -1 ? 'arrow nil' : onPath ? 'arrow walked' : 'arrow'}>
          <line x1={x1} y1={lineY} x2={x2} y2={lineY} markerEnd="url(#head)" />
          {span !== -1 && (
            <text x={(x1 + x2) / 2} y={lineY - 4} className="span">
              {span}
            </text>
          )}
        </g>
      )
    })

  const tower = (column: number, floors: number, label: string) =>
    Array.from({ length: floors }, (_, floor) => (
      <g key={'b' + column + ':' + floor}>
        <rect
          x={x(column)}
          y={y(floor)}
          width={BOX_WIDTH}
          height={BOX_HEIGHT}
          rx={3}
          className={walked.has(column + ':' + floor) || column === hovered ? 'box walked' : 'box'}
        />
        {floor === 0 && (
          <text x={x(column) + BOX_WIDTH / 2} y={y(floor) + 13} className="box-label">
            {label}
          </text>
        )}
      </g>
    ))

  return (
    <svg width={width} height={height} className="skiplist-svg" onMouseLeave={() => onHover(null)}>
      <defs>
        <marker id="head" viewBox="0 0 6 6" refX="6" refY="3" markerWidth="6" markerHeight="6" orient="auto">
          <path d="M0,0 L6,3 L0,6 z" className="arrow-head" />
        </marker>
      </defs>

      {Array.from({ length: level }, (_, floor) => (
        <text key={'f' + floor} x={2} y={y(floor) + 13} className="floor">
          {floor + 1}
        </text>
      ))}

      {tower(0, level, 'H')}
      {arrows(0, header)}

      {nodes.map((node, index) => {
        const column = index + 1
        return (
          // 점수 변경 시 key 변경으로 재마운트 - 강조 애니메이션 재생
          <g
            key={node.member + '@' + String(node.score)}
            className={changed.has(node.member) ? 'node fresh' : 'node'}
            onMouseEnter={() => onHover(column)}
          >
            <rect x={x(column) - 8} y={0} width={COLUMN - 4} height={height} className="hit" />
            {tower(column, node.spans.length, String(column))}
            {arrows(column, node.spans)}
            <text x={x(column) + BOX_WIDTH / 2} y={height - 22} className="member">
              <title>{node.member}</title>
              {shorten(node.member)}
            </text>
            <text x={x(column) + BOX_WIDTH / 2} y={height - 8} className="score">
              {formatScore(node.score)}
            </text>
          </g>
        )
      })}

      {truncated && (
        <text x={x(moreColumn) + BOX_WIDTH / 2} y={y(0) + 13} className="more">
          …
        </text>
      )}
      {Array.from({ length: level }, (_, floor) => (
        <text key={'n' + floor} x={x(nilColumn)} y={y(floor) + 13} className="nil-label">
          NULL
        </text>
      ))}
    </svg>
  )
}

/** 서버 SkipList.rank와 같은 경로 - 지나온 span 합 = 순위 */
function pathTo(snapshot: SortedSetSnapshot, target: number): Step[] {
  const spanAt = (column: number, floor: number) =>
    column === 0 ? snapshot.header[floor] : (snapshot.nodes[column - 1].spans[floor] ?? -1)

  const steps: Step[] = []
  let at = 0
  for (let floor = snapshot.level - 1; floor >= 0 && at !== target; floor--) {
    for (let span = spanAt(at, floor); span !== -1 && at + span <= target; span = spanAt(at, floor)) {
      steps.push({ from: at, level: floor, span })
      at += span
    }
  }
  return steps
}

function formatScore(score: Score): string {
  return typeof score === 'number' ? String(score) : score
}

function shorten(text: string): string {
  return text.length <= 8 ? text : text.slice(0, 7) + '…'
}
