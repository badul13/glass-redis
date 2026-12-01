import { useEffect, useMemo, useRef, useState } from 'react'
import type { RdbSave } from '../useEventStream'
import { bytes, clockTime, duration, millis } from '../format'
import { LANE_GLOSS } from '../glossary'
import type { ActivityEvent, ReplicationEntry } from '../types'

export type Tab = 'keys' | 'log' | 'expire' | 'aof' | 'rdb' | 'repl'

const LANES = ['client', 'cmd', 'expire', 'aof', 'rdb', 'repl'] as const
type Lane = (typeof LANES)[number]

/** 레인 이름 클릭 시 여는 탭 */
const LANE_TAB: Record<Lane, Tab> = {
  client: 'log',
  cmd: 'log',
  expire: 'expire',
  aof: 'aof',
  rdb: 'rdb',
  repl: 'repl',
}


const LABEL_WIDTH = 168
const AXIS_HEIGHT = 18
const LANE_HEIGHT = 24
/** 점 이벤트 묶음 폭 - 같은 칸의 이벤트는 막대 하나 */
const BUCKET = 2
/** hover 판정 반경 */
const PICK = 5

interface Mark {
  lane: Lane
  t0: number
  /** 구간이면 끝 시각, 점이면 없음 */
  t1?: number
  kind: string
  text: string
}

/**
 * 가로 시간축 위 레인별 이벤트
 * - 점 이벤트: 2px 칸 단위 묶음, cmd 레인은 칸 안 개수에 따라 높이
 * - 구간: rdb 직렬화(명령 정지)·쓰기, AOF 재작성
 * - 커서 위치의 가장 가까운 이벤트를 아래 판독 줄에 표시
 */
export function Trace({
  events,
  rdbSaves,
  replication,
  windowMs,
  paused,
  onLane,
}: {
  events: ActivityEvent[]
  rdbSaves: RdbSave[]
  replication: ReplicationEntry[]
  windowMs: number
  paused: boolean
  onLane: (tab: Tab) => void
}) {
  const boxRef = useRef<HTMLDivElement>(null)
  const [width, setWidth] = useState(800)
  const [now, setNow] = useState(() => Date.now())
  const [cursor, setCursor] = useState<{ x: number; y: number } | null>(null)

  useEffect(() => {
    const box = boxRef.current
    if (!box) return
    const observer = new ResizeObserver(([entry]) => setWidth(Math.max(200, Math.floor(entry.contentRect.width))))
    observer.observe(box)
    return () => observer.disconnect()
  }, [])

  // 멈춤 - 시각 고정, 이벤트는 계속 쌓임
  useEffect(() => {
    if (paused) return
    const timer = setInterval(() => setNow(Date.now()), 100)
    return () => clearInterval(timer)
  }, [paused])

  const marks = useMemo(() => collect(events, rdbSaves, replication, now), [events, rdbSaves, replication, now])

  const plot = width - LABEL_WIDTH
  const start = now - windowMs
  const x = (t: number) => LABEL_WIDTH + ((t - start) / windowMs) * plot
  const laneY = (lane: Lane) => AXIS_HEIGHT + LANES.indexOf(lane) * LANE_HEIGHT
  const height = AXIS_HEIGHT + LANES.length * LANE_HEIGHT

  const visible = marks.filter((mark) => (mark.t1 ?? mark.t0) >= start && mark.t0 <= now)
  const picked = cursor === null ? null : pick(visible, cursor, x, laneY)

  return (
    <div className="trace">
      <div className="trace-plot" ref={boxRef}>
        <svg
          width={width}
          height={height}
          onMouseMove={(event) => {
            const rect = event.currentTarget.getBoundingClientRect()
            setCursor({ x: event.clientX - rect.left, y: event.clientY - rect.top })
          }}
          onMouseLeave={() => setCursor(null)}
        >
          <Axis start={start} now={now} windowMs={windowMs} x={x} height={height} />
          {LANES.map((lane) => (
            <g key={lane}>
              <line className="lane-rule" x1={0} x2={width} y1={laneY(lane) + LANE_HEIGHT} y2={laneY(lane) + LANE_HEIGHT} />
              <text
                className="lane-name"
                x={8}
                y={laneY(lane) + LANE_HEIGHT / 2 + 4}
                onClick={() => onLane(LANE_TAB[lane])}
              >
                {lane}
                <tspan className="lane-gloss" dx={8}>{LANE_GLOSS[lane]}</tspan>
              </text>
              <LaneMarks
                marks={visible.filter((mark) => mark.lane === lane)}
                x={x}
                top={laneY(lane)}
                lane={lane}
              />
            </g>
          ))}
          {cursor !== null && cursor.x > LABEL_WIDTH && (
            <line className="cursor" x1={cursor.x} x2={cursor.x} y1={AXIS_HEIGHT} y2={height} />
          )}
          {picked && <Highlight mark={picked} x={x} top={laneY(picked.lane)} />}
        </svg>
      </div>
      <div className="readout">
        {picked ? (
          <>
            <span className="readout-time">{clockTime(picked.t0)}</span>
            <span className="readout-lane">{picked.lane}</span>
            <span>{picked.text}</span>
          </>
        ) : cursor !== null && cursor.x > LABEL_WIDTH ? (
          <span className="readout-time">
            {clockTime(start + ((cursor.x - LABEL_WIDTH) / plot) * windowMs)}
          </span>
        ) : (
          <>
            <span className="readout-time">{clockTime(now)}</span>
            {visible.length === 0 && <span className="dim">명령 없음 — 오른쪽이 현재, {windowMs / 1000}초 구간</span>}
          </>
        )}
      </div>
    </div>
  )
}

