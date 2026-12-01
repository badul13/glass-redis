// 서버 DashboardJson 출력 모양 - DashboardJsonTest로 고정

export type RemovalReason = 'LAZY_EXPIRED' | 'ACTIVE_EXPIRED' | 'DELETED'

interface Stamped {
  /** 건너뛴 번호는 버려진 이벤트 */
  seq: number
  /** 에포크 ms */
  at: number
}

export interface ClientConnected extends Stamped {
  type: 'clientConnected'
  connection: number
  peer: string
}

export interface ClientDisconnected extends Stamped {
  type: 'clientDisconnected'
  connection: number
}

export interface CommandExecuted extends Stamped {
  type: 'command'
  connection: number
  name: string
  args: string
  /** 실행 스레드 소요 ns - 소켓 입출력 제외 */
  nanos: number
  reply: string
}

export interface KeyRemoved extends Stamped {
  type: 'keyRemoved'
  key: string
  reason: RemovalReason
  /** 만료 시각부터 실제 삭제까지 ms - DELETED면 0 */
  lateBy: number
}

export interface ExpiryCycleCompleted extends Stamped {
  type: 'expiryCycle'
  /** SLOW - 100ms 주기, 최대 25ms / FAST - 큐가 비어 쉬기 직전, 최대 1ms */
  kind: 'SLOW' | 'FAST'
  /** 10% 규칙 반복 바퀴 수 */
  rounds: number
  sampled: number
  expired: number
  nanos: number
  timeLimitHit: boolean
  /** 만료됐지만 남아 있는 키의 비율 추정치(%) */
  stalePercent: number
}

/** beforeSleep에서 OS로 넘긴 AOF 묶음 - 디스크 확정은 AofFsynced */
export interface AofWritten extends Stamped {
  type: 'aofWritten'
  /** 화면용 명령 문자열 - 최대 24개 */
  commands: string[]
  omitted: number
  bytes: number
  file: string
  fileBytes: number
  /** base + incr 전체 */
  totalBytes: number
}

export interface AofFsynced extends Stamped {
  type: 'aofFsynced'
  file: string
  /** 디스크까지 확정된 파일 위치 */
  bytes: number
  nanos: number
}

export interface AofRewriteStarted extends Stamped {
  type: 'aofRewriteStarted'
  /** BGREWRITEAOF, scheduled, 자동("auto, 120% growth") */
  trigger: string
  keys: number
  sizeBefore: number
  /** 실행 스레드에서 직렬화한 시간 - 그동안 다른 명령 대기 */
  serializeNanos: number
  baseBytes: number
  newIncr: string
}

export interface AofRewriteFinished extends Stamped {
  type: 'aofRewriteFinished'
  base: string
  baseBytes: number
  sizeBefore: number
  sizeAfter: number
  nanos: number
  removed: string[]
}

export interface AofRewriteFailed extends Stamped {
  type: 'aofRewriteFailed'
  reason: string
}

export type AofEvent = AofWritten | AofFsynced | AofRewriteStarted | AofRewriteFinished | AofRewriteFailed

/** 직렬화까지 끝난 시점 */
export interface RdbSaveStarted extends Stamped {
  type: 'rdbSaveStarted'
  /** SAVE, BGSAVE, scheduled, save 규칙("save 60 10000"), shutdown */
  trigger: string
  /** false - SAVE 처럼 디스크 확정까지 실행 스레드에서 */
  background: boolean
  keys: number
  /** 이 저장이 담은 변경 수 */
  dirty: number
  /** 실행 스레드에서 직렬화한 시간 - 그동안 다른 명령 대기 (Redis는 fork) */
  serializeNanos: number
  bytes: number
}

export interface RdbSaveFinished extends Stamped {
  type: 'rdbSaveFinished'
  trigger: string
  background: boolean
  bytes: number
  /** 시작부터 완료 확인까지 - BGSAVE는 serverCron 이 알아챈 시점까지 */
  nanos: number
  /** 임시 파일 쓰기·fsync·이름 바꾸기 */
  writeNanos: number
  saved: number
  /** 저장하는 동안 들어와 다음 저장으로 넘긴 변경 수 */
  remaining: number
}

export interface RdbSaveFailed extends Stamped {
  type: 'rdbSaveFailed'
  trigger: string
  background: boolean
  reason: string
}

export type RdbEvent = RdbSaveStarted | RdbSaveFinished | RdbSaveFailed

/** sync 요청, full·partial 동기화, rdb 전송, online, dropped 끊김, backlog, id 변경, link 마스터 연결 */
export type ReplicationKind = 'sync' | 'full' | 'partial' | 'rdb' | 'online' | 'dropped' | 'backlog' | 'id' | 'link'

/** 복제 흐름 한 단계 - 서버가 최근 40개를 스냅샷에 실음 */
export interface ReplicationEntry {
  /** 에포크 ms */
  at: number
  kind: ReplicationKind
  /** 레플리카 이름 또는 마스터 주소, 없으면 "-" */
  peer: string
  detail: string
  /** 그 시점의 master_repl_offset */
  offset: number
}

export type ActivityEvent =
  | ClientConnected
  | ClientDisconnected
  | CommandExecuted
  | KeyRemoved
  | ExpiryCycleCompleted
  | AofEvent
  | RdbEvent

