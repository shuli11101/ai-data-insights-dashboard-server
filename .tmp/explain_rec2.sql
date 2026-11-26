EXPLAIN ANALYZE
SELECT id, job_name, company, city, district, salary_min, salary_max, salary_desc,
       experience, degree, skill_tags, tags_all, publish_date, crawled_at
FROM job_positions_v2
ORDER BY (SELECT COUNT(*)
          FROM JSON_TABLE(skill_tags, '$[*]' COLUMNS(tag VARCHAR(100) PATH '$')) t
          WHERE LOWER(TRIM(t.tag)) IN ('vue','react')) DESC,
         RAND(123)
LIMIT 10;

EXPLAIN ANALYZE
SELECT id, job_name, company, city, district, salary_min, salary_max, salary_desc,
       experience, degree, skill_tags, tags_all, publish_date, crawled_at
FROM job_positions_v2
ORDER BY RAND(123)
LIMIT 10;