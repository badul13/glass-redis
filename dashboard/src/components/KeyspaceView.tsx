import { useState } from 'react'
import type { KeyspaceSnapshot } from '../types'
import { bytes, millis } from '../format'
import { useSortedSet } from '../useSortedSet'
import { Column } from './Fields'
import { SortedSetView } from './SortedSetView'

/**
 * 키 목록 + 고른 zset 내부 구조
 * - ttl: 만료 없음 -1, 만료 시각 지났는데 남은 키는 음수
 */
export function KeyspaceView({ snapshot }: { snapshot: KeyspaceSnapshot | null }) {
  const [selected, setSelected] = useState<string | null>(null)
  const sortedSet = useSortedSet(selected)
  const keys = snapshot?.keys ?? []
  const hidden = snapshot ? snapshot.total - keys.length : 0

  return (
    <div className={selected === null ? 'keyspace' : 'keyspace split'}>
      <div className="keyspace-list">
        <p className="info-line">
          db0:keys={snapshot?.total ?? 0},expires={snapshot?.expiring ?? 0}
          <span className="gloss">ttl -1 무기한, 음수 지연 삭제 대기</span>
        </p>
        {keys.length === 0 ? (
          <p className="nil">(empty array)</p>
        ) : (
          <table className="grid-table">
            <thead>
              <tr>
                <Column name="key" />
                <Column name="type" />
                <Column name="encoding" />
                <Column name="size" num />
                <Column name="ttl" num />
              </tr>
            </thead>
            <tbody>
              {keys.map((key) => {
                const stale = key.ttl !== null && key.ttl <= 0
                const zset = key.type === 'zset'
                const classes = [zset && 'pickable', key.key === selected && 'on']
                return (
                  <tr
                    key={key.key}
                    className={classes.filter(Boolean).join(' ') || undefined}
                    onClick={zset ? () => setSelected(key.key === selected ? null : key.key) : undefined}
                  >
                    <td className="key">{key.key}</td>
                    <td>{key.type}</td>
                    <td className="dim">{key.encoding}</td>
                    <td className="num">{key.type === 'string' ? bytes(key.size) : key.size}</td>
                    <td className={'num' + (stale ? ' stale' : key.ttl === null ? ' dim' : '')} title={stale ? 'expired, not yet removed' : undefined}>
                      {key.ttl === null ? '-1' : millis(key.ttl)}
                    </td>
                  </tr>
                )
              })}
            </tbody>
          </table>
        )}
        {hidden > 0 && <p className="dim more">+{hidden.toLocaleString()}</p>}
      </div>
      {selected !== null && <SortedSetView state={sortedSet} name={selected} onClose={() => setSelected(null)} />}
    </div>
  )
}
