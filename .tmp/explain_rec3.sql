EXPLAIN ANALYZE
SELECT id, job_name, company, city, district, salary_min, salary_max, salary_desc,
       experience, degree, skill_tags, tags_all, publish_date, crawled_at
FROM job_positions_v2
ORDER BY JSON_OVERLAPS(skill_tags, '["Vue","React"]') DESC, RAND(123)
LIMIT 10;