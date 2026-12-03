-- Beautica — статистика за день: нові користувачі та нові записи
-- ТІЛЬКИ ЧИТАННЯ: лише SELECT, нічого не змінює. PII: нема (тільки кількості).
-- Запуск: Railway → production → Postgres → Data → вставити ЦІЛКОМ → Run. Один запит.
-- Налаштування: рядок params (day, excluded_emails — ті самі службові акаунти, що в tester-activity.sql).
-- Визначення: день — за київським часом [00:00; 24:00), за created_at.
--   APP = клієнт записався в застосунку; LINK = гість за посиланням (сайт /book/{slug});
--   STAFF = запис вручну (незалежний майстер або власник/адмін салону; created_by_user_id).
--   Рахуються ВСІ статуси (і вже скасовані — окремий рядок 13). 1 запис = 1 послуга.
--   Review-акаунти (is_review_account) і записи з їхньою участю не рахуються (REL-28, B590).
-- Перевірка: рядок 7 = 8 + 9 + 10; рядок 10 = 11 + 12.
WITH params AS (
  SELECT DATE '2026-11-28' AS day,
         ARRAY['beautica.ua+master1@gmail.com','beautica.ua+master2@gmail.com',
               'beautica.ua+master3@gmail.com','beautica.ua+master4@gmail.com',
               'loboykaandrew@gmail.com']::text[] AS excluded_emails
),
win AS (
  SELECT (p.day::timestamp AT TIME ZONE 'Europe/Kyiv') AS t_from,
         ((p.day + 1)::timestamp AT TIME ZONE 'Europe/Kyiv') AS t_to,
         p.excluded_emails
  FROM params p
),
rv_masters AS (  -- B590/REL-28: майстри review-акаунтів (власний користувач або власник салону позначені is_review_account)
  SELECT fm.id FROM masters fm WHERE fm.user_id IN (SELECT fu.id FROM users fu WHERE fu.is_review_account)
  UNION SELECT sm.id FROM masters sm JOIN salons fs ON fs.id = sm.salon_id
  WHERE fs.owner_id IN (SELECT fo.id FROM users fo WHERE fo.is_review_account)
),
excl AS (  -- службові email + review-акаунти та їхні майстри (REL-28)
  SELECT u.id FROM users u, win w
  WHERE lower(u.email) = ANY (SELECT lower(e) FROM unnest(w.excluded_emails) e)
     OR u.is_review_account
     OR EXISTS (SELECT 1 FROM masters rm WHERE rm.user_id = u.id AND rm.id IN (SELECT id FROM rv_masters))
),
new_users AS (
  SELECT u.role FROM users u, win w
  WHERE u.created_at >= w.t_from AND u.created_at < w.t_to
    AND NOT EXISTS (SELECT 1 FROM excl x WHERE x.id = u.id)
),
new_bookings AS (
  SELECT b.booking_source, b.status, cu.role AS creator_role
  FROM bookings b
  CROSS JOIN win w
  LEFT JOIN users cu ON cu.id = b.created_by_user_id
  WHERE b.created_at >= w.t_from AND b.created_at < w.t_to
    AND NOT EXISTS (SELECT 1 FROM excl x WHERE x.id = b.client_id OR x.id = b.created_by_user_id)
    AND b.master_id NOT IN (SELECT id FROM rv_masters)
)
SELECT r.n AS "№", r.metric AS "Показник", r.cnt AS "Кількість"
FROM (
  SELECT 1, 'Нових користувачів — усього', count(*) FROM new_users
  UNION ALL SELECT 2, '  клієнтів (CLIENT)',                count(*) FROM new_users WHERE role = 'CLIENT'
  UNION ALL SELECT 3, '  незалежних майстрів (INDEPENDENT_MASTER)', count(*) FROM new_users WHERE role = 'INDEPENDENT_MASTER'
  UNION ALL SELECT 4, '  власників салонів (SALON_OWNER)',  count(*) FROM new_users WHERE role = 'SALON_OWNER'
  UNION ALL SELECT 5, '  запрошених адмінів (SALON_ADMIN)', count(*) FROM new_users WHERE role = 'SALON_ADMIN'
  UNION ALL SELECT 6, '  запрошених майстрів салону (SALON_MASTER)', count(*) FROM new_users WHERE role = 'SALON_MASTER'
  UNION ALL SELECT 7, 'Нових записів — усього',             count(*) FROM new_bookings
  UNION ALL SELECT 8, '  у застосунку клієнтом (APP)',       count(*) FROM new_bookings WHERE booking_source = 'APP'
  UNION ALL SELECT 9, '  за посиланням, гість (LINK)',       count(*) FROM new_bookings WHERE booking_source = 'LINK'
  UNION ALL SELECT 10,'  вручну майстром/салоном (STAFF)',   count(*) FROM new_bookings WHERE booking_source = 'STAFF'
  UNION ALL SELECT 11,'    з них створив незалежний майстер', count(*) FROM new_bookings WHERE booking_source = 'STAFF' AND creator_role = 'INDEPENDENT_MASTER'
  UNION ALL SELECT 12,'    з них створив власник/адмін салону', count(*) FROM new_bookings WHERE booking_source = 'STAFF' AND creator_role IN ('SALON_OWNER','SALON_ADMIN')
  UNION ALL SELECT 13,'  з нових записів уже скасовано (CANCELLED)', count(*) FROM new_bookings WHERE status = 'CANCELLED'
) AS r(n, metric, cnt)
ORDER BY r.n;
