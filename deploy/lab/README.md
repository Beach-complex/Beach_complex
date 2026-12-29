# Beach Complex 예약 이벤트 실험실

예약 생성·취소 요청이 PostgreSQL에 커밋된 뒤 Kafka와 RabbitMQ를 거쳐 Redis의 일별 집계에 반영되는 과정을 봅니다. 실제 인증과 예약 API를 사용하며, 인증 메일은 로컬 Mailpit에만 도착합니다.

[부하 실습과 측정 결과](LOAD.md) · [구버전 201회 실측](benchmarks/latency.csv) · [단계별 원자료](benchmarks/pipeline.csv)

## 1. 처음 실행하기

저장소 루트에서 실행합니다. Bash, Docker Engine과 Compose V2 이상, OpenSSL, Python 3.9 이상이 필요합니다. Java 21 빌드는 Docker 안에서 진행하며 Python 외부 패키지는 사용하지 않습니다. Linux amd64에서 확인했습니다.

```bash
./lab verify
```

처음에는 이미지와 Gradle 의존성을 받습니다. 실행이 끝나면 회원가입, 이메일 인증, 로그인, 미인증 예약 거절(401), 중복 거절(409), 예약·취소의 Redis 반영, Prometheus 수집, 경보 규칙 4개, 지연 시간 계산 규칙 4개와 Grafana 패널 14개의 쿼리 확인 결과를 출력합니다. `./lab check`로 검증만 반복할 수 있습니다.

