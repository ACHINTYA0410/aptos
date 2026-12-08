-- Fulfilment locations: warehouses and stores.
CREATE TABLE nodes (
    id   text PRIMARY KEY,
    type text NOT NULL CHECK (type IN ('WAREHOUSE', 'STORE')),
    name text NOT NULL,
    lat  double precision NOT NULL CHECK (lat BETWEEN -90 AND 90),
    lon  double precision NOT NULL CHECK (lon BETWEEN -180 AND 180)
);

-- One row per (node, sku). Every unit is in exactly one bucket: available, reserved or sold.
-- These CHECKs are the last line of defence: Postgres refuses any write that would
-- oversell or lose a unit, even if the application has a bug.
CREATE TABLE stock (
    node_id      text NOT NULL REFERENCES nodes (id),
    sku          text NOT NULL,
    initial      integer NOT NULL CHECK (initial >= 0),
    available    integer NOT NULL,
    reserved     integer NOT NULL,
    sold         integer NOT NULL,
    safety_stock integer NOT NULL CHECK (safety_stock >= 0),
    PRIMARY KEY (node_id, sku),
    CONSTRAINT stock_units_conserved CHECK (available + reserved + sold = initial),
    CONSTRAINT stock_non_negative    CHECK (reserved >= 0 AND sold >= 0),
    CONSTRAINT stock_safety_kept     CHECK (available >= safety_stock)
);
-- The PK index serves lookups by node; allocation looks up "which nodes carry this sku".
CREATE INDEX stock_sku_idx ON stock (sku);

-- A cart hold. Holds live on specific (node, sku) rows (see reservation_lines).
CREATE TABLE reservations (
    id           uuid PRIMARY KEY,
    status       text NOT NULL CHECK (status IN ('HELD', 'CHECKING_OUT', 'CONSUMED', 'EXPIRED', 'RELEASED')),
    expires_at   timestamptz NOT NULL,
    customer_lat double precision NOT NULL,
    customer_lon double precision NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now()
);
-- The sweeper only ever looks for HELD rows past expires_at; a partial index keeps that cheap.
CREATE INDEX reservations_held_expiry_idx ON reservations (expires_at) WHERE status = 'HELD';

-- Exactly which units a reservation holds, and where. Releasing or selling a hold moves
-- precisely these quantities, nothing recomputed.
CREATE TABLE reservation_lines (
    reservation_id uuid    NOT NULL REFERENCES reservations (id),
    node_id        text    NOT NULL,
    sku            text    NOT NULL,
    qty            integer NOT NULL CHECK (qty > 0),
    PRIMARY KEY (reservation_id, node_id, sku),
    FOREIGN KEY (node_id, sku) REFERENCES stock (node_id, sku)
);

-- One checkout saga. UNIQUE reservation_id: a reservation can be bought at most once.
CREATE TABLE orders (
    id             uuid PRIMARY KEY,
    reservation_id uuid NOT NULL UNIQUE REFERENCES reservations (id),
    state          text NOT NULL CHECK (state IN (
                       'PENDING', 'RESERVATION_CONFIRMED', 'PAYMENT_PENDING', 'PAID', 'ALLOCATED', 'CONFIRMED',
                       'PAYMENT_DECLINED', 'PAYMENT_UNKNOWN', 'FAILED')),
    payment_ref    text,
    lease_owner    text,
    lease_until    timestamptz,
    attempts       integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    deadline_at    timestamptz,
    last_error     text,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now()
);
-- The recovery worker scans unfinished sagas whose lease has run out.
CREATE INDEX orders_unfinished_lease_idx ON orders (lease_until)
    WHERE state NOT IN ('CONFIRMED', 'PAYMENT_DECLINED', 'FAILED');

-- Append-only audit trail of saga transitions, written in the same transaction as the state change.
CREATE TABLE order_events (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id   uuid NOT NULL REFERENCES orders (id),
    from_state text,
    to_state   text NOT NULL,
    at         timestamptz NOT NULL DEFAULT now(),
    detail     text
);
CREATE INDEX order_events_order_idx ON order_events (order_id, id);

-- What ships from where. One shipment per (order, node).
CREATE TABLE shipments (
    id       uuid PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES orders (id),
    node_id  text NOT NULL REFERENCES nodes (id),
    UNIQUE (order_id, node_id)
);

CREATE TABLE shipment_lines (
    shipment_id uuid    NOT NULL REFERENCES shipments (id),
    sku         text    NOT NULL,
    qty         integer NOT NULL CHECK (qty > 0),
    PRIMARY KEY (shipment_id, sku)
);

-- One row per Idempotency-Key. response_body is bytea so a replay is byte-identical.
CREATE TABLE idempotency_keys (
    key           text PRIMARY KEY,
    endpoint      text NOT NULL,
    request_hash  text NOT NULL,
    status        text NOT NULL CHECK (status IN ('IN_PROGRESS', 'COMPLETED')),
    lease_until   timestamptz,
    response_code integer,
    response_body bytea,
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now(),
    -- A COMPLETED row always carries a response; an IN_PROGRESS row never does.
    CONSTRAINT idempotency_response_iff_completed CHECK (
        (status = 'COMPLETED') = (response_code IS NOT NULL AND response_body IS NOT NULL))
);

-- A stored response is written once and never overwritten, enforced by the database.
CREATE FUNCTION idempotency_keys_freeze_completed() RETURNS trigger AS $$
BEGIN
    IF OLD.status = 'COMPLETED' THEN
        RAISE EXCEPTION 'idempotency key % is COMPLETED and cannot be changed', OLD.key;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER idempotency_keys_freeze_completed
    BEFORE UPDATE ON idempotency_keys
    FOR EACH ROW EXECUTE FUNCTION idempotency_keys_freeze_completed();
