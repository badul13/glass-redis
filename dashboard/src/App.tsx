import { memo, useEffect, useState } from 'react'
import { AofPanel } from './components/AofPanel'
import { CommandStream } from './components/CommandStream'
import { ExpiryPanel } from './components/ExpiryPanel'
import { KeyspaceView } from './components/KeyspaceView'
import { RdbPanel } from './components/RdbPanel'
import { ReplicationPanel } from './components/ReplicationPanel'
import { Trace, type Tab } from './components/Trace'
import { millis } from './format'
import { FIELD_GLOSS, TAB_GLOSS } from './glossary'
import { useEventStream, type Dashboard } from './useEventStream'

const STATUS_LABELS = {
  connecting: 'connecting',
  live: 'connected',
  offline: 'disconnected',
} as const

const WINDOWS = [5_000, 10_000, 30_000, 60_000]

const TABS: Tab[] = ['keys', 'log', 'expire', 'aof', 'rdb', 'repl']

// 받은 값이 바뀐 패널만 다시 그림 - 활동 100ms·스냅샷 500ms 마다 전체를 그리지 않게
const CommandStreamMemo = memo(CommandStream)
const AofPanelMemo = memo(AofPanel)
const KeyspaceViewMemo = memo(KeyspaceView)
const ExpiryPanelMemo = memo(ExpiryPanel)
const RdbPanelMemo = memo(RdbPanel)
const ReplicationPanelMemo = memo(ReplicationPanel)
const TraceMemo = memo(Trace)

export default function App() {
  const dashboard = useEventStream()
  const [tab, setTab] = useState<Tab>('keys')
  const [windowMs, setWindowMs] = useState<number>(10_000)
  const [paused, setPaused] = useState(false)

  // 스페이스 - 트레이스 멈춤·재개
  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      if (event.code === 'Space' && !(event.target instanceof HTMLInputElement)) {
        event.preventDefault()
        setPaused((value) => !value)
      }
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [])

  return (
    <div className="app">
      <TopBar dashboard={dashboard} />

      <section className="trace-area">
        <div className="trace-controls">
          {WINDOWS.map((value) => (
            <button
              type="button"
              key={value}
              className={value === windowMs ? 'on' : undefined}
              onClick={() => setWindowMs(value)}
            >
              {value / 1000}s
            </button>
          ))}
          <button type="button" className={paused ? 'on' : undefined} onClick={() => setPaused((value) => !value)} title="Space">
            {paused ? 'resume' : 'pause'}
          </button>
        </div>
        <TraceMemo
          events={dashboard.trace}
          rdbSaves={dashboard.rdbSaves}
          replication={dashboard.replication?.recent ?? NO_ENTRIES}
          windowMs={windowMs}
          paused={paused}
          onLane={setTab}
        />
      </section>

      <nav className="tabs">
        {TABS.map((name) => (
          <button
            type="button"
            key={name}
            className={name === tab ? 'on' : undefined}
            onClick={() => setTab(name)}
          >
            {name}
            <span className="gloss">{TAB_GLOSS[name]}</span>
            {attention(name, dashboard) && <i className="flag" />}
          </button>
        ))}
      </nav>

      <main className="detail">
        {tab === 'keys' && <KeyspaceViewMemo snapshot={dashboard.keyspace} />}
        {tab === 'log' && <CommandStreamMemo rows={dashboard.rows} />}
        {tab === 'expire' && (
          <ExpiryPanelMemo
            cycles={dashboard.cycles}
            removals={dashboard.removals}
            removalCounts={dashboard.removalCounts}
            keyspace={dashboard.keyspace}
          />
        )}
        {tab === 'aof' && (
          <AofPanelMemo
            aof={dashboard.aof}
            aofEvents={dashboard.aofEvents}
            rewriteStarted={dashboard.rewriteStarted}
            rewriteFinished={dashboard.rewriteFinished}
          />
        )}
        {tab === 'rdb' && <RdbPanelMemo rdb={dashboard.rdb} rdbSaves={dashboard.rdbSaves} />}
        {tab === 'repl' && <ReplicationPanelMemo replication={dashboard.replication} />}
      </main>
    </div>
  )
}

const NO_ENTRIES: never[] = []

function TopBar({ dashboard }: { dashboard: Dashboard }) {
  const { keyspace, replication, rdb } = dashboard
  return (
    <header className="top">
      <h1>glass-redis</h1>
      <dl className="top-info">
        <Info name="role" value={replication?.role} />
        <Info name="master_repl_offset" value={replication?.offset.toLocaleString()} />
        <Info name="keys" value={keyspace?.total.toLocaleString()} />
        <Info name="expires" value={keyspace?.expiring.toLocaleString()} />
        <Info name="cmds" value={dashboard.commandCount.toLocaleString()} />
        <Info name="dirty" value={rdb?.dirty.toLocaleString()} />
        {rdb && rdb.lastSave > 0 && <Info name="last_save" value={millis(rdb.sinceSave * 1000) + ' ago'} />}
        {dashboard.droppedTotal > 0 && <Info name="dropped" value={dashboard.droppedTotal.toLocaleString()} warn />}
      </dl>
      <span className={'status status-' + dashboard.status}>{STATUS_LABELS[dashboard.status]}</span>
    </header>
  )
}

function Info({ name, value, warn }: { name: string; value: string | undefined; warn?: boolean }) {
  return (
    <div className={warn ? 'warn' : undefined}>
      <dt>{name}</dt>
      <dd>{value ?? '—'}</dd>
      <span className="gloss">{FIELD_GLOSS[name]}</span>
    </div>
  )
}

/** 탭 이름 옆 표시 - 지금 진행 중이거나 문제 있는 곳 */
function attention(tab: Tab, dashboard: Dashboard): boolean {
  switch (tab) {
    case 'aof':
      return dashboard.aof?.rewriting === true
    case 'rdb':
      return dashboard.rdb !== null && (dashboard.rdb.saving || dashboard.rdb.deniesWrites || !dashboard.rdb.lastBgsaveOk)
    case 'repl':
      return dashboard.replication?.master !== undefined && dashboard.replication.master.state !== 'connected'
    default:
      return false
  }
}