function Axis({
  start,
  now,
  windowMs,
  x,
  height,
}: {
  start: number
  now: number
  windowMs: number
  x: (t: number) => number
  height: number
}) {
  const step = windowMs <= 10_000 ? 1_000 : windowMs <= 30_000 ? 5_000 : 10_000
  const ticks: number[] = []
  for (let t = Math.ceil(start / step) * step; t <= now; t += step) {
    ticks.push(t)
  }
  return (
    <g>
      {ticks.map((t) => (
        <g key={t}>
          <line className="tick" x1={x(t)} x2={x(t)} y1={AXIS_HEIGHT - 4} y2={height} />
          <text className="tick-label" x={x(t) + 3} y={11}>
            {secondLabel(t)}
          </text>
        </g>
      ))}
    </g>
  )
}

/** 분 경계는 HH:MM:SS, 나머지는 :SS */
function secondLabel(t: number): string {
  const time = new Date(t)
  const two = (value: number) => String(value).padStart(2, '0')
  return time.getSeconds() === 0
    ? two(time.getHours()) + ':' + two(time.getMinutes()) + ':00'
    : ':' + two(time.getSeconds())
}

function LaneMarks({ marks, x, top, lane }: { marks: Mark[]; x: (t: number) => number; top: number; lane: Lane }) {
  const spans = marks.filter((mark) => mark.t1 !== undefined)
  const points = marks.filter((mark) => mark.t1 === undefined)

  // 칸별 묶음 - 우선순위 높은 종류가 칸의 색
  const buckets = new Map<number, { count: number; kind: string }>()
  for (const mark of points) {
    const slot = Math.floor(x(mark.t0) / BUCKET)
    const bucket = buckets.get(slot)
    if (bucket === undefined) {
      buckets.set(slot, { count: 1, kind: mark.kind })
    } else {
      bucket.count += 1
      if (rank(mark.kind) > rank(bucket.kind)) bucket.kind = mark.kind
    }
  }
  const busiest = Math.max(1, ...[...buckets.values()].map((bucket) => bucket.count))

  return (
    <g className={'lane lane-' + lane}>
      {spans.map((mark, index) => {
        const x0 = x(mark.t0)
        const w = Math.max(2, x(mark.t1!) - x0)
        return (
          <g key={'s' + index}>
            <rect className={'span ' + mark.kind} x={x0} y={top + 5} width={w} height={LANE_HEIGHT - 10} />
            {w > 70 && (
              <text className="span-label" x={x0 + 4} y={top + LANE_HEIGHT / 2 + 4}>
                {spanLabel(mark)}
              </text>
            )}
          </g>
        )
      })}
      {[...buckets.entries()].map(([slot, bucket]) => {
        // cmd - 개수 비례 높이(로그), 나머지 - 종류별 고정 높이
        const full = LANE_HEIGHT - 8
        const h =
          lane === 'cmd'
            ? Math.max(3, Math.round((Math.log2(1 + bucket.count) / Math.log2(1 + busiest)) * full))
            : pointHeight(bucket.kind, full)
        return (
          <rect
            key={slot}
            className={'pt ' + bucket.kind}
            x={slot * BUCKET}
            y={top + 4 + full - h}
            width={BUCKET - 0.5}
            height={h}
          />
        )
      })}
    </g>
  )
}

