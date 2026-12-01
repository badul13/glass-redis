import type { RdbSave } from '../useEventStream'
import type { Dashboard } from '../useEventStream'
import { bytes, clockTime, duration, millis } from '../format'
import type { RdbSnapshot, SaveRule } from '../types'
import { Fields } from './Fields'

/**
 * save 규칙 판정·저장 기록·MISCONF
 * - 규칙 막대: serverCron 판정 그대로, 지난 초 > seconds 이고 dirty >= changes
 * - 저장 막대: 명령 정지(직렬화) · 쓰기 · serverCron 이 끝을 알아채기까지
 */
export function RdbPanel({ rdb, rdbSaves }: Pick<Dashboard, 'rdb' | 'rdbSaves'>) {
  if (rdb === null) {
    return <p className="nil">(nil)</p>
  }

  return (
    <div className="columns">
      <div>
        <Fields
          title="Persistence"
          fields={[
            ['rdb_changes_since_last_save', rdb.dirty.toLocaleString()],
            ['rdb_bgsave_in_progress', rdb.saving ? '1' : '0', rdb.saving ? 'warn' : undefined],
            ['rdb_last_save_time', rdb.lastSave > 0 ? clockTime(rdb.lastSave * 1000).slice(0, 8) + '  (' + millis(rdb.sinceSave * 1000) + ' ago)' : '0'],
            ['rdb_last_bgsave_status', rdb.lastBgsaveOk ? 'ok' : 'err', rdb.lastBgsaveOk ? undefined : 'err'],
            ['rdb_saves', rdb.saves.toLocaleString()],
            rdb.saving && rdb.dirty > rdb.savingDirty && ['changes_during_save', (rdb.dirty - rdb.savingDirty).toLocaleString(), 'dim'],
            rdb.scheduled && ['bgsave_scheduled', '1', 'warn'],
            rdb.retryIn > 0 && ['retry_in', rdb.retryIn + 's', 'warn'],
            rdb.otherChild && ['aof_rewrite_in_progress', '1', 'warn'],
          ]}
        />
        <Fields
          title="Config"
          fields={[
            ['dbfilename', rdb.file],
            ['size', rdb.fileBytes < 0 ? '—' : bytes(rdb.fileBytes)],
            ['save', rdb.rules.length === 0 ? '""' : rdb.rules.map((rule) => rule.seconds + ' ' + rule.changes).join(' ')],
          ]}
        />
        <Fields title="Loading" fields={load(rdb)} />
      </div>

      <div>
        {rdb.deniesWrites && (
          <p className="misconf">
            -MISCONF Redis is configured to save RDB snapshots, but it's currently unable to persist to disk.
          </p>
        )}
        <h3># save rules</h3>
        {rdb.rules.length === 0 ? (
          <p className="nil">(empty)</p>
        ) : (
          <table className="grid-table rules">
            <thead>
              <tr>
                <th>save</th>
                <th>seconds</th>
                <th>changes</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {rdb.rules.map((rule) => (
                <RuleRow key={rule.seconds + ':' + rule.changes} rule={rule} rdb={rdb} />
              ))}
            </tbody>
          </table>
        )}

        <h3># saves</h3>
        <Saves saves={rdbSaves} saving={rdb.saving} />
      </div>
    </div>
  )
}

function RuleRow({ rule, rdb }: { rule: SaveRule; rdb: RdbSnapshot }) {
  const timeMet = rdb.sinceSave > rule.seconds
  const changesMet = rdb.dirty >= rule.changes
  const fired = rdb.saving && rdb.savingTrigger === 'save ' + rule.seconds + ' ' + rule.changes
  // changes 0 - 시간만 보는 규칙
  const changeShare = rule.changes === 0 ? 1 : Math.min(1, rdb.dirty / rule.changes)
  return (
    <tr className={fired ? 'on' : undefined}>
      <td>
        {rule.seconds} {rule.changes}
      </td>
      <td>
        <Meter share={Math.min(1, rdb.sinceSave / rule.seconds)} met={timeMet} label={rdb.sinceSave.toLocaleString() + '/' + rule.seconds.toLocaleString()} />
      </td>
      <td>
        <Meter share={changeShare} met={changesMet} label={rdb.dirty.toLocaleString() + '/' + rule.changes.toLocaleString()} />
      </td>
      <td className="dim">{fired ? 'BGSAVE' : ''}</td>
    </tr>
  )
}

