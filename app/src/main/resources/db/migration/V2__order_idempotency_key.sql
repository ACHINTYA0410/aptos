-- Links each order to the Idempotency-Key that created it. Saga recovery uses this to store
-- the final response for a request whose replica died. UNIQUE: one key, one order.
ALTER TABLE orders ADD COLUMN idempotency_key text NOT NULL UNIQUE REFERENCES idempotency_keys (key);