function Highlight({ mark, x, top }: { mark: Mark; x: (t: number) => number; top: number }) {
  const x0 = x(mark.t0)
  const w = mark.t1 === undefined ? BUCKET : Math.max(2, x(mark.t1) - x0)
  return <rect className="pick" x={x0 - 2} y={top + 1} width={w + 4} height={LANE_HEIGHT - 2} />
}

/** 같은 칸에 겹칠 때 드러낼 종류 - 높을수록 우선 */
function rank(kind: string): number {
  if (kind.includes('err') || kind.includes('dropped')) return 3
  if (kind === 'fsync' || kind === 'active' || kind === 'lazy' || kind === 'in' || kind === 'out') return 2
  if (kind.includes('hit')) return 1
  return 0
}

function pointHeight(kind: string, full: number): number {
  if (kind.startsWith('cycle')) return kind.includes('hit') ? full * 0.6 : 3
  if (kind === 'write') return full * 0.5
  return full
}

function spanLabel(mark: Mark): string {
  const ms = mark.t1! - mark.t0
  if (mark.kind === 'stall') return 'stall ' + millis(Math.round(ms))
  if (mark.kind === 'rewrite') return 'BGREWRITEAOF'
  return millis(Math.round(ms))
}

/** 커서와 같은 레인, 가로 PICK 안에서 가장 가까운 것 - 구간은 안에 있으면 0 */
function pick(marks: Mark[], cursor: { x: number; y: number }, x: (t: number) => number, laneY: (lane: Lane) => number): Mark | null {
  let best: Mark | null = null
  let bestDistance = PICK + 1
  for (const mark of marks) {
    const top = laneY(mark.lane)
    if (cursor.y < top || cursor.y >= top + LANE_HEIGHT) continue
    const x0 = x(mark.t0)
    const x1 = mark.t1 === undefined ? x0 : x(mark.t1)
    const distance = cursor.x < x0 ? x0 - cursor.x : cursor.x > x1 ? cursor.x - x1 : 0
    // 동률이면 나중 것 - 같은 칸에서 최신 이벤트
    if (distance <= bestDistance) {
      best = mark
      bestDistance = distance
    }
  }
  return bestDistance <= PICK ? best : null
}

