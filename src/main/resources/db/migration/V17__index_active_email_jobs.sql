-- 재시도 및 임대 만료 시각은 조회 시점에 검사한다. idx_email_jobs_due도 유지한다.
-- 쓰기 잠금 대기가 길어지면 배포를 중단하고 트래픽이 낮을 때 재시도한다.
SET LOCAL lock_timeout = '5s';

CREATE INDEX idx_email_jobs_active_order
    ON email_jobs (created_at, id)
    WHERE status IN ('PENDING', 'RETRY_WAIT', 'SENDING');
