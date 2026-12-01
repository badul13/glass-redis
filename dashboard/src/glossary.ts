// 라벨 옆 한글 설명 - Redis 이름은 그대로, 설명만 흐리게

export const FIELD_GLOSS: Record<string, string> = {
  // 맨 위 줄
  role: '역할',
  master_repl_offset: '복제 위치',
  keys: '키 수',
  expires: '만료 예정 키',
  cmds: '받은 명령',
  dirty: '미저장 변경',
  last_save: '마지막 저장',
  dropped: '화면 누락',

  // expire
  expired_keys: '만료 삭제 누계',
  lazy: '조회 시 삭제',
  active: '주기 삭제',
  del: '직접 삭제',
  expired_stale_perc: '미삭제 만료 비율',
  'late_by avg': '삭제 지연 평균',
  'late_by max': '삭제 지연 최대',
  hz: '초당 주기',
  ACTIVE_EXPIRE_CYCLE_KEYS_PER_LOOP: '회당 표본 수',
  ACTIVE_EXPIRE_CYCLE_FAST_DURATION: '빠른 주기 한도',
  ACTIVE_EXPIRE_CYCLE_SLOW_TIME_PERC: '느린 주기 CPU 비율',
  ACTIVE_EXPIRE_CYCLE_ACCEPTABLE_STALE: '허용 만료 비율',

  // aof
  aof_enabled: '사용 여부',
  appendonly: '사용 여부',
  appendfsync: '디스크 확정 주기',
  aof_current_size: '현재 크기',
  aof_base_size: '재작성 직후 크기',
  unsynced: '미확정 바이트',
  last_fsync: '마지막 확정',
  aof_rewrite_in_progress: '재작성 중',
  aof_rewrites: '재작성 횟수',
  'auto-aof-rewrite-percentage': '자동 재작성 증가율',
  'auto-aof-rewrite-min-size': '자동 재작성 최소 크기',
  loading: '기동 복구',
  loaded_keys: '복구 키',
  loaded_commands: '복구 명령',
  loading_time: '복구 시간',
  truncated: '잘린 파일',

  // rdb
  rdb_changes_since_last_save: '미저장 변경',
  rdb_bgsave_in_progress: '저장 중',
  rdb_last_save_time: '마지막 저장',
  rdb_last_bgsave_status: '직전 결과',
  rdb_saves: '저장 횟수',
  changes_during_save: '저장 중 변경',
  bgsave_scheduled: '예약 저장',
  retry_in: '재시도까지',
  dbfilename: '파일',
  size: '파일 크기',
  save: '자동 저장 규칙',
  expired_on_load: '복구 시 만료',
  loaded_bytes: '복구 바이트',

  // repl
  connected_slaves: '레플리카 수',
  master_replid: '복제 ID',
  master_replid2: '이전 ID',
  second_repl_offset: '이전 ID 유효 위치',
  repl_backlog_active: '백로그 사용',
  repl_backlog_size: '백로그 크기',
  repl_backlog_first_byte_offset: '백로그 시작 위치',
  repl_backlog_histlen: '백로그 보관량',
  repl_buffer_blocks: '버퍼 블록',
  mem_total_replication_buffers: '버퍼 메모리',
  rdb_diskless_transfer: '디스크 없이 전송',
  sync_full: '전체 동기화',
  sync_partial_ok: '부분 성공',
  sync_partial_err: '부분 실패',
  master_host: '마스터 주소',
  master_port: '마스터 포트',
  master_link_status: '연결 상태',
  master_sync_state: '동기화 단계',
  master_last_io_seconds_ago: '마지막 수신',
  master_link_down_since_seconds: '끊긴 시간',
  slave_repl_offset: '받은 위치',
  cached_master: '보관한 마스터 정보',
}

export const LANE_GLOSS: Record<string, string> = {
  client: '접속·끊김',
  cmd: '명령 실행',
  expire: '만료 삭제',
  aof: '명령 기록 파일',
  rdb: '스냅숏 저장',
  repl: '복제',
}

export const TAB_GLOSS: Record<string, string> = {
  keys: '키 목록',
  log: '명령 기록',
  expire: '만료',
  aof: 'AOF',
  rdb: 'RDB',
  repl: '복제',
}

export const COLUMN_GLOSS: Record<string, string> = {
  key: '이름',
  type: '자료형',
  encoding: '내부 표현',
  size: '크기',
  ttl: '남은 수명',
  offset: '확인 위치',
  lag: '응답 지연',
  behind: '뒤처진 양',
  obuf: '출력 버퍼',
}