function Meter({ share, met, label }: { share: number; met: boolean; label: string }) {
  return (
    <span className={'meter' + (met ? ' met' : '')}>
      <span className="track">
        <i style={{ width: share * 100 + '%' }} />
      </span>
      <span className="label">{label}</span>
    </span>
  )
}

/** 최근 저장 - 막대 길이는 목록 안 최장 저장 기준 */
function Saves({ saves, saving }: { saves: RdbSave[]; saving: boolean }) {
  if (saves.length === 0) {
    return <p className="nil">(empty)</p>
  }
  const longest = Math.max(1, ...saves.map(totalNanos))
  return (
    <>
      <table className="grid-table saves">
        <tbody>
          {saves
            .slice()
            .reverse()
            .map((save, index) => (
              <SaveRow key={save.started.seq} save={save} longest={longest} running={saving && index === 0 && !save.finished && !save.failed} />
            ))}
        </tbody>
      </table>
      <p className="legend dim">
        <span className="swatch stall" />stall <span className="swatch bg" />write <span className="swatch notice" />serverCron
      </p>
    </>
  )
}

function totalNanos(save: RdbSave): number {
  return save.finished ? save.finished.nanos : save.started.serializeNanos
}

function SaveRow({ save, longest, running }: { save: RdbSave; longest: number; running: boolean }) {
  const { started, finished, failed } = save
  const total = totalNanos(save)
  const serialize = started.serializeNanos
  const write = finished ? finished.writeNanos : 0
  const notice = finished ? Math.max(0, total - serialize - write) : 0
  const scale = (nanos: number) => (nanos / longest) * 100 + '%'
  // SAVE - 쓰기까지 실행 스레드에서, 전부 정지 구간
  const stall = started.background ? serialize : serialize + write

  return (
    <tr className={failed ? 'err' : undefined}>
      <td className="dim">{clockTime(started.at)}</td>
      <td>{started.background ? 'BGSAVE' : 'SAVE'}</td>
      <td className="dim">{started.trigger}</td>
      <td className="save-bar">
        <span className="track">
          <i className="stall" style={{ width: scale(serialize) }} />
          {finished && <i className={started.background ? 'bg' : 'stall'} style={{ width: scale(write) }} />}
          {finished && notice > 0 && <i className="notice" style={{ width: scale(notice) }} />}
        </span>
      </td>
      <td className="num warn-text">{duration(stall)}</td>
      <td className="num">{finished ? duration(total) : failed ? 'err' : running ? '…' : ''}</td>
      <td className="num dim">{started.keys.toLocaleString()} keys</td>
      <td className="num dim" title={failed?.reason}>
        {failed ? failed.reason : bytes(started.bytes)}
      </td>
    </tr>
  )
}

function load(rdb: RdbSnapshot): [string, string][] {
  switch (rdb.loadStatus) {
    case 'OK': {
      const fields: [string, string][] = [
        ['loading', 'ok'],
        ['loaded_keys', rdb.loadedKeys.toLocaleString()],
        ['loading_time', millis(rdb.loadMillis)],
        ['loaded_bytes', bytes(rdb.loadBytes)],
      ]
      if (rdb.loadedExpired > 0) fields.push(['expired_on_load', rdb.loadedExpired.toLocaleString()])
      return fields
    }
    case 'AOF':
      return [['loading', 'aof']]
    case 'FAILED':
      return [['loading', 'failed']]
    default:
      return [['loading', 'no file']]
  }
}
