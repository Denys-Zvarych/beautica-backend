-- Beautica — звіт активності тестувальників (закрите тестування)
-- ТІЛЬКИ ЧИТАННЯ: лише SELECT, нічого не змінює. Без телефонів у результаті.
-- Email виводиться для перевірки (рядок з "Email" можна видалити, якщо не потрібен).
-- «Місто» — лише назва міста з профілю (без адреси): cities.name_uk за users.city_id, запасне — users.city.
-- Запуск: Railway → production → Postgres → Data → вставити → Run.
-- ОДИН запит у файлі: вставте файл ЦІЛКОМ у Railway → Data і натисніть Run.
-- (Railway Data не показує результат, якщо в полі два запити.)
-- Активні тестувальники по днях — окремий файл tester-activity-daily.sql (той самий params).
--
-- Налаштування (рядок params; у tester-activity-daily.sql — та сама копія, міняйте в ОБОХ файлах):
--   test_start — дата старту тесту; у звіт потрапляють акаунти, створені з цієї дати.
--   '2000-01-01' = усі акаунти (для перевірки на staging). Дата в майбутньому = порожній результат.
--   extra_emails — тестувальники, які зареєструвались раніше; вони потраплять у звіт незалежно від дати.
--   excluded_emails — акаунти, яких НЕ рахувати взагалі (свої, службові, демо); мають пріоритет над
--     extra_emails і датою. Порожній список = нікого не виключати. Регістр літер не важливий.
--
-- Очікувані ролі: Клієнт і Майстер (незалежний). Будь-яка салонна роль → «⚠️ неочікувана роль».
-- Дні рахуються за київським часом (Europe/Kyiv).
--
-- Що вважається «активністю» (будь-яка дія, що лишила слід у базі):
--   вхід / оновлення сесії (refresh_tokens), реєстрація і зміна профілю (users.updated_at),
--   запис, створений клієнтом у застосунку, скасування клієнтом, walk-in, внесений майстром,
--   позначки майстра (відхилено / завершено / не прийшов), відгуки й оцінки клієнтам,
--   улюблені, завантаження фото, прочитані сповіщення, оновлення push-токена пристрою,
--   зміни послуг, графіка і винятків графіка майстра.
--
-- Що НЕ видно в базі:
--   • Просте переглядання (пошук, профілі, каталог) окремо не зберігається, АЛЕ відкриття
--     застосунку видно: вхід діє 1 годину, після цього застосунок тихо оновлює сесію
--     (новий рядок refresh_tokens). Тож хто відкрив застосунок — видно, не частіше разу на годину.
--     Відкриття протягом тієї ж години після попередньої дії окремо не видно.
--   • «Перенесень» — приблизно: береться з журналу сповіщень (outbox зберігається 30 днів,
--     стрічка сповіщень — 90), тож старі перенесення можуть не потрапити.
--   • Підтвердження телефону для акаунтів у базі не зберігається — перевіряється лише email.
--   • Видалені акаунти видаляються повністю (рядка більше немає) — у звіт вони не потраплять.
--   • «Вийти» з акаунта стирає всі сесії (refresh_tokens) — історія входів до виходу зникає;
--     інші сліди (записи, послуги, push-токен тощо) лишаються.
--   • Зміну відгуку модерацією (скарга / приховання) НЕ рахуємо як дію автора відгуку.
--
-- Як читати колонки «Статус», «Етап», «Далі»:
--   Статус — за днями від останньої дії (київський час):
--     ⛔ вимкнено · 🆕 новий (зареєстр. сьогодні) · ⚪ не почав (нічого після дня реєстрації)
--     🟢 активний сьогодні · 🔵 сьогодні ще ні (був учора) · 🟡 затихає (2–3 дні без дій)
--     🟠 зникає (4–6 днів) · 🔴 неактивний (7+ днів)
--   Сьогодні (остання дія) — час останньої дії сьогодні і кількість дій; «— ще ні» = сьогодні нічого.
--     Запускайте кілька разів на день: колонка оновлюється за київським часом.
--   «✉️ написати» у колонці «Далі» = статус 🔴 / ⚪ / 🟠 / 🟡 — варто нагадати тестувальнику.
--   Етап — наскільки далеко тестувальник пройшов основний сценарій:
--     Майстер: 1 зареєстр. → 2 послуги → 3 графік → 4 перший запис → 5 завершений візит
--     Клієнт:  1 зареєстр. → 2 перший запис → 3 завершений візит → 4 залишив відгук
--   Далі — наступний крок, про який варто нагадати тестувальнику.
--   Рядки відсортовані: спочатку ті, кому потрібна увага (⛔ → 🔴 → ⚪ → 🟠 → 🟡 → 🔵 → 🆕 → 🟢).
--
-- ⚠️ НЕ комітити реальні email у extra_emails (репозиторій публічний) — вписуйте їх лише в Railway.

