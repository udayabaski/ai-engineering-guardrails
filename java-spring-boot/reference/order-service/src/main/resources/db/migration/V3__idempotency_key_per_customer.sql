-- Idempotency keys belong to one customer: the same key from another customer of the tenant is a
-- different request, never a replay of someone else's order.
--
-- Expand step, safe while the previous version still runs (rolling deploy, or an application-only
-- rollback): customer_id stays nullable, so that version's inserts, which do not set it, still
-- succeed. Existing keys take the customer of the order they produced. The contract step, a later
-- migration released once no previous version is running, sets customer_id NOT NULL.
alter table idempotency_keys add column customer_id varchar(64);
update idempotency_keys k set customer_id = o.customer_id from orders o where o.id = k.order_id;
alter table idempotency_keys drop constraint idempotency_keys_tenant_id_idem_key_key;
alter table idempotency_keys
    add constraint idempotency_keys_tenant_customer_key unique (tenant_id, customer_id, idem_key);
