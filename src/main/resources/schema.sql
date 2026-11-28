CREATE TABLE IF NOT EXISTS app_user (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    login text NOT NULL UNIQUE,
    password_hash text NOT NULL
);

CREATE TABLE IF NOT EXISTS room (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name text NOT NULL,
    building text NOT NULL,
    capacity integer NOT NULL CHECK (capacity > 0)
);

CREATE TABLE IF NOT EXISTS booking (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES app_user(id) ON DELETE RESTRICT,
    room_id bigint NOT NULL REFERENCES room(id) ON DELETE RESTRICT,
    slot_start timestamp without time zone NOT NULL,
    cancelled_at timestamptz,
    CONSTRAINT ck_booking_slot CHECK (
        EXTRACT(ISODOW FROM slot_start) BETWEEN 1 AND 5
        AND EXTRACT(HOUR FROM slot_start) BETWEEN 9 AND 17
        AND slot_start = date_trunc('hour', slot_start)
    )
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_booking_room_slot
    ON booking (room_id, slot_start) WHERE cancelled_at IS NULL;
CREATE UNIQUE INDEX IF NOT EXISTS uq_booking_user_slot
    ON booking (user_id, slot_start) WHERE cancelled_at IS NULL;
CREATE INDEX IF NOT EXISTS ix_booking_user_slot ON booking (user_id, slot_start);
CREATE INDEX IF NOT EXISTS ix_booking_room_id ON booking (room_id);
