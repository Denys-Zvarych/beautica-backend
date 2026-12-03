-- Beautica — активні тестувальники по днях (закрите тестування)
-- ТІЛЬКИ ЧИТАННЯ. ОДИН запит: вставте файл ЦІЛКОМ у Railway → production → Postgres → Data → Run.
-- params — ті самі значення, що в tester-activity.sql (міняйте в обох файлах).

-- ═══════════════ Запит 2: активні тестувальники по днях (Київ) ═══════════════
-- Для анкети доступу до production: скільки тестувальників щось робили кожного дня.
-- Та сама логіка активності, що й у запиті 1; params — ті самі значення, що вище.
WITH params AS (
  SELECT DATE '2026-11-12' AS test_start,  -- ← поставте дату старту тесту, напр. '2026-11-03'
         ARRAY[
           'oleksandralove86@gmail.com'               -- ← email тестувальників, зареєстрованих ДО старту
         ]::text[] AS extra_emails,
         ARRAY[
           'beautica.ua+master1@gmail.com',                 -- ← email, які НЕ рахувати (свої / службові акаунти)
           'beautica.ua+master2@gmail.com',
           'beautica.ua+master3@gmail.com',
           'beautica.ua+master4@gmail.com',
           'loboykaandrew@gmail.com'
         ]::text[] AS excluded_emails
),
rv_masters AS (  -- B590/REL-28: майстри review-акаунтів (власний користувач або власник салону позначені is_review_account)
  SELECT fm.id FROM masters fm WHERE fm.user_id IN (SELECT fu.id FROM users fu WHERE fu.is_review_account)
  UNION SELECT sm.id FROM masters sm JOIN salons fs ON fs.id = sm.salon_id
  WHERE fs.owner_id IN (SELECT fo.id FROM users fo WHERE fo.is_review_account)
),
bk AS (  -- записи без review-трафіку: ні майстер, ні клієнт не є review-акаунтом
  SELECT b.* FROM bookings b
  WHERE b.master_id NOT IN (SELECT id FROM rv_masters)
    AND (b.client_id IS NULL OR b.client_id NOT IN (SELECT ru.id FROM users ru WHERE ru.is_review_account))
),
testers AS (
  SELECT u.id, u.role, u.created_at, u.updated_at
  FROM users u, params p
  WHERE ((u.created_at AT TIME ZONE 'Europe/Kyiv')::date >= p.test_start
         OR lower(u.email) = ANY (SELECT lower(e) FROM unnest(p.extra_emails) e))
    AND lower(u.email) <> ALL (SELECT lower(e) FROM unnest(p.excluded_emails) e)  -- виключення сильніше за extra_emails
    AND NOT u.is_review_account AND NOT EXISTS (SELECT 1 FROM masters rm WHERE rm.user_id = u.id AND rm.id IN (SELECT id FROM rv_masters))  -- review-акаунти (AUTH-90) — не тестувальники
),
m AS (
  SELECT ms.user_id, ms.id AS master_id
  FROM masters ms JOIN testers t ON t.id = ms.user_id
),
ev AS (
  SELECT t.id AS user_id, t.created_at AS ts FROM testers t
  UNION ALL SELECT t.id, t.updated_at FROM testers t
  UNION ALL SELECT rt.user_id, rt.created_at FROM refresh_tokens rt JOIN testers t ON t.id = rt.user_id
  UNION ALL SELECT b.client_id, b.created_at FROM bk b JOIN testers t ON t.id = b.client_id
            WHERE b.booking_source = 'APP'
  UNION ALL SELECT b.client_id, b.updated_at FROM bk b JOIN testers t ON t.id = b.client_id
            WHERE b.status = 'CANCELLED'
  UNION ALL SELECT b.created_by_user_id, b.created_at FROM bk b JOIN testers t ON t.id = b.created_by_user_id
  UNION ALL SELECT m.user_id, b.updated_at FROM bk b JOIN m ON m.master_id = b.master_id
            WHERE b.status IN ('DECLINED', 'COMPLETED', 'NOT_COMPLETED')
  UNION ALL SELECT r.client_id, r.created_at FROM reviews r JOIN testers t ON t.id = r.client_id
  UNION ALL SELECT r.client_id, r.updated_at FROM reviews r JOIN testers t ON t.id = r.client_id
            WHERE r.moderation_status = 'VISIBLE'   -- модерація ≠ дія автора
  UNION ALL SELECT m.user_id, cr.created_at FROM client_reviews cr JOIN m ON m.master_id = cr.author_master_id
  UNION ALL SELECT m.user_id, cr.updated_at FROM client_reviews cr JOIN m ON m.master_id = cr.author_master_id
            WHERE cr.moderation_status = 'VISIBLE'
  UNION ALL SELECT fv.client_id, fv.created_at FROM favorites fv JOIN testers t ON t.id = fv.client_id
  UNION ALL SELECT f.uploader_id, f.created_at FROM media_files f JOIN testers t ON t.id = f.uploader_id
  UNION ALL SELECT n.recipient_user_id, n.read_at FROM in_app_notification n JOIN testers t ON t.id = n.recipient_user_id
            WHERE n.read_at IS NOT NULL
  UNION ALL SELECT dt.user_id, dt.created_at FROM device_tokens dt JOIN testers t ON t.id = dt.user_id
  UNION ALL SELECT dt.user_id, dt.updated_at FROM device_tokens dt JOIN testers t ON t.id = dt.user_id
  UNION ALL SELECT m.user_id, s.created_at FROM master_services s JOIN m ON m.master_id = s.master_id
  UNION ALL SELECT m.user_id, s.updated_at FROM master_services s JOIN m ON m.master_id = s.master_id
  UNION ALL SELECT m.user_id, w.created_at FROM weekly_schedules w JOIN m ON m.master_id = w.master_id
  UNION ALL SELECT m.user_id, w.updated_at FROM weekly_schedules w JOIN m ON m.master_id = w.master_id
  UNION ALL SELECT m.user_id, x.created_at FROM schedule_exceptions x JOIN m ON m.master_id = x.master_id
  UNION ALL SELECT m.user_id, x.updated_at FROM schedule_exceptions x JOIN m ON m.master_id = x.master_id
),
daily AS (
  SELECT DISTINCT (ev.ts AT TIME ZONE 'Europe/Kyiv')::date AS d, ev.user_id, t.role
  FROM ev JOIN testers t ON t.id = ev.user_id
)
SELECT
  to_char(g.d, 'DD.MM') || ' '
    || (ARRAY['пн','вт','ср','чт','пт','сб','нд'])[extract(isodow FROM g.d)::int] AS "День",
  count(DISTINCT dl.user_id)                                             AS "Активних тестувальників",
  count(DISTINCT dl.user_id) FILTER (WHERE dl.role = 'INDEPENDENT_MASTER') AS "з них майстрів",
  count(DISTINCT dl.user_id) FILTER (WHERE dl.role = 'CLIENT')           AS "з них клієнтів",
  (SELECT count(*) FROM testers t
     WHERE (t.created_at AT TIME ZONE 'Europe/Kyiv')::date = g.d)       AS "Нових реєстрацій"
FROM params p
CROSS JOIN LATERAL generate_series(
  greatest(p.test_start, (SELECT min((created_at AT TIME ZONE 'Europe/Kyiv')::date) FROM testers)),
  (now() AT TIME ZONE 'Europe/Kyiv')::date,
  interval '1 day') AS gs(day)
CROSS JOIN LATERAL (SELECT gs.day::date AS d) g
LEFT JOIN daily dl ON dl.d = g.d
GROUP BY g.d
ORDER BY g.d;