| 열어볼 곳 | 확인할 내용 |
| --- | --- |
| [Grafana](http://127.0.0.1:13000/d/beach-reservations) | 예약·취소 p50·p95·p99, 발행 대기, 워커 처리, 재시도와 실패 큐. 읽기 전용으로 바로 열립니다. |
| [Swagger UI](http://127.0.0.1:18080/swagger-ui.html) | 기존 API와 `GET /api/beaches/{beachId}/reservation-count` |
| [Mailpit](http://127.0.0.1:18025) | 이메일 인증 링크. 직접 가입해도 여기서 인증할 수 있습니다. |
| [RabbitMQ](http://127.0.0.1:15673) | Queues and Streams에서 작업 큐와 실패 큐(DLQ)를 확인합니다. |
| [Prometheus](http://127.0.0.1:19090/targets) | Spring Boot와 RabbitMQ 수집 상태. 기본 간격은 5초입니다. |
| [경보](http://127.0.0.1:19090/alerts) | 발행 정체, RabbitMQ 전달 재시도, 집계 재처리, 실패 큐 적재를 확인합니다. 외부로 알림을 전송하지 않습니다. |
| [Actuator](http://127.0.0.1:18081/actuator/health) | 앱·DB·Redis·RabbitMQ·SMTP 상태. Kafka는 발행 대기와 재시도 지표로 확인합니다. |

첫 실행 때 `deploy/lab/.env.lab.local`에 무작위 키와 암호를 생성합니다. RabbitMQ는 사용자 `beach`와 `LAB_RABBIT_PASSWORD`, Grafana 관리 계정은 `admin`과 `LAB_GRAFANA_PASSWORD`를 사용합니다. 이 파일은 Git에서 제외되며 볼륨을 유지할 때 함께 보관해야 합니다. 포트가 겹치면 같은 셸에서 `export LAB_API_PORT=38080`처럼 설정한 뒤 다시 실행하세요. 다른 포트 이름은 [Compose 설정](compose.yml)에 있습니다.

## 2. 이벤트와 집계 관찰하기

```mermaid
flowchart LR
    Client[예약 생성·취소] --> API[Spring Boot]
    API --> PG[(PostgreSQL / PostGIS)]
    PG -->|동일 트랜잭션| O[lab.pending_counts]
    O -->|발행 확인 후 삭제| K[Kafka · 3 partitions]
    K -->|전달 확인 후 offset 커밋| Q[RabbitMQ]
    Q --> W[예약 집계 워커]
    W -->|최신 revision만 저장| R[(Redis)]
    Q -->|처리 불가| D[DLQ]
    Read[일별 예약 수 조회] --> R
    Read -. 키 없음 또는 연결 장애 .-> PG
```

한 터미널에서 `./lab events`로 Kafka의 보존 중인 기록과 새 메시지를 봅니다. 다른 터미널에서 아래 명령을 실행합니다.

```bash
./lab check
./lab burst
./lab replay
./lab status
```

- `check`는 해운대의 예약 수가 1 증가했다가 취소 후 원래 값으로 돌아오는지 검사합니다. 출력된 집계 URL을 브라우저로 열면 됩니다.
- `burst`는 송정의 같은 방문일에 8개 클라이언트로 24건을 예약한 뒤 취소합니다. 최종 수가 같아도 `revision`은 48 증가해야 합니다.
- `replay`는 DB에 보관한 해변·날짜별 최신 집계를 다시 발행합니다. Redis가 비어 있으면 복구하고, 이미 같은 버전이면 Grafana의 중복·이전 버전 수만 증가합니다. 실패 큐는 그대로 보존됩니다.

```bash
# 세 단계의 상태를 각각 확인합니다.
./lab compose exec postgres psql -U beach -d beach_lab -c 'TABLE lab.pending_counts; TABLE lab.daily_counts;'
./lab compose exec kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server kafka:9092 --describe --group beach-projection-bridge-v1
./lab compose exec redis redis-cli --scan --pattern 'beach:reservations:v1:*'
```

### 처리량과 정합성 측정

```bash
./lab train --shape hot --users 4       # 지연 목표를 지키는 동시 요청 수 찾기
./lab stress --count 600 --workers 24   # 예약 600건과 취소 600건
./lab audit                             # 현재 예약 원본, 일별 집계, Redis와 큐 확인
./lab audit --history                   # Kafka 최초 버전부터 전수 검사
```

각 실험은 한 번에 하나씩 실행합니다. 측정 중에는 직접 예약하거나 메시지를 재발행하지 마세요. `train`과 `stress`는 결과를 Git에서 제외한 `.lab/reports/`에 저장합니다. [실습 가이드](LOAD.md)에서 측정 방식과 장애별 판정 기준을 확인할 수 있습니다.

기본 실행은 예약과 취소 각 1회입니다. `--repeat`으로 반복 횟수를 지정하면 2회부터 예열 1회가 추가됩니다. 요청 단위 HTTP 시간과 회차 단위 Redis 반영·처리 완료 대기를 구분해 p50·p95·p99와 최댓값을 표시합니다. `./lab kube stress`에서도 반복 측정할 수 있습니다. `./lab report`에 같은 조건으로 끝낸 반복 실험의 요약 JSON들을 전달하면 원자료에서 백분위를 다시 계산합니다.

Grafana의 예약·취소 패널은 최근 1분간 성공한 요청의 **서버 처리 시간**을 보여줍니다. [Prometheus 규칙](monitoring/latency.yml)이 각 Pod의 히스토그램 증가량을 구간별로 합산합니다. 오른쪽 축은 추정 요청 수입니다. 트래픽이 없으면 그래프가 비고, p95는 20건, p99는 100건 이상일 때 나타납니다. `stress`는 클라이언트에서 요청별 시간을 직접 재므로 두 값은 차이가 날 수 있습니다.

### 집계 API

`GET /api/beaches/{beachId}/reservation-count?date=YYYY-MM-DD`는 한국 방문일 기준으로 확정된 예약 수만 반환합니다. 예약 입력은 기존과 동일한 UTC입니다. 예를 들어 `2030-06-01T16:05:00Z` 예약은 한국에서 6월 2일 집계에 들어갑니다.

```json
{
  "beachId": "c44726da-8e80-4437-82b9-607d558f34fc",
  "visitDate": "2030-06-02",
  "revision": 2,
  "confirmed": 0,
  "source": "REDIS"
}
```

실제 UUID는 [해수욕장 목록](http://127.0.0.1:18080/api/beaches)에서 확인합니다. 키가 없거나 Redis 연결이 끊기면 `source`는 `POSTGRES`입니다. 첫 예약 전에는 버전과 수가 모두 0입니다. 비동기 처리 중에는 Redis에 이전 버전이 잠시 남을 수 있으므로 예약 성공 여부는 예약 API의 응답으로 판단합니다.

## 3. 장애 실험

`./lab drill`은 실행 중인 **실험용 Compose**의 서비스를 하나씩 중단합니다. 동시에 다른 실험을 돌리지 마세요. 광안리에서 예약·취소를 처리하며 각 단계의 지표와 복구 후 실제 값을 확인합니다. 중간에 취소해 서비스가 내려가 있으면 `./lab up`으로 복구합니다.

| 중단한 서비스 | 관찰할 동작 |
| --- | --- |
| Kafka | 예약은 그대로 저장되고 `lab.pending_counts`에 남습니다. 확인이 안 된 메시지는 20초 선점 기간이 지나면 다시 발행합니다. |
| RabbitMQ | 라우팅과 발행 확인이 끝날 때까지 한 번에 읽은 Kafka 레코드 묶음 전체의 커밋을 보류합니다. 복구 후 취소가 반영됩니다. |
| Redis | 조회는 DB로 우회하고 Resilience4j가 반복되는 읽기 실패를 차단합니다. 워커는 1·2·4초 간격으로 재시도하며 유효한 메시지는 다시 큐로 돌려보냅니다. |

부하 중에 한 서비스만 중단하려면 `./lab stress --shape spread --workers 32 --count 1200 --fault kafka`를 사용합니다. `--fault`는 `kafka`, `rabbitmq`, `redis` 중 하나이며 Compose에서만 동작합니다.

잘못된 메시지의 격리를 직접 보려면 아래 명령을 한 번 실행합니다. 의도적으로 실패한 한 건이 `beach.reservations.project.v1.dlq`에 남아 경보가 켜지고 `audit`이 실패합니다. 해당 기록은 Kafka에도 보존됩니다.

```bash
printf '%s\n' '{"unexpected":true}' | ./lab compose exec -T kafka \
  /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server kafka:9092 --topic beach.reservations.daily.v1
./lab compose exec rabbitmq rabbitmqctl -q list_queues name messages
```

## 4. Kubernetes에서 실행하기

Docker 외에 `kind`와 `kubectl`이 PATH 또는 저장소의 `.lab/bin/`에 있어야 합니다. kind 0.30.0, kubectl 1.34.0, `kindest/node:v1.34.0`으로 검증했습니다. Compose와 별도 데이터 볼륨을 쓰며 이미지 사본과 노드 저장 공간이 추가로 필요합니다.

```bash
./lab kube up          # 전용 kind 클러스터 생성, 이미지 적재, Kustomize 배포
./lab kube check       # 필요한 포트만 잠깐 연결해 동일한 검증 실행
./lab kube scale 3     # 앱 Pod 3개로 확대
./lab kube burst       # 다중 워커에서 예약 24건 생성·취소
./lab kube stress --users 4 --workers 24 --count 1200 --shape spread
./lab kube status      # Pod, Service, PVC 상태
./lab kube forward     # 브라우저 접속용 포트 연결. Ctrl+C로 해제
```

`forward` 중에는 [API](http://127.0.0.1:28080/swagger-ui.html) · [Grafana](http://127.0.0.1:23000/d/beach-reservations) · [Mailpit](http://127.0.0.1:28025) · [RabbitMQ](http://127.0.0.1:25673) · [Prometheus](http://127.0.0.1:29090/targets)를 열 수 있습니다. `check`, `burst`, `stress`를 다시 실행할 때는 먼저 `forward`를 종료하세요.

`kube stress`는 각 앱 Pod에 별도 포트를 열고 워커를 순환 배정합니다. Pod 3개일 때 API와 관리용으로 28080~28085를, Mailpit에 28025를 사용합니다. 클러스터 외부의 포트 포워딩 비용도 측정에 들어갑니다.

기본 kubeconfig를 바꾸지 않고 `.lab/kubeconfig`만 사용합니다. 같은 이름의 다른 클러스터는 노드 ID가 일치하지 않으면 건드리지 않습니다. PostgreSQL·Kafka·RabbitMQ·Redis는 각각 StatefulSet과 PVC를 사용합니다. Prometheus는 headless Service의 DNS로 앱 Pod별 지표를 수집합니다.

```bash
# 3개 파티션이 Pod에 어떻게 나뉘었는지 확인합니다.
kubectl --kubeconfig .lab/kubeconfig -n beach-lab logs -l app=beach-api \
  -c app --prefix --tail=200 | grep 'partitions assigned'
```

## 5. 종료와 초기화

| 명령 | 영향 |
| --- | --- |
| `./lab down` | Compose 컨테이너를 내리고 DB·브로커·Redis·Prometheus 볼륨과 로컬 키는 보관합니다. |
| `./lab reset --yes` | Compose 컨테이너와 실험용 볼륨을 삭제합니다. 생성한 로컬 키 파일은 남습니다. |
| `./lab kube down` | 이 작업 폴더가 만든 kind 클러스터와 그 안의 PVC 데이터를 함께 삭제합니다. |

두 환경 모두 단일 노드 실습용입니다. 외부 공개나 운영 데이터 연결을 전제로 하지 않습니다. 테스트 계정과 집계 이력은 실험 DB에 남고, Mailpit의 메일은 임시 저장됩니다. 실험용 API 포트와 관리 화면은 루프백에만 엽니다. 외부 혼잡도 갱신, FCM과 기존 푸시 Outbox 폴링은 실험 프로필에서 끕니다.

### 문제가 생겼을 때

- 기동 중 멈추면 `./lab status`로 상태를 확인한 다음 `./lab logs app` 또는 `./lab logs kafka`로 해당 로그를 봅니다.
- 예약 API가 성공했는데 값이 그대로라면 대시보드의 발행 대기, Kafka 소비 지연, RabbitMQ 작업 대기와 실패 큐를 순서대로 봅니다. Redis 데이터를 잃었다면 `./lab replay`로 다시 채웁니다.
- DB 볼륨을 남긴 채 키 파일을 잃으면 자동 생성한 새 암호로 이전 DB에 접근할 수 없습니다. 원래 키 파일을 복원하세요. 기존 실험 데이터가 필요 없는 경우에만 위의 초기화 명령을 사용합니다.
- Kubernetes 명령이 포트 충돌로 실패하면 실행 중인 `./lab kube forward`를 먼저 종료합니다. Pod 로그는 `kubectl --kubeconfig .lab/kubeconfig -n beach-lab logs deployment/app -c app`으로 확인할 수 있습니다.

## 6. 코드와 테스트

- [전용 Flyway 마이그레이션](../../src/lab/resources/db/lab/V16__reservation_count_outbox.sql)이 예약 변경과 집계·발행 대기를 한 트랜잭션에 기록합니다. `beach_lab` DB에만 적용됩니다.
- [발행기](../../src/lab/java/com/beachcheck/lab/ReservationOutbox.java)는 `SKIP LOCKED`로 최대 64건을 선점한 뒤 DB 잠금을 풀고 Kafka 확인을 기다립니다. 확인된 버전만 삭제합니다. [대기 시간 기록](../../src/lab/resources/db/lab/V17__track_snapshot_wait.sql)은 재시도 때도 최초 대기 시각을 유지합니다. 토픽은 `beach.reservations.daily.v1`입니다.
- [Kafka 소비자](../../src/lab/java/com/beachcheck/lab/LabMessaging.java)는 RabbitMQ의 지속성 큐 `beach.reservations.project.v1`에 전달합니다. 한 번에 최대 64건을 같은 채널로 보내며 한 건이라도 확인이 안 되면 묶음을 재처리할 수 있습니다. [그룹 지연 수집기](../../src/lab/java/com/beachcheck/lab/KafkaGroupLag.java)가 각 파티션에서 커밋되지 않은 건수를 확인합니다.
- [Redis 워커](../../src/lab/java/com/beachcheck/lab/ReservationProjection.java)는 증감량 대신 전체 집계를 받고, Lua로 버전을 비교해 중복·역순 적용을 막습니다. 메시지에는 해변 ID, 방문일, 버전, 수량만 포함합니다.
- [Redis 장애 처리](../../src/lab/java/com/beachcheck/lab/RedisResilience.java)는 사용자 조회용 회로 차단기와 집계 워커의 재시도를 분리합니다. 잘못된 메시지 형식은 바로 격리합니다.

JDK 21과 Docker가 있으면 아래 명령으로 기존 테스트와 [실험 전용 테스트](../../src/labTest/java/com/beachcheck/lab)를 함께 실행할 수 있습니다.

```bash
./gradlew check labTest bootJar labJar
python3 -B -m unittest discover -s deploy/lab/scripts
docker run --rm --entrypoint /bin/promtool \
  -v "$PWD/deploy/lab/monitoring:/etc/prometheus:ro" -w /etc/prometheus \
  prom/prometheus:v3.5.0 test rules alerts.test.yml latency.test.yml
```

실험 코드와 의존성은 별도 Gradle 소스 세트에 있습니다. `build/libs/beach-infra-lab.jar`는 실험 프로필로 실행하고, 일반 `bootJar`에는 Kafka·RabbitMQ 클라이언트, Resilience4j 회로 차단기와 실험용 마이그레이션이 들어가지 않습니다. [환경 설정](../../src/lab/resources/application-lab.yml) · [Compose](compose.yml) · [Kustomize](kustomization.yaml)
