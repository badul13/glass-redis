import type { Dashboard } from '../useEventStream'
import { duration, millis } from '../format'
import { Fields } from './Fields'

/**
 * 만료 주기 + 만료 시각부터 실제 삭제까지 지연
 * - 막대 높이: 그 주기에 지운 키 수, FAST 는 밝은 색, 시간 한도 도달은 밑줄
 */
export function ExpiryPanel({ cycles, removals, removalCounts, keyspace }: Pick<Dashboard, 'cycles' | 'removals' | 'removalCounts' | 'keyspace'>) {
  const expired = removals.filter((removal) => removal.reason !== 'DELETED')
  const late = expired.map((removal) => removal.lateBy)
  const averageLate = late.length ? Math.round(late.reduce((sum, value) => sum + value, 0) / late.length) : null
  const worstLate = late.length ? Math.max(...late) : null
  const busiest = Math.max(1, ...cycles.map((cycle) => cycle.expired))
  // 만료 대상 없으면 서버 이동 평균이 멈춤 - 표시 안 함
  const last = cycles.at(-1)
  const stale = last && keyspace?.expiring ? last.stalePercent : null

  return (
    <div className="columns">
      <div>
        <Fields
          title="Stats"
          fields={[
            ['expired_keys', (removalCounts.LAZY_EXPIRED + removalCounts.ACTIVE_EXPIRED).toLocaleString()],
            ['  lazy', removalCounts.LAZY_EXPIRED.toLocaleString(), 'dim'],
            ['  active', removalCounts.ACTIVE_EXPIRED.toLocaleString(), 'dim'],
            ['del', removalCounts.DELETED.toLocaleString()],
            ['expired_stale_perc', stale === null ? '—' : stale + '%'],
            ['late_by avg', averageLate === null ? '—' : millis(averageLate)],
            ['late_by max', worstLate === null ? '—' : millis(worstLate)],
          ]}
        />
        <Fields
          title="Config"
          fields={[
            ['hz', '10'],
            ['ACTIVE_EXPIRE_CYCLE_KEYS_PER_LOOP', '20', 'dim'],
            ['ACTIVE_EXPIRE_CYCLE_SLOW_TIME_PERC', '25', 'dim'],
            ['ACTIVE_EXPIRE_CYCLE_FAST_DURATION', '1000µs', 'dim'],
            ['ACTIVE_EXPIRE_CYCLE_ACCEPTABLE_STALE', '10%', 'dim'],
          ]}
        />
      </div>

      <div>
        <h3># activeExpireCycle</h3>
        <div className="cycles">
          {cycles.length === 0 && <span className="nil">(empty)</span>}
          {cycles.map((cycle) => (
            <i
              key={cycle.seq}
              className={['bar', cycle.expired > 0 && 'hit', cycle.kind === 'FAST' && 'fast', cycle.timeLimitHit && 'limit']
                .filter(Boolean)
                .join(' ')}
              style={{ height: 2 + Math.round((cycle.expired / busiest) * 46) + 'px' }}
              title={cycle.kind + '  sampled ' + cycle.sampled + '  expired ' + cycle.expired + '  rounds ' + cycle.rounds
                + '  ' + duration(cycle.nanos) + (cycle.timeLimitHit ? '  timelimit' : '')}
            />
          ))}
        </div>
        <p className="legend dim">
          <span className="swatch slow" />SLOW <span className="swatch fast" />FAST <span className="swatch limit" />timelimit
        </p>

        <h3># removed</h3>
        {expired.length === 0 ? (
          <p className="nil">(empty)</p>
        ) : (
          <table className="grid-table">
            <tbody>
              {expired
                .slice()
                .reverse()
                .slice(0, 12)
                .map((removal) => (
                  <tr key={removal.seq}>
                    <td className="dim">{removal.reason === 'LAZY_EXPIRED' ? 'lazy' : 'active'}</td>
                    <td className="key">{removal.key}</td>
                    <td className="num">+{millis(removal.lateBy)}</td>
                  </tr>
                ))}
            </tbody>
          </table>
        )}
      </div>
    </div>
  )
}