-- ═══════════════════════ Запит 1: по тестувальниках ═══════════════════════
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
           'beautica.ua+master5@gmail.com',           
           'beautica.ua+salon@gmail.com',
           'loboykaandrew@gmail.com',
           'viktoriarobota5@gmail.com'
         ]::text[] AS excluded_emails
),
today AS (
  SELECT (now() AT TIME ZONE 'Europe/Kyiv')::date AS d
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
  -- усі ролі, без фільтра: щоб не пропустити жодного акаунта (неочікувані ролі позначаються)
  SELECT u.id, u.role, u.email, u.first_name, u.last_name, u.created_at, u.updated_at,
         u.email_verified, u.is_active,
         (u.created_at AT TIME ZONE 'Europe/Kyiv')::date AS reg_day,
         coalesce(c.name_uk, nullif(btrim(u.city), ''), '— не вказано') AS city
  FROM params p
  CROSS JOIN users u
  LEFT JOIN cities c ON c.id = u.city_id
  WHERE ((u.created_at AT TIME ZONE 'Europe/Kyiv')::date >= p.test_start
         OR lower(u.email) = ANY (SELECT lower(e) FROM unnest(p.extra_emails) e))
    AND lower(u.email) <> ALL (SELECT lower(e) FROM unnest(p.excluded_emails) e)  -- виключення сильніше за extra_emails
    AND NOT u.is_review_account AND NOT EXISTS (SELECT 1 FROM masters rm WHERE rm.user_id = u.id AND rm.id IN (SELECT id FROM rv_masters))  -- review-акаунти (AUTH-90) — не тестувальники
),
m AS (
  SELECT ms.user_id, ms.id AS master_id, ms.booking_slug, ms.booking_link_revoked_at
  FROM masters ms JOIN testers t ON t.id = ms.user_id
),
ev AS (  -- усі сліди активності: (user_id, момент)
  SELECT t.id AS user_id, t.created_at AS ts FROM testers t
  UNION ALL SELECT t.id, t.updated_at FROM testers t
  UNION ALL SELECT rt.user_id, rt.created_at FROM refresh_tokens rt JOIN testers t ON t.id = rt.user_id
  -- клієнт: власний запис у застосунку, власне скасування
  UNION ALL SELECT b.client_id, b.created_at FROM bk b JOIN testers t ON t.id = b.client_id
            WHERE b.booking_source = 'APP'
  UNION ALL SELECT b.client_id, b.updated_at FROM bk b JOIN testers t ON t.id = b.client_id
            WHERE b.status = 'CANCELLED'
  -- майстер: walk-in, внесений вручну; позначки по записах до нього
  UNION ALL SELECT b.created_by_user_id, b.created_at FROM bk b JOIN testers t ON t.id = b.created_by_user_id
  UNION ALL SELECT m.user_id, b.updated_at FROM bk b JOIN m ON m.master_id = b.master_id
            WHERE b.status IN ('DECLINED', 'COMPLETED', 'NOT_COMPLETED')
  -- відгуки клієнт→майстер і оцінки майстер→клієнт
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
  -- налаштування майстра: послуги, графік, винятки графіка
  UNION ALL SELECT m.user_id, s.created_at FROM master_services s JOIN m ON m.master_id = s.master_id
  UNION ALL SELECT m.user_id, s.updated_at FROM master_services s JOIN m ON m.master_id = s.master_id
  UNION ALL SELECT m.user_id, w.created_at FROM weekly_schedules w JOIN m ON m.master_id = w.master_id
  UNION ALL SELECT m.user_id, w.updated_at FROM weekly_schedules w JOIN m ON m.master_id = w.master_id
  UNION ALL SELECT m.user_id, x.created_at FROM schedule_exceptions x JOIN m ON m.master_id = x.master_id
  UNION ALL SELECT m.user_id, x.updated_at FROM schedule_exceptions x JOIN m ON m.master_id = x.master_id
),
act AS (
  SELECT ev.user_id,
         count(DISTINCT (ev.ts AT TIME ZONE 'Europe/Kyiv')::date)
           FILTER (WHERE (ev.ts AT TIME ZONE 'Europe/Kyiv')::date >= p.test_start)      AS days_active,
         count(DISTINCT (ev.ts AT TIME ZONE 'Europe/Kyiv')::date)
           FILTER (WHERE (ev.ts AT TIME ZONE 'Europe/Kyiv')::date >= p.test_start
                     AND (ev.ts AT TIME ZONE 'Europe/Kyiv')::date > t.reg_day)          AS days_after_reg,
         max(ev.ts)                                                                     AS last_ts,
         -- сьогодні / вчора (київський час): скільки дій і коли востаннє
         count(*) FILTER (WHERE (ev.ts AT TIME ZONE 'Europe/Kyiv')::date = td.d)        AS today_n,
         max(ev.ts) FILTER (WHERE (ev.ts AT TIME ZONE 'Europe/Kyiv')::date = td.d)      AS today_last,
         bool_or((ev.ts AT TIME ZONE 'Europe/Kyiv')::date = td.d - 1)                   AS on_yesterday
  FROM ev JOIN testers t ON t.id = ev.user_id, params p, today td
  WHERE ev.ts IS NOT NULL
  GROUP BY ev.user_id
),
mb AS (  -- записи ДО майстра-тестувальника (одна строка = одна послуга; візит = appointment)
  SELECT m.user_id, coalesce(b.appointment_id, b.id) AS visit_id, b.status, b.starts_at, b.booking_source
  FROM bk b JOIN m ON m.master_id = b.master_id
),
cb AS (  -- записи клієнта-тестувальника
  SELECT b.client_id AS user_id, b.id AS booking_id, b.appointment_id,
         coalesce(b.appointment_id, b.id) AS visit_id, b.status, b.starts_at
  FROM bk b JOIN testers t ON t.id = b.client_id
),
resched AS (  -- перенесені записи клієнта (≈, з журналу сповіщень)
  SELECT cb.user_id, count(DISTINCT cb.visit_id) AS n
  FROM cb
  WHERE EXISTS (SELECT 1 FROM notification_outbox o
                WHERE o.event_type IN ('BOOKING_RESCHEDULED', 'MASTER_BOOKING_RESCHEDULED')
                  AND o.aggregate_id IN (cb.booking_id, cb.appointment_id))
     OR EXISTS (SELECT 1 FROM in_app_notification n
                WHERE n.type = 'BOOKING_RESCHEDULED'
                  AND (n.booking_id = cb.booking_id OR n.appointment_id = cb.appointment_id))
  GROUP BY cb.user_id
)
,
st AS (  -- лічильники по кожному тестувальнику (одна строка на тестувальника)
  SELECT t.id AS user_id,
         mm.master_id,
         (SELECT count(*) FROM master_services s JOIN m ON m.master_id = s.master_id
            WHERE m.user_id = t.id AND s.is_active)                           AS services,
         EXISTS (SELECT 1 FROM weekly_schedules w JOIN m ON m.master_id = w.master_id
                   WHERE m.user_id = t.id)                                    AS has_schedule,
         (SELECT count(*) FROM schedule_exceptions x JOIN m ON m.master_id = x.master_id
            WHERE m.user_id = t.id)                                           AS exceptions,
         (SELECT count(*) FROM media_files f JOIN m ON m.master_id = f.entity_id
            WHERE m.user_id = t.id AND f.entity_type = 'MASTER'
              AND f.media_type = 'PORTFOLIO')                                 AS photos,
         (SELECT bool_or(m.booking_slug IS NOT NULL AND m.booking_link_revoked_at IS NULL)
            FROM m WHERE m.user_id = t.id)                                    AS has_link,
         (SELECT bool_and(m.booking_link_revoked_at IS NOT NULL)
            FROM m WHERE m.user_id = t.id)                                    AS link_revoked,
         (SELECT count(*) FROM client_reviews cr JOIN m ON m.master_id = cr.author_master_id
            WHERE m.user_id = t.id)                                           AS ratings_given,
         (SELECT count(*) FROM reviews r JOIN m ON m.master_id = r.master_id
            WHERE m.user_id = t.id)                                           AS reviews_received,
         mbs.*, cbs.*,
         (SELECT count(*) FROM reviews r WHERE r.client_id = t.id)            AS c_reviews,
         (SELECT count(*) FROM favorites fv WHERE fv.client_id = t.id)        AS c_favorites
  FROM testers t
  LEFT JOIN LATERAL (SELECT min(m.master_id::text)::uuid AS master_id
                       FROM m WHERE m.user_id = t.id) mm ON true
  LEFT JOIN LATERAL (
    SELECT count(DISTINCT visit_id)                                                     AS received,
           count(DISTINCT visit_id) FILTER (WHERE status = 'CONFIRMED' AND starts_at > now()) AS m_future,
           count(DISTINCT visit_id) FILTER (WHERE status = 'COMPLETED')                 AS m_completed,
           count(DISTINCT visit_id) FILTER (WHERE status = 'CANCELLED')                 AS m_cancelled,
           count(DISTINCT visit_id) FILTER (WHERE status = 'DECLINED')                  AS m_declined,
           count(DISTINCT visit_id) FILTER (WHERE status = 'NOT_COMPLETED')             AS m_no_show,
           count(DISTINCT visit_id) FILTER (WHERE booking_source = 'LINK')              AS m_from_link,
           count(DISTINCT visit_id) FILTER (WHERE booking_source = 'STAFF')             AS m_walk_in
    FROM mb WHERE mb.user_id = t.id) mbs ON true
  LEFT JOIN LATERAL (
    SELECT count(DISTINCT visit_id)                                                     AS c_total,
           count(DISTINCT visit_id) FILTER (WHERE status = 'CONFIRMED' AND starts_at > now()) AS c_future,
           count(DISTINCT visit_id) FILTER (WHERE status = 'COMPLETED')                 AS c_completed,
           count(DISTINCT visit_id) FILTER (WHERE status = 'CANCELLED')                 AS c_cancelled,
           count(DISTINCT visit_id) FILTER (WHERE status IN ('DECLINED', 'NOT_COMPLETED')) AS c_declined
    FROM cb WHERE cb.user_id = t.id) cbs ON true
),
r AS (  -- статус і етап, обчислені один раз
  SELECT t.*, a.days_active, a.days_after_reg, a.last_ts, a.today_n, a.today_last, a.on_yesterday, s.*,
         td.d AS today,
         td.d - (a.last_ts AT TIME ZONE 'Europe/Kyiv')::date               AS idle_days,
         td.d - greatest(p.test_start, t.reg_day) + 1                     AS test_day,
         CASE
           WHEN NOT t.is_active                         THEN 0
           WHEN t.reg_day = td.d                        THEN 6
           WHEN coalesce(a.days_after_reg, 0) = 0       THEN 2
           WHEN td.d - (a.last_ts AT TIME ZONE 'Europe/Kyiv')::date >= 7 THEN 1
           WHEN td.d - (a.last_ts AT TIME ZONE 'Europe/Kyiv')::date >= 4 THEN 3
           WHEN td.d - (a.last_ts AT TIME ZONE 'Europe/Kyiv')::date >= 2 THEN 4
           WHEN td.d - (a.last_ts AT TIME ZONE 'Europe/Kyiv')::date  = 1 THEN 5
           ELSE 7
         END                                                                AS status_rank,
         CASE
           WHEN s.master_id IS NOT NULL THEN
             CASE WHEN s.m_completed > 0 THEN 5 WHEN s.received > 0 THEN 4
                  WHEN s.has_schedule    THEN 3 WHEN s.services > 0 THEN 2 ELSE 1 END
           WHEN t.role = 'CLIENT' THEN
             CASE WHEN s.c_reviews > 0 THEN 4 WHEN s.c_completed > 0 THEN 3
                  WHEN s.c_total > 0   THEN 2 ELSE 1 END
         END                                                                AS stage
  FROM testers t
  CROSS JOIN today td
  CROSS JOIN params p
  LEFT JOIN act a ON a.user_id = t.id
  JOIN st s ON s.user_id = t.id
)
SELECT
  r.first_name || ' ' || left(coalesce(r.last_name, ''), 1) || '.'      AS "Тестувальник",
  r.email                                                                AS "Email",
  CASE r.role
    WHEN 'INDEPENDENT_MASTER' THEN 'Майстер'
    WHEN 'CLIENT'             THEN 'Клієнт'
    WHEN 'SALON_OWNER'        THEN 'Власник салону'
    WHEN 'SALON_ADMIN'        THEN 'Адмін салону'
    WHEN 'SALON_MASTER'       THEN 'Майстер салону'
    ELSE r.role
  END                                                                    AS "Роль",
  r.city                                                                 AS "Місто",
  -- ── головне: хто активний, кому написати ──
  CASE r.status_rank
    WHEN 0 THEN '⛔ вимкнено'
    WHEN 1 THEN '🔴 неактивний 7+ днів'
    WHEN 2 THEN '⚪ не почав (нічого після реєстрації)'
    WHEN 3 THEN '🟠 зникає (' || r.idle_days || ' дні без дій)'
    WHEN 4 THEN '🟡 затихає (' || r.idle_days || ' дні без дій)'
    WHEN 5 THEN '🔵 сьогодні ще ні (був учора)'
    WHEN 6 THEN '🆕 новий (зареєструвався сьогодні)'
    ELSE        '🟢 активний сьогодні'
  END                                                                    AS "Статус",
  CASE WHEN r.today_last IS NOT NULL
       THEN '✅ ' || to_char(r.today_last AT TIME ZONE 'Europe/Kyiv', 'HH24:MI')
            || ' (дій: ' || r.today_n || ')'
       ELSE '— ще ні' END                                                AS "Сьогодні (остання дія)",
  CASE WHEN r.on_yesterday THEN '✅' ELSE '—' END                        AS "Вчора",
  to_char(r.last_ts AT TIME ZONE 'Europe/Kyiv', 'DD.MM HH24:MI')         AS "Остання активність",
  r.idle_days                                                            AS "Днів без активності",
  r.test_day || ' / 14'                                                  AS "День тесту",
  coalesce(r.days_active, 0) || ' з ' || r.test_day                      AS "Активних днів",
  CASE
    WHEN r.master_id IS NOT NULL THEN r.stage || '/5 ' ||
      (ARRAY['зареєстр.', 'послуги', 'графік', 'перший запис', 'завершений візит'])[r.stage]
    WHEN r.role = 'CLIENT' THEN r.stage || '/4 ' ||
      (ARRAY['зареєстр.', 'перший запис', 'завершений візит', 'відгук'])[r.stage]
    ELSE '—'
  END                                                                    AS "Етап",
  CASE
    WHEN r.status_rank IN (1, 2, 3, 4) THEN '✉️ написати · '
    ELSE ''
  END ||
  CASE
    WHEN r.master_id IS NOT NULL THEN
      CASE WHEN r.services = 0      THEN 'додати послуги'
           WHEN NOT r.has_schedule  THEN 'налаштувати графік'
           WHEN r.received = 0      THEN 'поділитися посиланням або внести walk-in'
           WHEN r.m_completed = 0   THEN 'позначити візит завершеним'
           WHEN r.ratings_given = 0 THEN 'оцінити клієнта'
           ELSE 'усе пройдено ✅' END
    WHEN r.role = 'CLIENT' THEN
      CASE WHEN r.c_total = 0       THEN 'записатися до майстра'
           WHEN r.c_completed = 0   THEN 'прийти на візит (майстер позначить «завершено»)'
           WHEN r.c_reviews = 0     THEN 'залишити відгук'
           ELSE 'усе пройдено ✅' END
    ELSE 'перевірити роль'
  END                                                                    AS "Далі",
  -- попередження про акаунт (✅ = попереджень немає)
  coalesce(nullif(concat_ws(' · ',
    CASE WHEN r.role NOT IN ('CLIENT', 'INDEPENDENT_MASTER') THEN '⚠️ неочікувана роль' END,
    CASE WHEN NOT r.email_verified THEN '⚠️ email не підтверджено' END
  ), ''), '✅')                                                          AS "Увага",
  to_char(r.created_at AT TIME ZONE 'Europe/Kyiv', 'DD.MM')              AS "Зареєстр.",

  -- ── майстер (порожньо, якщо профілю майстра немає) ──
  CASE WHEN r.master_id IS NOT NULL THEN r.services END                  AS "Послуг",
  CASE WHEN r.master_id IS NULL THEN '—'
       WHEN r.has_schedule THEN '✅' ELSE '❌' END                         AS "Графік",
  CASE WHEN r.master_id IS NOT NULL THEN r.exceptions END                AS "Винятків графіка",
  CASE WHEN r.master_id IS NOT NULL THEN r.photos END                    AS "Фото портфоліо",
  CASE WHEN r.master_id IS NULL THEN '—'
       WHEN r.link_revoked THEN 'відкликано'
       WHEN r.has_link THEN '✅' ELSE '❌' END                             AS "Посилання",
  CASE WHEN r.master_id IS NOT NULL THEN r.received END                  AS "Отримано записів",
  CASE WHEN r.master_id IS NOT NULL THEN r.m_future END                  AS "М: майбутні",
  CASE WHEN r.master_id IS NOT NULL THEN r.m_completed END               AS "М: завершено",
  CASE WHEN r.master_id IS NOT NULL THEN r.m_cancelled END               AS "М: скасував клієнт",
  CASE WHEN r.master_id IS NOT NULL THEN r.m_declined END                AS "М: відхилено",
  CASE WHEN r.master_id IS NOT NULL THEN r.m_no_show END                 AS "М: не прийшли",
  CASE WHEN r.master_id IS NOT NULL THEN r.m_from_link END               AS "Від гостей (посилання)",
  CASE WHEN r.master_id IS NOT NULL THEN r.m_walk_in END                 AS "Walk-in (вніс майстер)",
  CASE WHEN r.master_id IS NOT NULL THEN r.ratings_given END             AS "Оцінок клієнтам",
  CASE WHEN r.master_id IS NOT NULL THEN r.reviews_received END          AS "Відгуків отримано",

  -- ── клієнт (порожньо для інших ролей) ──
  CASE WHEN r.role = 'CLIENT' THEN r.c_total END                         AS "К: записів",
  CASE WHEN r.role = 'CLIENT' THEN r.c_future END                        AS "К: майбутні",
  CASE WHEN r.role = 'CLIENT' THEN r.c_completed END                     AS "К: завершено",
  CASE WHEN r.role = 'CLIENT' THEN r.c_cancelled END                     AS "К: скасував сам",
  CASE WHEN r.role = 'CLIENT' THEN r.c_declined END                      AS "К: відхилено / не прийшов",
  CASE WHEN r.role = 'CLIENT' THEN coalesce(rs.n, 0) END                 AS "К: перенесень (≈)",
  CASE WHEN r.role = 'CLIENT' THEN r.c_reviews END                       AS "К: відгуків написав",
  CASE WHEN r.role = 'CLIENT' THEN r.c_favorites END                     AS "К: улюблених"
FROM r
LEFT JOIN resched rs ON rs.user_id = r.id
-- Сортування: за кількістю дій сьогодні («дій: N» у «Сьогодні (остання дія)») від меншої до більшої;
-- «— ще ні» (0 дій) — нагорі.
ORDER BY coalesce(r.today_n, 0) ASC, r.status_rank, r.idle_days DESC NULLS FIRST, r.role, r.created_at, r.id
LIMIT 500;
