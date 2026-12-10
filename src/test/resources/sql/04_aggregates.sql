create table sales (region text, product text, qty int, price numeric(8,2), day date);
insert into sales values
 ('north', 'apple', 10, 1.20, '2024-01-01'), ('north', 'pear', 5, 2.00, '2024-01-02'),
 ('south', 'apple', 7, 1.10, '2024-01-01'), ('south', 'apple', 3, 1.15, '2024-01-03'),
 ('east', 'kiwi', null, 3.00, '2024-01-02'), ('north', 'apple', 1, 1.25, '2024-01-05');
select region, count(*), sum(qty), avg(qty), min(price), max(price) from sales group by region order by region;
select region, product, sum(qty * price) as revenue from sales group by region, product order by revenue desc nulls last, region;
select region, count(*) from sales group by region having count(*) > 1 order by 1;
select product, count(distinct region) from sales group by product order by product;
select count(*) from sales where qty > 100;
select sum(qty), avg(qty), max(qty) from sales where qty > 100;
select string_agg(product, ',') from (select distinct product from sales order by product) s;
select bool_and(qty > 0), bool_or(qty > 8), every(price > 1) from sales;
select region, sum(qty) from sales group by 1 order by 2 desc nulls last;
select day, count(*) from sales group by day order by day;
select extract(year from day) as y, count(*) from sales group by extract(year from day);
select region, qty from sales group by region;
select sum(qty) from sales group by region having region > 'm' order by 1;
select avg(price)::numeric(10,3), sum(price), avg(1.0 * qty) from sales;
select count(*) filter_me from sales;
select distinct region from sales order by region;
select distinct region, product from sales order by 1, 2;
create table ag (g text, n int, s text);
insert into ag values ('a', 3, 'x'), ('a', 1, 'y'), ('b', 2, 'z'), ('a', 2, null), ('b', null, 'w'), ('b', 5, 'v');
select g, string_agg(s, ',' order by s) from ag group by g order by g;
select g, string_agg(s, '-' order by n desc nulls last, s) from ag group by g order by g;
select string_agg(distinct g, '|' order by g desc) from ag;
select count(*) filter (where n > 1), count(n) filter (where g = 'a'), sum(n) filter (where s is not null) from ag;
select g, count(*) filter (where s like '%') as c, max(n) filter (where n < 5) from ag group by g order by g;
select lower('X') filter (where true);
select string_agg(s, ',' order by n) from ag where g = 'none';
