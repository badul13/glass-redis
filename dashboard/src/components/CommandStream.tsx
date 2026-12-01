import { useEffect, useRef } from 'react'
import type { Row } from '../useEventStream'
import { clockTime, duration, millis } from '../format'
import type { ActivityEvent } from '../types'

/** 명령·접속·만료 삭제 기록 - 바닥 근처일 때만 새 줄 따라 자동 스크롤 */
export function CommandStream({ rows }: { rows: Row[] }) {
  const listRef = useRef<HTMLDivElement>(null)
  const stickToBottom = useRef(true)

  useEffect(() => {
    const list = listRef.current
    if (list && stickToBottom.current) {
      list.scrollTop = list.scrollHeight
    }
  }, [rows])

  function onScroll() {
    const list = listRef.current
    if (!list) return
    stickToBottom.current = list.scrollHeight - list.scrollTop - list.clientHeight < 40
  }

  return (
    <div className="log" ref={listRef} onScroll={onScroll}>
      {rows.length === 0 && <p className="nil">(empty)</p>}
      {rows.map((row) =>
        row.kind === 'gap' ? (
          <div className="log-row gap" key={'gap-' + row.id}>
            <span className="time" />
            <span>… {row.dropped} dropped</span>
          </div>
        ) : (
          <div className={'log-row ' + row.event.type} key={row.event.seq}>
            <span className="time">{clockTime(row.event.at)}</span>
            <Body event={row.event} />
          </div>
        ),
      )}
    </div>
  )
}

function Body({ event }: { event: ActivityEvent }) {
  switch (event.type) {
    case 'command':
      return (
        <>
          {/* -1 - 레플리카에서 마스터 복제 스트림을 실행하는 클라이언트 */}
          <span className="conn">{event.connection === -1 ? 'master' : '#' + event.connection}</span>
          <span className="cmd">
            <b>{event.name}</b> {event.args}
          </span>
          <span className={event.reply.startsWith('-') ? 'reply err' : 'reply'}>{event.reply}</span>
          <span className="took">{duration(event.nanos)}</span>
        </>
      )
    case 'clientConnected':
      return (
        <>
          <span className="conn">#{event.connection}</span>
          <span className="dim">connected {event.peer}</span>
        </>
      )
    case 'clientDisconnected':
      return (
        <>
          <span className="conn">#{event.connection}</span>
          <span className="dim">closed</span>
        </>
      )
    case 'keyRemoved':
      return (
        <>
          <span className="conn" />
          <span className="cmd">
            <span className="dim">
              {event.reason === 'LAZY_EXPIRED' ? 'expireIfNeeded' : event.reason === 'ACTIVE_EXPIRED' ? 'activeExpireCycle' : 'del'}
            </span>{' '}
            {event.key}
          </span>
          {event.reason !== 'DELETED' && <span className="took">late_by {millis(event.lateBy)}</span>}
        </>
      )
    default:
      // 만료 주기·AOF·RDB 는 각 탭과 트레이스 몫
      return null
  }
}
