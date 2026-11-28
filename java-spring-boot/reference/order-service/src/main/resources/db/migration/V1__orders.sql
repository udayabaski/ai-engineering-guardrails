create table products (
    id uuid primary key,
    tenant_id varchar(64) not null,
    sku varchar(40) not null,
    price numeric(12, 2) not null,
    available integer not null check (available >= 0),
    unique (tenant_id, sku)
);

create table orders (
    id uuid primary key,
    tenant_id varchar(64) not null,
    customer_id varchar(64) not null,
    status varchar(16) not null,
    total numeric(12, 2) not null,
    created_at timestamp with time zone not null,
    version bigint not null
);
create index orders_tenant_customer on orders (tenant_id, customer_id, created_at desc);

create table order_lines (
    id uuid primary key,
    order_id uuid not null references orders (id),
    line_no integer not null,
    sku varchar(40) not null,
    quantity integer not null check (quantity > 0),
    unit_price numeric(12, 2) not null
);
create index order_lines_order on order_lines (order_id);

create table idempotency_keys (
    id uuid primary key,
    tenant_id varchar(64) not null,
    idem_key varchar(100) not null,
    request_hash varchar(64) not null,
    order_id uuid not null references orders (id),
    created_at timestamp with time zone not null,
    unique (tenant_id, idem_key)
);

create table outbox_events (
    id uuid primary key,
    aggregate_id uuid not null,
    type varchar(64) not null,
    payload text not null,
    created_at timestamp with time zone not null,
    published_at timestamp with time zone
);
create index outbox_unpublished on outbox_events (created_at) where published_at is null;

create table payments (
    id uuid primary key,
    tenant_id varchar(64) not null,
    order_id uuid not null references orders (id),
    amount numeric(12, 2) not null,
    received_at timestamp with time zone not null
);

create table processed_messages (
    message_id varchar(100) primary key,
    processed_at timestamp with time zone not null
);
