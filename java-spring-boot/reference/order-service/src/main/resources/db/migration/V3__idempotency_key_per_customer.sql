-- Idempotency keys belong to one customer: the same key from another customer of the tenant is a
-- different request, never a replay of someone else's order. Existing keys take the customer of
-- the order they produced, so the migration succeeds on a populated table.
--
-- Deploy: stop every instance of the previous version before this migration runs. The previous
-- version does not set customer_id and replays keys across customers (the defect this fixes), so
-- it must not run against this schema: no rolling deploy, and no application-only rollback after
-- V3 (fix forward instead).
alter table idempotency_keys add column customer_id varchar(64);
update idempotency_keys k set customer_id = o.customer_id from orders o where o.id = k.order_id;
alter table idempotency_keys alter column customer_id set not null;
alter table idempotency_keys drop constraint idempotency_keys_tenant_id_idem_key_key;
alter table idempotency_keys
    add constraint idempotency_keys_tenant_customer_key unique (tenant_id, customer_id, idem_key);
