-- Existing rows get the default, so the migration succeeds on a populated table.
alter table orders add column currency varchar(3) not null default 'EUR';
