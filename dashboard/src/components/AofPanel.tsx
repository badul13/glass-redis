import { useEffect, useRef } from 'react'
import type { Dashboard } from '../useEventStream'
import { bytes, duration, millis } from '../format'
import type { AofEvent, AofSnapshot } from '../types'
import { Fields } from './Fields'

/**
 * AOF 상태·manifest 파일·쓴 명령 꼬리
 * - 파일 막대 너비: 크기 비례, 현재 incr 의 빗금: fsync 전 바이트
 */
export function AofPanel({ aof, aofEvents, rewriteStarted, rewriteFinished }: Pick<Dashboard, 'aof' | 'aofEvents' | 'rewriteStarted' | 'rewriteFinished'>) {
  if (aof === null) {
    return <p className="nil">(nil)</p>
  }
  if (!aof.enabled) {
    return (
      <Fields
        title="Persistence"
        fields={[
          ['aof_enabled', '0'],
          ['appendonly', 'no  (--appendonly yes)', 'dim'],
        ]}
      />
    )
  }

  return (
    <div className="columns">
      <div>
        <Fields
          title="Persistence"
          fields={[
            ['aof_enabled', '1'],
            ['appendfsync', aof.fsync],
            ['aof_current_size', bytes(aof.currentSize)],
            ['aof_base_size', bytes(aof.baseSize)],
            ['unsynced', bytes(aof.unsyncedBytes), aof.unsyncedBytes > 0 ? 'warn' : undefined],
            ['last_fsync', aof.lastFsyncAgo < 0 ? '—' : millis(aof.lastFsyncAgo) + ' ago'],
            ['aof_rewrite_in_progress', aof.rewriting ? '1' : '0', aof.rewriting ? 'warn' : undefined],
            ['aof_rewrites', aof.rewrites.toLocaleString()],
            rewriteFinished && [
              'last_rewrite',
              bytes(rewriteFinished.sizeBefore) + ' → ' + bytes(rewriteFinished.sizeAfter) + '  ' + duration(rewriteFinished.nanos),
            ],
            rewriteStarted && aof.rewriting && [
              'rewrite_stall',
              duration(rewriteStarted.serializeNanos) + '  keys ' + rewriteStarted.keys.toLocaleString(),
              'warn',
            ],
          ]}
        />
        <Fields
          title="Config"
          fields={[
            ['auto-aof-rewrite-percentage', String(aof.rewritePercentage)],
            ['auto-aof-rewrite-min-size', bytes(aof.rewriteMinSize)],
          ]}
        />
        <Fields title="Loading" fields={load(aof)} />
      </div>

      <div>
        <h3># appendonly.aof.manifest</h3>
        <Manifest aof={aof} />
        <RewriteGauge aof={aof} />
        <h3># written</h3>
        <AofTail events={aofEvents} />
      </div>
    </div>
  )
}

function Manifest({ aof }: { aof: AofSnapshot }) {
  const total = Math.max(1, aof.files.reduce((sum, file) => sum + Math.max(0, file.bytes), 0))
  const current = aof.files.filter((file) => file.type === 'i').at(-1)?.name
  return (
    <div className="manifest">
      {aof.files.map((file) => {
        const share = Math.max(0, file.bytes) / total
        const unsynced = file.name === current && file.bytes > 0 ? Math.min(1, aof.unsyncedBytes / file.bytes) : 0
        return (
          <div key={file.name} className={'aof-file type-' + file.type} style={{ flexGrow: 0.2 + share * 4 }}>
            <div className="bar">
              <i style={{ width: unsynced * 100 + '%' }} />
            </div>
            <div className="name">
              {file.name} <span className="dim">type {file.type}</span>
            </div>
            <div className="dim">{file.bytes < 0 ? '?' : bytes(file.bytes)}</div>
          </div>
        )
      })}
    </div>
  )
}

/** 자동 재작성 조건 - 전체 > min-size 이고 base 대비 percentage% 이상 */
function RewriteGauge({ aof }: { aof: AofSnapshot }) {
  if (aof.rewritePercentage <= 0) {
    return null
  }
  const base = Math.max(1, aof.baseSize)
  const target = Math.max(aof.rewriteMinSize + 1, Math.ceil((base * (100 + aof.rewritePercentage)) / 100))
  const progress = Math.min(1, aof.currentSize / target)
  return (
    <div className="gauge">
      <span className="track">
        <i style={{ width: progress * 100 + '%' }} />
      </span>
      <span className="dim">
        {bytes(aof.currentSize)} / {bytes(target)} → BGREWRITEAOF
      </span>
    </div>
  )
}

/** 쓴 명령 꼬리 - 새 줄 따라 자동 스크롤 */
function AofTail({ events }: { events: AofEvent[] }) {
  const listRef = useRef<HTMLDivElement>(null)
  useEffect(() => {
    const list = listRef.current
    if (list) {
      list.scrollTop = list.scrollHeight
    }
  }, [events])

  return (
    <div className="aof-tail" ref={listRef}>
      {events.length === 0 && <p className="nil">(empty)</p>}
      {events.map((event) => (
        <TailEntry key={event.seq} event={event} />
      ))}
    </div>
  )
}

function TailEntry({ event }: { event: AofEvent }) {
  switch (event.type) {
    case 'aofWritten':
      return (
        <div className="aof-write">
          {event.commands.map((command, index) => (
            <div key={index} className={'aof-line ' + lineKind(command)}>
              {command}
            </div>
          ))}
          {event.omitted > 0 && <div className="aof-line dim">… +{event.omitted}</div>}
          <div className="aof-mark">
            write {bytes(event.bytes)} → {event.file} ({bytes(event.fileBytes)})
          </div>
        </div>
      )
    case 'aofFsynced':
      return (
        <div className="aof-mark fsync">
          fsync {event.file} @{bytes(event.bytes)} {duration(event.nanos)}
        </div>
      )
    case 'aofRewriteStarted':
      return (
        <div className="aof-mark rewrite">
          BGREWRITEAOF {event.trigger} · keys {event.keys.toLocaleString()} · next incr {event.newIncr}
        </div>
      )
    case 'aofRewriteFinished':
      return (
        <div className="aof-mark rewrite">
          BGREWRITEAOF done · {bytes(event.sizeBefore)} → {bytes(event.sizeAfter)} · base {event.base}
          {event.removed.length > 0 && ' · removed ' + event.removed.join(', ')}
        </div>
      )
    case 'aofRewriteFailed':
      return <div className="aof-mark err">BGREWRITEAOF failed · {event.reason}</div>
  }
}

/** SELECT·MULTI·EXEC 흐리게, DEL 은 만료 전파일 수 있어 따로 */
function lineKind(command: string): string {
  const name = command.split(' ', 1)[0].toUpperCase()
  if (name === 'SELECT' || name === 'MULTI' || name === 'EXEC') return 'dim'
  if (name === 'DEL') return 'del'
  return ''
}

function load(aof: AofSnapshot): [string, string][] {
  const fields: [string, string][] = [['loading', aof.loadStatus.toLowerCase()]]
  if (aof.loadStatus === 'OK' || aof.loadStatus === 'TRUNCATED') {
    // RDB 형식 base - 키는 바로 넣음, 명령 재실행은 incr 부분만
    if (aof.loadedKeys > 0) fields.push(['loaded_keys', aof.loadedKeys.toLocaleString()])
    fields.push(['loaded_commands', aof.loadedCommands.toLocaleString()])
    fields.push(['loading_time', millis(aof.loadMillis)])
  }
  if (aof.truncatedFile) fields.push(['truncated', aof.truncatedFile])
  return fields
}
