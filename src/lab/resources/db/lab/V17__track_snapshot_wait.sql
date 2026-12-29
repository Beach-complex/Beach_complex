-- A retry moves available_at. Measure the original wait independently of the current lease.
ALTER TABLE lab.pending_counts ADD COLUMN queued_at TIMESTAMPTZ NOT NULL DEFAULT now();
CREATE INDEX pending_counts_oldest ON lab.pending_counts (queued_at);
