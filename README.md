# glass-redis

Redis 서버를 Java로 직접 구현해 내부에서 벌어지는 일을 실시간으로 들여다보는 프로젝트.

Java로 만든 Redis 7.2 호환 서버로, `redis-cli` 가 그대로 접속되고 Redis 와 RDB 파일을 서로 읽을 수 있습니다.<br>
진짜 Redis 의 레플리카로 붙일 수도 있고, 진짜 Redis 를 레플리카로 받을 수도 있습니다.

![대시보드](docs/dashboard.gif)

`SET key value EX 10` 을 치면 10초 뒤에 키가 사라진다는 건 알지만, 누가 언제 그걸 지우는지 눈으로 보고 싶어서 시작한 프로젝트.

`activeExpireCycle`: 만료된 키를 지운 기록<br>
`late_by`: 만료 시각보다 얼마나 늦게 지워졌는지

## 실행

```bash
docker build -t glass-redis .
docker run -p 6380:6380 -p 8080:8080 glass-redis
redis-cli -p 6380
```

대시보드: http://localhost:8080<br>
Docker 없이 실행하려면 Java 21 이상에서 `./gradlew run` 을 사용하세요.

## 지원하는 것

String, List, Hash, Set, Sorted Set 명령과 키 만료, AOF, RDB, 복제를 지원합니다. 전체 명령은 [CommandRegistry](src/main/java/glassredis/command/CommandRegistry.java) 에 있습니다.

트랜잭션, Pub/Sub, Stream, Lua, 클러스터, 비밀번호, `maxmemory` 는 없습니다.

진짜 Redis 7.2.4 와 같은 명령 30만 건을 넣어 응답이 같은지 비교했고, RDB·AOF 파일을 서로 바꿔 읽기와 복제 양방향 연결도 확인했습니다.

## 동작 방식

### 명령 실행

접속을 받고, 요청을 읽고, 명령을 실행하고, 응답을 쓰는 일을 스레드 하나가 합니다. 데이터를 만지는 스레드가 하나라서 락이 없습니다. 대신 `KEYS` 처럼 오래 걸리는 명령이 들어오면 다른 접속도 같이 기다립니다.

처음에는 접속마다 가상 스레드를 두고 실행만 한 스레드에서 했습니다. 명령 하나마다 두 스레드를 오가는 비용이 커서 Redis 처럼 이벤트 루프 하나로 바꿨고, `SET` 처리량이 초당 5.8만에서 9.4만으로 올랐습니다.

코드: [CommandLoop](src/main/java/glassredis/server/CommandLoop.java), [Networking](src/main/java/glassredis/server/Networking.java)

### 키 만료

만료된 키는 명령이 그 키를 읽으려고 할 때, 또는 100ms 마다 도는 작업이 그 키를 뽑았을 때 지워집니다. 읽을 때 만료 시각을 먼저 확인하므로, 아직 안 지워진 키라도 만료된 값이 보이지는 않습니다.

주기 작업은 한 번에 20개쯤 뽑아 보고, 그중 10% 넘게 만료됐으면 더 남았다고 보고 다시 뽑습니다. 명령을 실행하는 스레드에서 같이 돌기 때문에 25ms 정도가 지나면 멈추고 다음 차례로 넘깁니다.

코드: [ActiveExpireCycle](src/main/java/glassredis/store/ActiveExpireCycle.java)

### 저장

AOF 는 데이터를 바꾼 명령을 파일에 이어 쓰고, RDB 는 그 순간의 데이터를 통째로 저장합니다.

Redis 와 가장 크게 다른 곳이 여기입니다. Redis 는 `BGSAVE` 때 `fork` 로 프로세스를 복제해서 자식이 저장하는데, JVM 에서는 `fork` 를 쓸 수 없습니다. 그래서 데이터를 바이트로 바꾸는 동안 명령 실행을 멈추고, 파일에 쓰는 일만 다른 스레드로 넘깁니다. 키 26만 개일 때 Redis 는 1ms, 이 서버는 수십 ms 멈췄습니다. 키가 많아지면 더 길어집니다.

코드: [Snapshot](src/main/java/glassredis/persistence/Snapshot.java), [AppendOnlyLog](src/main/java/glassredis/persistence/AppendOnlyLog.java)

### 복제

마스터는 데이터를 바꾼 명령을 레플리카에 보내면서 최근 것을 1MB 까지 남겨 둡니다. 레플리카가 끊겼다가 돌아오면 어디까지 받았는지 알려 주고, 그 뒤가 아직 남아 있으면 이어서 보냅니다. 없으면 RDB 로 처음부터 다시 맞춥니다.

코드: [MasterSide](src/main/java/glassredis/replication/MasterSide.java), [ReplicaSide](src/main/java/glassredis/replication/ReplicaSide.java)

## 처리량

`redis-benchmark` 로 잰 초당 요청 수.

| | Redis 7.2.4 | glass-redis |
|---|---:|---:|
| `SET` | 9.7만 | 9.4만 |
| `GET` | 9.0만 | 9.1만 |
| `SET` 파이프라인 16 | 109.1만 | 106.8만 |
| `GET` 파이프라인 16 | 114.5만 | 115.4만 |
| `SET` 파이프라인 16, AOF everysec | 71.3만 | 70.3만 |

i5-1240P 에서 서버와 벤치마크를 각각 Docker `--cpus 2` 로 띄우고 대시보드는 끈 상태로,<br>
예열 1회를 빼고 3회의 중앙값으로 측정. `bash bench/bench.sh` 로 다시 잴 수 있습니다.

## 옵션

대시보드 옵션을 빼면 이름은 Redis 설정과 동일. `docker run` 에서는 이미지 이름 뒤에, Gradle 에서는 `--args` 안에 적습니다.

```bash
docker run -p 6380:6380 -p 8080:8080 -v glass-data:/data glass-redis --appendonly yes
./gradlew run --args="--port 6381 --dashboard-port 8081 --replicaof 127.0.0.1 6380"
```

<details>
<summary>전체 옵션</summary>

- 서버: `--port` `--bind` `--dir` `--dashboard-port` `--dashboard-bind` `--no-dashboard` `--shutdown-timeout`
- AOF: `--appendonly` `--appendfsync` `--auto-aof-rewrite-percentage` `--auto-aof-rewrite-min-size` `--aof-use-rdb-preamble`
- RDB: `--save` `--dbfilename` `--stop-writes-on-bgsave-error`
- 복제: `--replicaof` `--replica-read-only` `--repl-diskless-sync` `--repl-diskless-sync-delay` `--repl-backlog-size` `--repl-backlog-ttl` `--repl-ping-replica-period` `--repl-timeout` `--client-output-buffer-limit` `--replica-ignore-disk-write-errors`

</details>

## 라이선스

MIT
