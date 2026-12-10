select lower('HeLLo'), upper('HeLLo'), length('héllo'), octet_length('héllo'), reverse('abc'), initcap('hello world foo');
select substr('hello world', 7), substr('hello', 2, 2), substring('hello' from 2 for 3), substring('hello', 0, 3), position('lo' in 'hello'), strpos('hello', 'z');
select trim('  x  ') || '|', ltrim('  x  ') || '|', rtrim('  x  ') || '|', trim(both 'x' from 'xxaxx'), btrim('xyaxy', 'xy');
select replace('hello world', 'o', '0'), split_part('a,b,c', ',', 2), split_part('a,b,c', ',', 5), left('hello', 2), right('hello', 2), left('hello', -2);
select repeat('ab', 3), lpad('5', 3, '0'), rpad('ab', 5, 'xy'), lpad('hello', 2), concat('a', null, 1, true), concat_ws('-', 'a', null, 'b');
select 'abc' like 'a%', 'abc' like '_b_', 'abc' like 'A%', 'abc' ilike 'A%', 'abc' not like '%z%', 'a_c' like 'a\_c', 'abc' like 'a\_c';
select md5('hello'), chr(65), ascii('A'), to_hex(255), starts_with('hello', 'he');
select 'abc' ~ 'b', 'abc' ~ '^b', 'ABC' ~* 'b', 'abc' !~ 'z';
select 'O''Reilly', E'tab\there', $$dollar 'quoted'$$;
