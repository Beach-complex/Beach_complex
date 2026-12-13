-- 완료 이력을 제외하고 폴링 순서로 탐색한다. 재시도 시각은 조회 시점에 검사한다.
-- 쓰기 잠금 대기가 길어지면 배포를 중단하고 트래픽이 낮을 때 재시도한다.
SET LOCAL lock_timeout = '5s';

CREATE INDEX idx_outbox_events_active_order
    ON outbox_events (created_at, id)
    WHERE status IN ('PENDING', 'FAILED_RETRIABLE');
