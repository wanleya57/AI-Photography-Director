-- CaptureLedger（A08）SQLite/Room 参考 DDL
-- 语义依据：09 号「会话与拍摄事务数据模型」+ 11 号「快门状态与控制权」
-- 关键不变量：
--   1) capture_id 全局唯一，重复 COMMIT 只返回已有状态，不再次调用硬件；
--   2) SUBMIT_INTENT 必须先持久化，才允许调用 Camera2；
--   3) 提交后不保证可取消；结果不明一律 UNKNOWN_OUTCOME，不自动重拍；
--   4) outbox 只保证事件可重投，不保证物理 exactly-once。

PRAGMA journal_mode = WAL;
PRAGMA foreign_keys = ON;

CREATE TABLE IF NOT EXISTS capture_ledger (
    capture_id                    TEXT PRIMARY KEY,
    session_id                    TEXT    NOT NULL,
    plan_id                       TEXT,
    plan_revision                 INTEGER,
    step_id                       TEXT,
    device_id                     TEXT    NOT NULL,
    authority_epoch               INTEGER NOT NULL,
    membership_epoch              INTEGER NOT NULL,
    user_authorization_id         TEXT,
    expected_camera_session_epoch TEXT,
    tx_state                      TEXT    NOT NULL,  -- REQUESTED/PREPARED/READY/COMMIT_SENT/DEVICE_RECEIVED/SUBMIT_INTENT/SUBMITTED/EXPOSURE_STARTED/PERSISTED/FAILED_CONFIRMED/CANCELED_CONFIRMED/UNKNOWN_OUTCOME
    cancellation_state            TEXT    NOT NULL DEFAULT 'NOT_REQUESTED', -- NOT_REQUESTED/REQUESTED/CANCEL_PENDING/CONFIRMED/TOO_LATE
    attempt_count                 INTEGER NOT NULL DEFAULT 0,
    last_event_seq                INTEGER NOT NULL DEFAULT 0,
    sensor_exposure_start_ns      TEXT,
    artifact_id                   TEXT,
    error_code                    TEXT,
    created_at_ns                 TEXT    NOT NULL,
    updated_at_ns                 TEXT    NOT NULL,
    evidence_json                 TEXT
);

CREATE TABLE IF NOT EXISTS capture_event (
    capture_id     TEXT    NOT NULL,
    event_id       TEXT    NOT NULL,
    local_sequence INTEGER NOT NULL,
    tx_state       TEXT    NOT NULL,
    event_time_ns  TEXT    NOT NULL,
    payload_json   TEXT,
    PRIMARY KEY (capture_id, local_sequence),
    FOREIGN KEY (capture_id) REFERENCES capture_ledger(capture_id)
);

CREATE TABLE IF NOT EXISTS outbox (
    message_id      TEXT PRIMARY KEY,
    capture_id      TEXT,
    message_type    TEXT NOT NULL,
    payload_json    TEXT NOT NULL,
    created_at_ns   TEXT NOT NULL,
    attempt         INTEGER NOT NULL DEFAULT 0,
    last_attempt_ns TEXT,
    acked           INTEGER NOT NULL DEFAULT 0
);

CREATE INDEX IF NOT EXISTS idx_ledger_state   ON capture_ledger(tx_state);
CREATE INDEX IF NOT EXISTS idx_outbox_pending ON outbox(acked, created_at_ns);
CREATE INDEX IF NOT EXISTS idx_event_capture  ON capture_event(capture_id, local_sequence);
