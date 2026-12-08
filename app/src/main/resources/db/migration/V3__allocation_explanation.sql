-- Why the allocator chose these nodes (and what the runner-up was), recorded when the hold
-- was placed. Served by GET /orders/{id}/allocation.
ALTER TABLE reservations ADD COLUMN allocation_explanation text;
