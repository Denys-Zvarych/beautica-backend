-- Phase 561 (B561) — «додаткові години» (extra hours): hours ADDED to one date, stored apart from
-- overrides (schedule_exceptions) and weekly templates, so a later override / template / range apply never
-- drops them (SCH-42, SCH-D11). One row per master+date, one mode per row (derived from the child tables is
-- NOT used here: the mode is explicit because an empty set is never stored — no empty rows).
--   INTERVAL       — >=1 schedule_extra_hours_intervals row (windows; breaks are the gaps between them).
--   EXPLICIT_TIMES — >=1 schedule_extra_hours_times row (discrete bookable START times).
-- Times are local Kyiv civil time per local date, exactly like overrides (SCH-08); never cross midnight (SCH-09).
-- New tables only: no lock on a hot table. FK targets / ON DELETE mirror schedule_exceptions.master_id and the
-- staff-booking created_by_user_id (here SET NULL: an extras row outlives the user who keyed it).
-- Lock guard, house pattern (V138/V120): the two FKs below take a brief lock on the parent tables (masters, users)
-- the app reads on every request. Fail fast at 5s instead of queueing behind traffic; statement_timeout bounds the
-- whole migration statement. SET LOCAL: scoped to Flyway's per-migration transaction, never leaks to the pool.
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '1min';

CREATE TABLE schedule_extra_hours (
    id                 UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    master_id          UUID        NOT NULL REFERENCES masters (id) ON DELETE CASCADE,
    date               DATE        NOT NULL,
    mode               VARCHAR(16) NOT NULL,
    created_by_user_id UUID        REFERENCES users (id) ON DELETE SET NULL,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_schedule_extra_hours_mode CHECK (mode IN ('INTERVAL', 'EXPLICIT_TIMES')),
    -- Also the (master_id, date) lookup index of every read path (range reads filter master_id + date BETWEEN).
    CONSTRAINT uq_schedule_extra_hours_master_date UNIQUE (master_id, date)
);

-- created_by_user_id FK index: the ON DELETE SET NULL of a user delete must not seq-scan the table.
CREATE INDEX IF NOT EXISTS idx_schedule_extra_hours_created_by ON schedule_extra_hours (created_by_user_id)
    WHERE created_by_user_id IS NOT NULL;

CREATE TABLE schedule_extra_hours_intervals (
    id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    extra_id   UUID NOT NULL REFERENCES schedule_extra_hours (id) ON DELETE CASCADE,
    start_time TIME NOT NULL,
    end_time   TIME NOT NULL,
    -- SCH-09: a single-calendar-day window, never crosses midnight.
    CONSTRAINT chk_extra_interval_order CHECK (end_time > start_time),
    CONSTRAINT uq_extra_interval_no_dup UNIQUE (extra_id, start_time, end_time)
);

-- No separate extra_id index: uq_extra_interval_no_dup / uq_extra_time lead with extra_id, so the FK's
-- cascade delete and every child read are already served by them (a second index is a wasted write).

CREATE TABLE schedule_extra_hours_times (
    id        UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    extra_id  UUID NOT NULL REFERENCES schedule_extra_hours (id) ON DELETE CASCADE,
    slot_time TIME NOT NULL,
    CONSTRAINT uq_extra_time UNIQUE (extra_id, slot_time)
);

COMMENT ON TABLE schedule_extra_hours IS
    'Phase 561: extra hours added to one master+date, apart from overrides and templates. '
    'Availability of a date = base (override, else template, else none) UNION extras (B562). Empty set = row deleted.';