export interface ReplicaView {
  id: number
  name: string
  /** wait_bgsave_start, wait_bgsave, send_bulk, online, rdb_transmitted */
  state: string
  ackOffset: number
  ackAgo: number
  /** 쓰기 스레드가 소켓에 쓴 위치 */
  sent: number
  outputBytes: number
  /** 디스크리스 RDB 뒤 첫 ACK 대기 */
  waitingAck: boolean
}

export interface MasterLinkView {
  host: string
  port: number
  /** connect, connecting, handshake, sync, connected */
  state: string
  reploff: number
  lastIoAgo: number
  cachedReplid: string | null
  cachedReploff: number
  downSeconds: number
}

/** INFO replication 에 해당 - 0.5초마다 */
export interface ReplicationSnapshot {
  role: 'master' | 'replica'
  replid: string
  replid2: string
  secondReplidOffset: number
  offset: number
  backlog: boolean
  backlogSize: number
  backlogFirstByte: number
  backlogHistlen: number
  backlogBlocks: number
  bufferMemory: number
  socketTransfer: boolean
  syncFull: number
  syncPartialOk: number
  syncPartialErr: number
  replicas: ReplicaView[]
  master?: MasterLinkView
  recent: ReplicationEntry[]
}

export interface ActivityBatch {
  /** 화면이 못 따라가 서버가 버린 개수 */
  dropped: number
  events: ActivityEvent[]
}

export type ValueType = 'string' | 'list' | 'hash' | 'set' | 'zset'

export interface KeyView {
  key: string
  type: ValueType
  /** OBJECT ENCODING 값 */
  encoding: string
  /** 문자열은 바이트 수, 모음은 원소 수 */
  size: number
  /** 남은 ms - 만료 시각 없으면 null, 만료됐지만 아직 안 지워졌으면 음수 */
  ttl: number | null
}

export interface KeyspaceSnapshot {
  total: number
  expiring: number
  keys: KeyView[]
}

/** JSON에 무한대 없음 - 문자열로 수신 */
export type Score = number | 'inf' | '-inf'

export interface SortedSetMember {
  member: string
  score: Score
  /** 층별 span - 그 층 마지막이면 -1, 길이 = 층수, listpack이면 빈 배열 */
  spans: number[]
}

export interface SortedSetSnapshot {
  key: string
  status: 'ok' | 'missing' | 'wrongType'
  encoding: 'listpack' | 'skiplist' | ''
  /** 전체 멤버 수 - nodes가 잘려도 전체 기준 */
  length: number
  /** listpack 바이트 크기 - skiplist면 0 */
  bytes: number
  level: number
  /** 머리 노드의 층별 span */
  header: number[]
  nodes: SortedSetMember[]
}

export interface AofFile {
  name: string
  /** b - base, h - 지울 예정, i - incr */
  type: 'b' | 'h' | 'i'
  seq: number
  bytes: number
}

export interface AofSnapshot {
  enabled: boolean
  fsync: 'always' | 'everysec' | 'no'
  /** base + incr 전체 (aof_current_size) */
  currentSize: number
  /** 마지막 재작성 직후 크기 - 자동 재작성 증가율 기준 */
  baseSize: number
  rewritePercentage: number
  rewriteMinSize: number
  rewriting: boolean
  /** OS로 넘겼지만 fsync 전 - 정전 시 잃을 수 있는 양 */
  unsyncedBytes: number
  /** 마지막 fsync 이후 ms - 없으면 -1 */
  lastFsyncAgo: number
  loadStatus: 'OK' | 'NOT_EXIST' | 'EMPTY' | 'TRUNCATED' | 'FAILED' | 'OFF'
  /** RDB 형식 base 에서 넣은 키 수 - aof-use-rdb-preamble yes */
  loadedKeys: number
  loadedCommands: number
  loadMillis: number
  truncatedFile: string | null
  rewrites: number
  files: AofFile[]
}

/** save 규칙 하나 - seconds 초 초과 + changes 번 이상 */
export interface SaveRule {
  seconds: number
  changes: number
}

export interface RdbSnapshot {
  /** dbfilename */
  file: string
  /** 지금 디스크의 파일 크기 - 없으면 -1 */
  fileBytes: number
  /** 마지막 저장 뒤 변경 횟수 (rdb_changes_since_last_save) */
  dirty: number
  /** 마지막 저장 성공 시각, 에포크 초 */
  lastSave: number
  /** 그 뒤 지난 초 - save 규칙 판정 값 */
  sinceSave: number
  saving: boolean
  /** 진행 중 저장을 시작한 쪽 */
  savingTrigger: string | null
  /** 진행 중 저장이 담은 변경 수 (dirty_before_bgsave) */
  savingDirty: number
  /** BGSAVE SCHEDULE 로 미뤄 둔 저장 */
  scheduled: boolean
  lastBgsaveOk: boolean
  /** 실패 뒤 자동 저장 재시도까지 남은 초 */
  retryIn: number
  /** stop-writes-on-bgsave-error 로 쓰기 거부 중 */
  deniesWrites: boolean
  /** AOF 재작성 진행 중 - save 규칙 판정 보류 */
  otherChild: boolean
  saves: number
  /** 기동 시 복구 - AOF 로 복구했으면 AOF */
  loadStatus: 'OK' | 'NOT_EXIST' | 'FAILED' | 'AOF'
  loadedKeys: number
  loadedExpired: number
  loadBytes: number
  loadMillis: number
  /** 비어 있으면 자동 저장 꺼짐 */
  rules: SaveRule[]
}
