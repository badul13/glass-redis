import { useEffect, useRef } from 'react'
import type { Dashboard } from '../useEventStream'
import { bytes, clockTime } from '../format'
import type { ReplicationEntry, ReplicationSnapshot } from '../types'
import { Column, Fields } from './Fields'

const NO_ID = '0'.repeat(40)

/**
 * INFO replication + 오프셋 자 + 최근 복제 흐름
 * - 오프셋 자: 0 ~ 현재 오프셋, 밝은 구간 = 백로그, 점 = 레플리카 ACK
 * - 백로그 밖으로 밀린 레플리카는 끊기면 전체 동기화
 */
export function ReplicationPanel({ replication: r }: Pick<Dashboard, 'replication'>) {
  if (r === null) {
    return <p className="nil">(nil)</p>
  }
  const m = r.master
  return (
    <div className="columns">
      <div>
        <Fields
          title="Replication"
          fields={[
            ['role', r.role],
            m && ['master_host', m.host],
            m && ['master_port', String(m.port)],
            m && ['master_link_status', m.state === 'connected' ? 'up' : 'down', m.state === 'connected' ? undefined : 'err'],
            m && m.state !== 'connected' && ['master_sync_state', m.state, 'dim'],
            m && m.state === 'connected' && ['master_last_io_seconds_ago', String(m.lastIoAgo)],
            m && m.state !== 'connected' && ['master_link_down_since_seconds', String(m.downSeconds), 'warn'],
            m && ['slave_repl_offset', m.reploff.toLocaleString()],
            m?.cachedReplid ? ['cached_master', m.cachedReplid.slice(0, 8) + '…:' + m.cachedReploff.toLocaleString(), 'dim'] : null,
            ['connected_slaves', String(r.replicas.length)],
            ['master_replid', <code key="id" title={r.replid}>{r.replid.slice(0, 16)}…</code>],
            ['master_replid2', <code key="id2" title={r.replid2}>{r.replid2.slice(0, 16)}…</code>, r.replid2 === NO_ID ? 'dim' : undefined],
            ['master_repl_offset', r.offset.toLocaleString()],
            ['second_repl_offset', r.replid2 === NO_ID ? '-1' : r.secondReplidOffset.toLocaleString(), r.replid2 === NO_ID ? 'dim' : undefined],
            ['repl_backlog_active', r.backlog ? '1' : '0'],
            ['repl_backlog_size', bytes(r.backlogSize)],
            r.backlog && ['repl_backlog_first_byte_offset', r.backlogFirstByte.toLocaleString()],
            r.backlog && ['repl_backlog_histlen', bytes(r.backlogHistlen)],
          ]}
        />
        <Fields
          title="Stats"
          fields={[
            ['sync_full', String(r.syncFull)],
            ['sync_partial_ok', String(r.syncPartialOk)],
            ['sync_partial_err', String(r.syncPartialErr)],
            ['repl_buffer_blocks', String(r.backlogBlocks), 'dim'],
            ['mem_total_replication_buffers', bytes(r.bufferMemory)],
            r.socketTransfer && ['rdb_diskless_transfer', '1', 'warn'],
          ]}
        />
      </div>

      <div>
        <h3># offset</h3>
        <OffsetRuler r={r} />
        <h3># slaves</h3>
        {r.replicas.length === 0 ? (
          <p className="nil">(empty)</p>
        ) : (
          <table className="grid-table">
            <thead>
              <tr>
                <th />
                <th>name</th>
                <th>state</th>
                <Column name="offset" num />
                <Column name="lag" num />
                <Column name="behind" num />
                <Column name="obuf" num />
              </tr>
            </thead>
            <tbody>
              {r.replicas.map((replica, index) => {
                const online = replica.state === 'online'
                return (
                  <tr key={replica.id}>
                    <td className="dim">slave{index}</td>
                    <td>{replica.name}</td>
                    <td className={online ? undefined : 'warn-text'}>
                      {replica.state}
                      {replica.waitingAck && <span className="dim"> wait_ack</span>}
                    </td>
                    <td className="num">{replica.ackOffset.toLocaleString()}</td>
                    <td className="num">{online ? replica.ackAgo : '-'}</td>
                    <td className="num">{online ? bytes(Math.max(0, r.offset - replica.ackOffset)) : '-'}</td>
                    <td className="num dim">{bytes(replica.outputBytes)}</td>
                  </tr>
                )
              })}
            </tbody>
          </table>
        )}
        <h3># events</h3>
        <Timeline entries={r.recent} />
      </div>
    </div>
  )
}

function OffsetRuler({ r }: { r: ReplicationSnapshot }) {
  if (!r.backlog) {
    return <p className="nil">repl_backlog_active:0</p>
  }
  const end = Math.max(1, r.offset)
  const pos = (offset: number) => Math.min(100, Math.max(0, (offset / end) * 100))
  const windowStart = r.backlogFirstByte - 1
  return (
    <div className="ruler">
      <div className="track">
        <i className="window" style={{ left: pos(windowStart) + '%', width: pos(r.offset) - pos(windowStart) + '%' }} />
        {r.replicas.map((replica) => (
          <span
            key={replica.id}
            className={'dot' + (replica.ackOffset < windowStart ? ' outside' : '')}
            style={{ left: pos(replica.ackOffset) + '%' }}
            title={replica.name + '  ' + replica.ackOffset.toLocaleString()}
          />
        ))}
      </div>
      <div className="scale dim">
        <span>0</span>
        <span>
          backlog {windowStart.toLocaleString()} – {r.offset.toLocaleString()}
        </span>
        <span>{r.offset.toLocaleString()}</span>
      </div>
    </div>
  )
}

/** 최근 복제 흐름 - 새 기록이 생길 때만 맨 아래로 */
function Timeline({ entries }: { entries: ReplicationEntry[] }) {
  const listRef = useRef<HTMLDivElement>(null)
  const last = entries.at(-1)?.at ?? 0
  useEffect(() => {
    const list = listRef.current
    if (list) {
      list.scrollTop = list.scrollHeight
    }
  }, [entries.length, last])

  if (entries.length === 0) {
    return <p className="nil">(empty)</p>
  }
  return (
    <div className="repl-events" ref={listRef}>
      {entries.map((event, i) => (
        <div key={event.at + ':' + i} className={'log-row kind-' + event.kind}>
          <span className="time">{clockTime(event.at)}</span>
          <span className="kind">{event.kind}</span>
          <span className="dim">{event.peer === '-' ? '' : event.peer}</span>
          <span>{event.detail}</span>
          <span className="num dim">{event.offset.toLocaleString()}</span>
        </div>
      ))}
    </div>
  )
}