/** 서버 이벤트·스냅샷 → 레인 표식 */
function collect(events: ActivityEvent[], rdbSaves: RdbSave[], replication: ReplicationEntry[], now: number): Mark[] {
  const marks: Mark[] = []
  let rewriteStart: { at: number; text: string } | null = null

  for (const event of events) {
    switch (event.type) {
      case 'command': {
        const who = event.connection === -1 ? 'master' : '#' + event.connection
        marks.push({
          lane: 'cmd',
          t0: event.at,
          kind: event.reply.startsWith('-') ? 'err' : 'ok',
          text: who + '  ' + event.name + ' ' + event.args + '  ' + event.reply + '  ' + duration(event.nanos),
        })
        break
      }
      case 'clientConnected':
        marks.push({ lane: 'client', t0: event.at, kind: 'in', text: '#' + event.connection + '  connected  ' + event.peer })
        break
      case 'clientDisconnected':
        marks.push({ lane: 'client', t0: event.at, kind: 'out', text: '#' + event.connection + '  closed' })
        break
      case 'keyRemoved':
        // DEL 은 cmd 레인의 명령으로 이미 보임
        if (event.reason !== 'DELETED') {
          const lazy = event.reason === 'LAZY_EXPIRED'
          marks.push({
            lane: 'expire',
            t0: event.at,
            kind: lazy ? 'lazy' : 'active',
            text: (lazy ? 'expireIfNeeded  ' : 'activeExpireCycle  ') + event.key + '  late_by ' + millis(event.lateBy),
          })
        }
        break
      case 'expiryCycle':
        marks.push({
          lane: 'expire',
          t0: event.at,
          kind: 'cycle' + (event.expired > 0 ? ' hit' : '') + (event.kind === 'FAST' ? ' fast' : ''),
          text:
            'activeExpireCycle ' + event.kind + '  sampled ' + event.sampled + '  expired ' + event.expired
            + '  ' + duration(event.nanos) + (event.timeLimitHit ? '  timelimit' : '')
            + '  stale ' + event.stalePercent + '%',
        })
        break
      case 'aofWritten':
        marks.push({
          lane: 'aof',
          t0: event.at,
          kind: 'write',
          text: 'write ' + bytes(event.bytes) + '  ' + event.file + '  ' + event.commands.length + (event.omitted > 0 ? '+' + event.omitted : '') + ' cmds',
        })
        break
      case 'aofFsynced':
        marks.push({ lane: 'aof', t0: event.at, kind: 'fsync', text: 'fsync  ' + event.file + '  ' + bytes(event.bytes) + '  ' + duration(event.nanos) })
        break
      case 'aofRewriteStarted':
        rewriteStart = { at: event.at, text: 'BGREWRITEAOF  ' + (event.trigger === 'BGREWRITEAOF' ? '' : event.trigger + '  ') + 'keys ' + event.keys.toLocaleString() }
        break
      case 'aofRewriteFinished':
        if (rewriteStart) {
          marks.push({
            lane: 'aof',
            t0: rewriteStart.at,
            t1: event.at,
            kind: 'rewrite',
            text: rewriteStart.text + '  ' + bytes(event.sizeBefore) + ' → ' + bytes(event.sizeAfter) + '  ' + duration(event.nanos),
          })
          rewriteStart = null
        }
        break
      case 'aofRewriteFailed':
        marks.push({ lane: 'aof', t0: event.at, kind: 'err', text: 'BGREWRITEAOF failed  ' + event.reason })
        rewriteStart = null
        break
      default:
        break
    }
  }
  if (rewriteStart) {
    marks.push({ lane: 'aof', t0: rewriteStart.at, t1: now, kind: 'rewrite', text: rewriteStart.text + '  in progress' })
  }

  for (const save of rdbSaves) {
    const { started, finished, failed } = save
    // started.at = 직렬화 끝, 그 전 serializeNanos 동안 실행 스레드 정지
    const stallStart = started.at - started.serializeNanos / 1e6
    const name = started.background ? 'BGSAVE' : 'SAVE'
    const summary = name + '  ' + (started.trigger === name ? '' : started.trigger + '  ') + 'keys ' + started.keys.toLocaleString() + '  ' + bytes(started.bytes)
    marks.push({
      lane: 'rdb',
      t0: stallStart,
      t1: started.at,
      kind: 'stall',
      text: summary + '  stall ' + duration(started.serializeNanos),
    })
    const end = finished ? started.at + finished.writeNanos / 1e6 : failed ? failed.at : now
    marks.push({
      lane: 'rdb',
      t0: started.at,
      t1: Math.max(end, started.at),
      // SAVE - 쓰기까지 실행 스레드에서
      kind: failed ? 'err' : started.background ? 'bg' : 'stall',
      text: summary + (failed ? '  failed  ' + failed.reason : finished ? '  write ' + duration(finished.writeNanos) : '  writing'),
    })
  }

  for (const entry of replication) {
    marks.push({
      lane: 'repl',
      t0: entry.at,
      kind: entry.kind === 'dropped' ? 'dropped' : entry.kind,
      text: entry.kind + '  ' + (entry.peer === '-' ? '' : entry.peer + '  ') + entry.detail + '  offset ' + entry.offset.toLocaleString(),
    })
  }

  return marks
}
