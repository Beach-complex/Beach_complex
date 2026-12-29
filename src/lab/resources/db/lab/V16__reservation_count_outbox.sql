-- This migration belongs only to the disposable lab database.
DO $$
BEGIN
    IF current_database() <> 'beach_lab' THEN
        RAISE EXCEPTION 'The infra lab requires a dedicated beach_lab database';
    END IF;
END $$;

CREATE SCHEMA lab;

CREATE TABLE lab.daily_counts (
    beach_id UUID NOT NULL,
    visit_date DATE NOT NULL,
    revision INTEGER NOT NULL CHECK (revision > 0),
    confirmed INTEGER NOT NULL CHECK (confirmed >= 0),
    PRIMARY KEY (beach_id, visit_date)
);

-- Pending snapshots only. The key is also the idempotency key on replay.
CREATE TABLE lab.pending_counts (
    beach_id UUID NOT NULL,
    visit_date DATE NOT NULL,
    revision INTEGER NOT NULL,
    confirmed INTEGER NOT NULL,
    available_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (beach_id, visit_date, revision)
);
CREATE INDEX pending_counts_due ON lab.pending_counts (available_at);

-- Serialize revisions per beach/day in the same transaction as the reservation.
-- Keep zero-count rows so a later booking never reuses an earlier revision.
CREATE FUNCTION lab.adjust_count(beach UUID, day_kst DATE, delta INTEGER)
RETURNS VOID LANGUAGE plpgsql AS $$
BEGIN
    WITH snapshot AS (
        INSERT INTO lab.daily_counts AS current (beach_id, visit_date, revision, confirmed)
        VALUES (beach, day_kst, 1, greatest(delta, 0))
        ON CONFLICT (beach_id, visit_date) DO UPDATE
        SET confirmed = current.confirmed + delta, revision = current.revision + 1
        RETURNING beach_id, visit_date, revision, confirmed
    )
    INSERT INTO lab.pending_counts (beach_id, visit_date, revision, confirmed)
    SELECT * FROM snapshot;
END $$;

CREATE FUNCTION lab.on_reservation_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    -- A timestamp edit within one Korean day need not emit a spurious cancel/create pair.
    IF TG_OP = 'UPDATE' AND OLD.status = NEW.status AND OLD.beach_id = NEW.beach_id
       AND (OLD.reserved_at AT TIME ZONE 'Asia/Seoul')::date =
           (NEW.reserved_at AT TIME ZONE 'Asia/Seoul')::date THEN
        RETURN NULL;
    END IF;
    IF TG_OP <> 'INSERT' AND OLD.status = 'CONFIRMED' THEN
        PERFORM lab.adjust_count(OLD.beach_id, (OLD.reserved_at AT TIME ZONE 'Asia/Seoul')::date, -1);
    END IF;
    IF TG_OP <> 'DELETE' AND NEW.status = 'CONFIRMED' THEN
        PERFORM lab.adjust_count(NEW.beach_id, (NEW.reserved_at AT TIME ZONE 'Asia/Seoul')::date, 1);
    END IF;
    RETURN NULL;
END $$;

CREATE TRIGGER lab_reservation_change
    AFTER INSERT OR DELETE OR UPDATE OF status, reserved_at, beach_id ON reservations
    FOR EACH ROW EXECUTE FUNCTION lab.on_reservation_change();

INSERT INTO lab.daily_counts (beach_id, visit_date, revision, confirmed)
SELECT beach_id, (reserved_at AT TIME ZONE 'Asia/Seoul')::date, 1, count(*)
FROM reservations WHERE status = 'CONFIRMED' GROUP BY 1, 2;

INSERT INTO lab.pending_counts (beach_id, visit_date, revision, confirmed)
SELECT * FROM lab.daily_counts;
