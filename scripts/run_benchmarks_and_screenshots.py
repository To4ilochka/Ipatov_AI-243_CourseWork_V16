#!/usr/bin/env python3
"""
Виконання навантажувального тестування (у т.ч. роздільне вимірювання вартості пошуку рекомендацій
та Argon2id-автентифікації до 50 VU), тестування обсягом даних PostgreSQL (100 / 1 000 / 10 000 записів
із реальним EXPLAIN ANALYZE до та після індексів) та зняття реальних скріншотів через Playwright.
"""
from __future__ import annotations

import argparse
import base64
import concurrent.futures
import json
import math
import platform
import re
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parent.parent
EVIDENCE_DIR = ROOT / "evidence"
SCREENSHOTS_DIR = ROOT / "docs" / "screenshots"
JACOCO_HTML = ROOT / "target" / "site" / "jacoco" / "index.html"

BASE_URL = "http://127.0.0.1:8096"
DEMO_PASS = "VoluntHub#2026!SafePassword"
VOL_EMAIL = "vol.ivanenko@volunthub.op.edu.ua"
NEWBIE_EMAIL = "vol.newbie@volunthub.op.edu.ua"
COORD_EMAIL = "coord.odesa@volunthub.op.edu.ua"

CSRF_RE = re.compile(r'name="_csrf"\s+value="([^"]+)"')
SID_RE = re.compile(r"(VOLUNTHUB_SID=[^;\s]+)")


class NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


NO_REDIRECT_OPENER = urllib.request.build_opener(NoRedirectHandler())


def basic_header(email: str, password: str) -> dict[str, str]:
    token = base64.b64encode(f"{email}:{password}".encode("utf-8")).decode("ascii")
    return {"Authorization": f"Basic {token}"}


def percentile(sorted_vals: list[float], pct: float) -> float:
    if not sorted_vals:
        return 0.0
    idx = (len(sorted_vals) - 1) * (pct / 100.0)
    lo = math.floor(idx)
    hi = math.ceil(idx)
    if lo == hi:
        return round(sorted_vals[lo], 2)
    return round(sorted_vals[lo] + (sorted_vals[hi] - sorted_vals[lo]) * (idx - lo), 2)


def summarize_latencies(latencies_ms: list[float], errors: int, elapsed_s: float | None = None) -> dict:
    s = sorted(latencies_ms)
    n = len(s)
    res = {
        "total_requests": n,
        "mean_ms": round(sum(s) / n, 2) if n else 0.0,
        "p50_ms": percentile(s, 50),
        "p95_ms": percentile(s, 95),
        "p99_ms": percentile(s, 99),
        "max_ms": round(s[-1], 2) if n else 0.0,
        "error_count": errors,
        "error_rate_pct": round(100.0 * errors / n, 2) if n else 0.0,
    }
    if elapsed_s is not None and elapsed_s > 0:
        res["duration_sec"] = round(elapsed_s, 3)
        res["rps"] = round(n / elapsed_s, 2)
    return res


def extract_session_cookie(headers) -> str:
    set_cookies = headers.get_all("Set-Cookie") or []
    for header_val in set_cookies:
        m = SID_RE.search(header_val)
        if m:
            return m.group(1)
    return ""


def fetch_login_csrf_and_cookie() -> tuple[str, str]:
    req = urllib.request.Request(f"{BASE_URL}/login")
    with urllib.request.urlopen(req, timeout=10) as resp:
        html = resp.read().decode("utf-8")
        cookie = extract_session_cookie(resp.headers)
    m = CSRF_RE.search(html)
    if not m or not cookie:
        raise RuntimeError("Не вдалося отримати CSRF-токен або cookie зі сторінки /login")
    return cookie, m.group(1)


def post_login_once(anon_cookie: str, csrf_token: str, email: str, password: str) -> tuple[int, str, str]:
    body = urllib.parse.urlencode({
        "_csrf": csrf_token,
        "username": email,
        "password": password,
    }).encode("utf-8")
    req = urllib.request.Request(
        f"{BASE_URL}/login",
        data=body,
        headers={
            "Content-Type": "application/x-www-form-urlencoded",
            "Cookie": anon_cookie,
        },
        method="POST",
    )
    try:
        resp = NO_REDIRECT_OPENER.open(req, timeout=15)
        status = resp.status
        location = resp.headers.get("Location", "")
        new_cookie = extract_session_cookie(resp.headers) or anon_cookie
        resp.read()
        return status, location, new_cookie
    except urllib.error.HTTPError as err:
        location = err.headers.get("Location", "") if err.headers else ""
        new_cookie = extract_session_cookie(err.headers) if err.headers else ""
        err.read()
        return err.code, location, new_cookie or anon_cookie


def create_authenticated_session_cookie(email: str, password: str) -> str:
    anon_cookie, csrf_token = fetch_login_csrf_and_cookie()
    status, location, auth_cookie = post_login_once(anon_cookie, csrf_token, email, password)
    if status != 302 or "error" in location or not auth_cookie:
        raise RuntimeError(f"Невдала сесійна автентифікація POST /login: status={status}, location={location}")
    # Перевіряємо, що сесійний cookie реально відкриває /api/volunteer/recommendations без Basic Auth
    verify_req = urllib.request.Request(
        f"{BASE_URL}/api/volunteer/recommendations?limit=6",
        headers={"Cookie": auth_cookie},
    )
    with urllib.request.urlopen(verify_req, timeout=10) as r:
        payload = json.loads(r.read().decode("utf-8"))
        if r.status != 200 or not isinstance(payload, list) or len(payload) == 0:
            raise RuntimeError("Сесійний cookie не повернув коректний список рекомендацій")
    return auth_cookie


def sample_actuator_telemetry() -> dict:
    info = {"ready": False, "jvm_mem_mb": 0.0, "cpu_pct": 0.0}
    try:
        with urllib.request.urlopen(f"{BASE_URL}/actuator/health/readiness", timeout=3) as r:
            info["ready"] = r.status == 200
        with urllib.request.urlopen(f"{BASE_URL}/actuator/metrics/jvm.memory.used", timeout=3) as r:
            data = json.loads(r.read().decode("utf-8"))
            info["jvm_mem_mb"] = round(data["measurements"][0]["value"] / (1024 * 1024), 1)
        with urllib.request.urlopen(f"{BASE_URL}/actuator/metrics/process.cpu.usage", timeout=3) as r:
            data = json.loads(r.read().decode("utf-8"))
            info["cpu_pct"] = round(data["measurements"][0]["value"] * 100.0, 2)
    except Exception:
        pass
    return info


def run_single_thread_breakdown(auth_hdr: dict[str, str], session_cookie: str) -> dict:
    print("==> Однопотоковий мікропрофіль (1 VU, 30 повторів) для точного розкладу вартості операцій...")
    repeats = 30

    def measure_get(url: str, headers: dict[str, str]) -> dict:
        lats = []
        errs = 0
        for _ in range(repeats):
            t0 = time.perf_counter()
            try:
                req = urllib.request.Request(url, headers=headers)
                with urllib.request.urlopen(req, timeout=15) as resp:
                    resp.read()
                    if resp.status >= 400:
                        errs += 1
            except Exception:
                errs += 1
            lats.append((time.perf_counter() - t0) * 1000.0)
        return summarize_latencies(lats, errs)

    # 1. Публічний каталог (SQL + JSON, без автентифікації)
    pub_stat = measure_get(f"{BASE_URL}/api/public/tasks?page=0&size=6&onlyOpen=true", {})

    # 2. Пошук рекомендацій з активною сесією VOLUNTHUB_SID (SQL + скоринг S(v,t), без Argon2id)
    rec_sess_stat = measure_get(
        f"{BASE_URL}/api/volunteer/recommendations?limit=6",
        {"Cookie": session_cookie},
    )

    # 3. Чиста автентифікація POST /login (Argon2id 19 456 KiB / 2 ітерації + видача сесії)
    prep_tokens = [fetch_login_csrf_and_cookie() for _ in range(repeats)]
    auth_lats = []
    auth_errs = 0
    for anon_cookie, csrf_token in prep_tokens:
        t0 = time.perf_counter()
        try:
            st, loc, _ = post_login_once(anon_cookie, csrf_token, VOL_EMAIL, DEMO_PASS)
            if st != 302 or "error" in loc:
                auth_errs += 1
        except Exception:
            auth_errs += 1
        auth_lats.append((time.perf_counter() - t0) * 1000.0)
    auth_stat = summarize_latencies(auth_lats, auth_errs)

    # 4. Пошук рекомендацій через stateless HTTP Basic Auth (Argon2id + SQL + скоринг S(v,t))
    rec_basic_stat = measure_get(f"{BASE_URL}/api/volunteer/recommendations?limit=6", auth_hdr)

    basic_p50 = max(0.01, rec_basic_stat["p50_ms"])
    rec_share_pct = round(100.0 * rec_sess_stat["p50_ms"] / basic_p50, 1)
    auth_share_pct = round(100.0 * max(0.0, basic_p50 - rec_sess_stat["p50_ms"]) / basic_p50, 1)

    breakdown = {
        "repeats": repeats,
        "public_catalog": pub_stat,
        "recommendations_session": rec_sess_stat,
        "auth_argon2_login": auth_stat,
        "recommendations_basic_auth": rec_basic_stat,
        "decomposition_at_p50": {
            "recommendation_logic_ms": rec_sess_stat["p50_ms"],
            "argon2_overhead_ms": round(max(0.0, rec_basic_stat["p50_ms"] - rec_sess_stat["p50_ms"]), 2),
            "recommendation_share_pct": rec_share_pct,
            "argon2_share_pct": auth_share_pct,
        },
    }
    print("   1 VU breakdown:", json.dumps(breakdown["decomposition_at_p50"], ensure_ascii=False))
    return breakdown


def run_parallel_profile(
    label: str,
    vu_levels: list[int],
    iterations_per_vu: int,
    worker_factory,
) -> list[dict]:
    print(f"==> Ізольований профіль [{label}] для {vu_levels} VU ({iterations_per_vu} ітерацій/VU)...")
    series = []
    for vu in vu_levels:
        prepared_state = worker_factory("prepare", vu, iterations_per_vu)
        latencies_ms: list[float] = []
        errors = 0

        t_start = time.perf_counter()
        with concurrent.futures.ThreadPoolExecutor(max_workers=vu) as ex:
            futures = [
                ex.submit(worker_factory, "run", idx, iterations_per_vu, prepared_state)
                for idx in range(vu)
            ]
            snap = sample_actuator_telemetry()
            for fut in concurrent.futures.as_completed(futures):
                lats, errs = fut.result()
                latencies_ms.extend(lats)
                errors += errs
        elapsed_s = time.perf_counter() - t_start
        snap_after = sample_actuator_telemetry()

        entry = {"virtual_users": vu}
        entry.update(summarize_latencies(latencies_ms, errors, elapsed_s))
        entry["jvm_memory_mb"] = max(snap["jvm_mem_mb"], snap_after["jvm_mem_mb"])
        entry["process_cpu_pct"] = max(snap["cpu_pct"], snap_after["cpu_pct"])
        series.append(entry)
        print(
            f"   [{label}] {vu:2d} VU: rps={entry['rps']:7.2f}, p50={entry['p50_ms']:6.2f} ms, "
            f"p95={entry['p95_ms']:7.2f} ms, p99={entry['p99_ms']:7.2f} ms, err={entry['error_count']}, "
            f"jvm={entry['jvm_memory_mb']} MB, cpu={entry['process_cpu_pct']}%"
        )
    return series


def run_load_tests() -> dict:
    print("==> Прогрівання JIT, пулу HikariCP та Argon2id перед навантажувальним тестуванням...")
    auth_hdr = basic_header(VOL_EMAIL, DEMO_PASS)
    session_cookie = create_authenticated_session_cookie(VOL_EMAIL, DEMO_PASS)

    for _ in range(30):
        with urllib.request.urlopen(
            urllib.request.Request(f"{BASE_URL}/api/public/tasks?city=%D0%9E%D0%B4%D0%B5%D1%81%D0%B0&onlyOpen=true"),
            timeout=5,
        ) as r:
            r.read()
    for _ in range(15):
        with urllib.request.urlopen(
            urllib.request.Request(f"{BASE_URL}/api/volunteer/recommendations?limit=6", headers={"Cookie": session_cookie}),
            timeout=5,
        ) as r:
            r.read()
    for _ in range(5):
        ac, ct = fetch_login_csrf_and_cookie()
        post_login_once(ac, ct, VOL_EMAIL, DEMO_PASS)

    # 1. Однопотоковий мікропрофіль (1 VU)
    single_breakdown = run_single_thread_breakdown(auth_hdr, session_cookie)

    vu_levels = [5, 10, 25, 50]

    # 2. Чистий публічний каталог (без автентифікації)
    def public_factory(mode, idx_or_vu, iters, state=None):
        if mode == "prepare":
            return None
        lats, errs = [], 0
        url = f"{BASE_URL}/api/public/tasks?page=0&size=6&onlyOpen=true"
        for _ in range(iters):
            t0 = time.perf_counter()
            try:
                with urllib.request.urlopen(urllib.request.Request(url), timeout=15) as resp:
                    resp.read()
                    if resp.status >= 400:
                        errs += 1
            except Exception:
                errs += 1
            lats.append((time.perf_counter() - t0) * 1000.0)
        return lats, errs

    public_runs = run_parallel_profile("public_catalog_only", vu_levels, 24, public_factory)

    # 3. Чистий пошук рекомендацій із попередньо відкритою HTTP-сесією VOLUNTHUB_SID (без Argon2id)
    def rec_session_factory(mode, idx_or_vu, iters, state=None):
        if mode == "prepare":
            # Кожен віртуальний користувач отримує власну сесію одноразово ДО запуску таймера
            return [create_authenticated_session_cookie(VOL_EMAIL, DEMO_PASS) for _ in range(idx_or_vu)]
        cookie = state[idx_or_vu]
        url = f"{BASE_URL}/api/volunteer/recommendations?limit=6"
        lats, errs = [], 0
        for _ in range(iters):
            t0 = time.perf_counter()
            try:
                with urllib.request.urlopen(urllib.request.Request(url, headers={"Cookie": cookie}), timeout=15) as resp:
                    resp.read()
                    if resp.status >= 400:
                        errs += 1
            except Exception:
                errs += 1
            lats.append((time.perf_counter() - t0) * 1000.0)
        return lats, errs

    rec_session_runs = run_parallel_profile("recommendations_session_only", vu_levels, 24, rec_session_factory)

    # 4. Чиста вартість автентифікації POST /login (Argon2id + створення сесії)
    def auth_login_factory(mode, idx_or_vu, iters, state=None):
        if mode == "prepare":
            # Попередньо готуємо CSRF-токени та анонімні cookie поза таймером
            return [[fetch_login_csrf_and_cookie() for _ in range(iters)] for _ in range(idx_or_vu)]
        tokens = state[idx_or_vu]
        lats, errs = [], 0
        for anon_cookie, csrf_token in tokens:
            t0 = time.perf_counter()
            try:
                st, loc, _ = post_login_once(anon_cookie, csrf_token, VOL_EMAIL, DEMO_PASS)
                if st != 302 or "error" in loc:
                    errs += 1
            except Exception:
                errs += 1
            lats.append((time.perf_counter() - t0) * 1000.0)
        return lats, errs

    auth_argon2_runs = run_parallel_profile("auth_argon2_only", vu_levels, 12, auth_login_factory)

    # 5. Пошук рекомендацій через stateless HTTP Basic Auth (Argon2id + SQL + скоринг на кожному запиті)
    def rec_basic_factory(mode, idx_or_vu, iters, state=None):
        if mode == "prepare":
            return None
        url = f"{BASE_URL}/api/volunteer/recommendations?limit=6"
        lats, errs = [], 0
        for _ in range(iters):
            t0 = time.perf_counter()
            try:
                with urllib.request.urlopen(urllib.request.Request(url, headers=auth_hdr), timeout=20) as resp:
                    resp.read()
                    if resp.status >= 400:
                        errs += 1
            except Exception:
                errs += 1
            lats.append((time.perf_counter() - t0) * 1000.0)
        return lats, errs

    rec_basic_runs = run_parallel_profile("recommendations_basic_only", vu_levels, 12, rec_basic_factory)

    # 6. Відтворення змішаного профілю (50% публічний каталог + 50% рекомендації з Basic Auth) з роздільною фіксацією
    print("==> Змішаний профіль (50% каталог + 50% рекомендації з Basic Auth) із роздільною фіксацією затримок...")
    mixed_runs = []
    for vu in vu_levels:
        all_lats: list[float] = []
        pub_part_lats: list[float] = []
        rec_basic_part_lats: list[float] = []
        errors = 0
        iterations_per_vu = 24

        def mixed_worker(_idx: int):
            l_all, l_pub, l_rec = [], [], []
            l_err = 0
            for step in range(iterations_per_vu):
                is_pub = step % 2 == 0
                url = (
                    f"{BASE_URL}/api/public/tasks?page=0&size=6&onlyOpen=true"
                    if is_pub
                    else f"{BASE_URL}/api/volunteer/recommendations?limit=6"
                )
                headers = {} if is_pub else auth_hdr
                t0 = time.perf_counter()
                try:
                    with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=20) as resp:
                        resp.read()
                        if resp.status >= 400:
                            l_err += 1
                except Exception:
                    l_err += 1
                dt_ms = (time.perf_counter() - t0) * 1000.0
                l_all.append(dt_ms)
                if is_pub:
                    l_pub.append(dt_ms)
                else:
                    l_rec.append(dt_ms)
            return l_all, l_pub, l_rec, l_err

        t_start = time.perf_counter()
        with concurrent.futures.ThreadPoolExecutor(max_workers=vu) as ex:
            futures = [ex.submit(mixed_worker, i) for i in range(vu)]
            snap = sample_actuator_telemetry()
            for fut in concurrent.futures.as_completed(futures):
                la, lp, lr, le = fut.result()
                all_lats.extend(la)
                pub_part_lats.extend(lp)
                rec_basic_part_lats.extend(lr)
                errors += le
        elapsed_s = time.perf_counter() - t_start
        snap_after = sample_actuator_telemetry()

        entry = {"virtual_users": vu}
        entry.update(summarize_latencies(all_lats, errors, elapsed_s))
        entry["jvm_memory_mb"] = max(snap["jvm_mem_mb"], snap_after["jvm_mem_mb"])
        entry["process_cpu_pct"] = max(snap["cpu_pct"], snap_after["cpu_pct"])
        entry["split_public_tasks"] = summarize_latencies(pub_part_lats, 0)
        entry["split_recommendations_basic"] = summarize_latencies(rec_basic_part_lats, 0)
        mixed_runs.append(entry)
        print(
            f"   [mixed_basic] {vu:2d} VU: total p95={entry['p95_ms']} ms "
            f"(public p95={entry['split_public_tasks']['p95_ms']} ms, "
            f"rec+Basic p95={entry['split_recommendations_basic']['p95_ms']} ms), "
            f"rps={entry['rps']}, jvm={entry['jvm_memory_mb']} MB"
        )

    return {
        "runs": mixed_runs,
        "telemetry": mixed_runs,
        "single_thread_breakdown": single_breakdown,
        "isolated_profiles": {
            "public_catalog_only": public_runs,
            "recommendations_session_only": rec_session_runs,
            "auth_argon2_only": auth_argon2_runs,
            "recommendations_basic_only": rec_basic_runs,
        },
    }


def psql_exec(db: str, sql: str) -> str:
    cmd = [
        "docker", "exec", "-i", "volunthub-postgres",
        "psql", "-U", "volunthub", "-d", db, "-Atc", sql
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", check=True)
    return proc.stdout.strip()


def run_volume_tests() -> dict:
    print("==> Підготовка ізольованої бази volunthub_volume у Docker PostgreSQL для об'ємного тестування...")
    psql_exec("postgres", "DROP DATABASE IF EXISTS volunthub_volume;")
    psql_exec("postgres", "CREATE DATABASE volunthub_volume;")

    migration_sql = (ROOT / "src" / "main" / "resources" / "db" / "migration" / "V1__init_schema.sql").read_text(encoding="utf-8")
    subprocess.run(
        ["docker", "exec", "-i", "volunthub-postgres", "psql", "-U", "volunthub", "-d", "volunthub_volume"],
        input=migration_sql, text=True, encoding="utf-8", check=True, capture_output=True
    )

    scales = [100, 1000, 10000]
    volume_rows = []

    target_query = """
        SELECT t.id, t.title, t.urgency, t.deadline_at, i.location_city
        FROM tasks t
        JOIN initiatives i ON i.id = t.initiative_id
        WHERE t.status = 'OPEN'
          AND i.status = 'ACTIVE'
          AND i.location_city = 'Одеса'
          AND t.urgency = 'CRITICAL'
        ORDER BY t.deadline_at ASC
        LIMIT 20;
    """

    for n in scales:
        psql_exec("volunthub_volume", "TRUNCATE execution_reports, applications, task_required_skills, tasks, initiatives, volunteer_skills, skills, users RESTART IDENTITY CASCADE;")
        seed_sql = f"""
        INSERT INTO skills (code, title, category) VALUES
            ('SK_1', 'Домедична просвіта', 'Безпека'),
            ('SK_2', 'Екологічний аудит', 'Екологія'),
            ('SK_3', 'Вебдоступність WCAG', 'ІТ'),
            ('SK_4', 'Логістика складу', 'Організація');

        INSERT INTO users (email, password_hash, full_name, role, city, phone)
        SELECT 'user' || g || '@volunthub.ua', 'argon2hash', 'Користувач ' || g,
               CASE WHEN g <= 10 THEN 'COORDINATOR' ELSE 'VOLUNTEER' END,
               (ARRAY['Одеса','Львів','Київ','Дніпро','Харків'])[1 + (g % 5)],
               '+380500000000'
        FROM generate_series(1, 220) AS g;

        INSERT INTO initiatives (coordinator_id, title, category, location_city, summary, status, starts_on, ends_on)
        SELECT 1 + (g % 10),
               'Ініціатива громади #' || g,
               (ARRAY['Екологія','Освіта та ІТ','Зоозахист','Безпека'])[1 + (g % 4)],
               (ARRAY['Одеса','Львів','Київ','Дніпро','Харків'])[1 + (g % 5)],
               'Синтетичний опис ініціативи для об''ємного експерименту.',
               CASE WHEN g % 10 = 0 THEN 'COMPLETED' ELSE 'ACTIVE' END,
               CURRENT_DATE - 10, CURRENT_DATE + 60
        FROM generate_series(1, GREATEST(20, {n} / 10)) AS g;

        INSERT INTO tasks (initiative_id, title, description, location_text, work_format, urgency, max_volunteers, approved_count, estimated_hours, deadline_at, status)
        SELECT 1 + (g % GREATEST(20, {n} / 10)),
               'Волонтерське завдання #' || g,
               'Докладний синтетичний опис робіт для перевірки планів виконання PostgreSQL при обсязі {n} записів.',
               'Навчальна локація #' || g,
               (ARRAY['ONSITE','REMOTE','HYBRID'])[1 + (g % 3)],
               (ARRAY['NORMAL','HIGH','CRITICAL'])[1 + (g % 3)],
               5, (g % 3), 4.0,
               NOW() + ((1 + (g % 45)) || ' days')::interval,
               CASE WHEN g % 8 = 0 THEN 'COMPLETED' ELSE 'OPEN' END
        FROM generate_series(1, {n}) AS g;

        INSERT INTO task_required_skills (task_id, skill_id, min_level, mandatory, weight)
        SELECT g, 1 + (g % 4), 2, (g % 2 = 0), 4
        FROM generate_series(1, {n}) AS g;

        INSERT INTO applications (task_id, volunteer_id, motivation, match_score, status)
        SELECT 1 + (g % {n}), 11 + (g % 200), 'Мотиваційний запис учасника #' || g, 82.5,
               (ARRAY['PENDING','APPROVED','REJECTED'])[1 + (g % 3)]
        FROM generate_series(1, {n}) AS g
        ON CONFLICT DO NOTHING;

        ANALYZE;
        """
        psql_exec("volunthub_volume", seed_sql)

        idx_times = []
        explain_with_idx = ""
        for run_i in range(9):
            out = psql_exec("volunthub_volume", "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + target_query)
            parsed = json.loads(out)[0]
            idx_times.append(parsed["Execution Time"])
            if run_i == 8:
                explain_with_idx = psql_exec("volunthub_volume", "EXPLAIN (ANALYZE, BUFFERS) " + target_query)

        psql_exec("volunthub_volume", """
            DROP INDEX IF EXISTS idx_tasks_status_urgency_deadline;
            DROP INDEX IF EXISTS idx_tasks_initiative_status;
            DROP INDEX IF EXISTS idx_initiatives_status_category_city;
            ANALYZE;
        """)
        seq_times = []
        explain_no_idx = ""
        for run_i in range(9):
            out = psql_exec("volunthub_volume", "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + target_query)
            parsed = json.loads(out)[0]
            seq_times.append(parsed["Execution Time"])
            if run_i == 8:
                explain_no_idx = psql_exec("volunthub_volume", "EXPLAIN (ANALYZE, BUFFERS) " + target_query)

        psql_exec("volunthub_volume", """
            CREATE INDEX idx_initiatives_status_category_city ON initiatives (status, category, location_city);
            CREATE INDEX idx_tasks_initiative_status ON tasks (initiative_id, status);
            CREATE INDEX idx_tasks_status_urgency_deadline ON tasks (status, urgency, deadline_at ASC);
            ANALYZE;
        """)

        idx_times.sort()
        seq_times.sort()
        row = {
            "records_tasks": n,
            "median_no_index_ms": round(seq_times[len(seq_times) // 2], 3),
            "median_with_index_ms": round(idx_times[len(idx_times) // 2], 3),
            "speedup_factor": round(seq_times[len(seq_times) // 2] / max(0.01, idx_times[len(idx_times) // 2]), 2),
            "explain_no_index": explain_no_idx,
            "explain_with_index": explain_with_idx,
        }
        volume_rows.append(row)
        print(f"   Обсяг N={n}: без індексів={row['median_no_index_ms']} мс, з індексами={row['median_with_index_ms']} мс (прискорення x{row['speedup_factor']})")

    psql_exec("postgres", "DROP DATABASE IF EXISTS volunthub_volume;")
    return {"scales": volume_rows}


def capture_jacoco_screenshot():
    if not JACOCO_HTML.exists():
        print("==> Увага: target/site/jacoco/index.html не знайдено.")
        return
    SCREENSHOTS_DIR.mkdir(parents=True, exist_ok=True)
    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        jctx = browser.new_context(viewport={"width": 1180, "height": 620})
        jpage = jctx.new_page()
        jpage.goto(JACOCO_HTML.as_uri(), wait_until="networkidle")
        jpage.screenshot(path=str(SCREENSHOTS_DIR / "09_jacoco_coverage.png"), full_page=True)
        jctx.close()
        browser.close()
    print("==> Оновлений скріншот JaCoCo збережено у docs/screenshots/09_jacoco_coverage.png")


def capture_ui_screenshots():
    print("==> Зняття реальних скріншотів запущеного застосунку через Playwright...")
    SCREENSHOTS_DIR.mkdir(parents=True, exist_ok=True)

    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)

        guest_ctx = browser.new_context(viewport={"width": 1280, "height": 880}, locale="uk-UA")
        page = guest_ctx.new_page()
        page.goto(f"{BASE_URL}/tasks", wait_until="networkidle")
        page.screenshot(path=str(SCREENSHOTS_DIR / "01_catalog_desktop.png"), full_page=False)

        page.goto(f"{BASE_URL}/tasks?query=%D0%9D%D0%B5%D1%96%D1%81%D0%BD%D1%83%D1%8E%D1%87%D0%B0%D0%86%D0%BD%D1%96%D1%86%D1%96%D0%B0%D1%82%D0%B8%D0%B2%D0%B0", wait_until="networkidle")
        page.screenshot(path=str(SCREENSHOTS_DIR / "02_empty_search.png"), full_page=False)
        guest_ctx.close()

        vol_ctx = browser.new_context(viewport={"width": 1280, "height": 920}, locale="uk-UA")
        vpage = vol_ctx.new_page()
        vpage.goto(f"{BASE_URL}/login", wait_until="networkidle")
        vpage.fill("#username", VOL_EMAIL)
        vpage.fill("#password", DEMO_PASS)
        vpage.click('button[type="submit"]')
        vpage.wait_for_url("**/volunteer/dashboard", wait_until="networkidle")
        vpage.screenshot(path=str(SCREENSHOTS_DIR / "03_volunteer_recommendations.png"), full_page=False)

        vpage.goto(f"{BASE_URL}/tasks/3", wait_until="networkidle")
        vpage.fill("#motivation", "Закоротко")
        vpage.click('form[action="/volunteer/applications"] button[type="submit"]')
        vpage.wait_for_load_state("networkidle")
        vpage.screenshot(path=str(SCREENSHOTS_DIR / "04_task_apply_validation_error.png"), full_page=False)

        vpage.fill("#motivation", "Проводила підготовку школярів до олімпіад з інформатики, маю готові конспекти та вільні вечори вівторка й четверга.")
        vpage.click('form[action="/volunteer/applications"] button[type="submit"]')
        vpage.wait_for_url("**/volunteer/dashboard", wait_until="networkidle")
        vpage.reload(wait_until="networkidle")
        vpage.locator("#apps-heading").scroll_into_view_if_needed()
        vpage.screenshot(path=str(SCREENSHOTS_DIR / "05_application_saved_after_f5.png"), full_page=False)

        vpage.goto(f"{BASE_URL}/coordinator/dashboard", wait_until="networkidle")
        vpage.screenshot(path=str(SCREENSHOTS_DIR / "06_access_denied_403.png"), full_page=False)
        vol_ctx.close()

        coord_ctx = browser.new_context(viewport={"width": 1280, "height": 940}, locale="uk-UA")
        cpage = coord_ctx.new_page()
        cpage.goto(f"{BASE_URL}/login", wait_until="networkidle")
        cpage.fill("#username", COORD_EMAIL)
        cpage.fill("#password", DEMO_PASS)
        cpage.click('button[type="submit"]')
        cpage.wait_for_url("**/coordinator/dashboard", wait_until="networkidle")
        cpage.screenshot(path=str(SCREENSHOTS_DIR / "07_coordinator_dashboard.png"), full_page=False)
        coord_ctx.close()

        mob_ctx = browser.new_context(viewport={"width": 360, "height": 800}, locale="uk-UA", is_mobile=True)
        mpage = mob_ctx.new_page()
        mpage.goto(f"{BASE_URL}/tasks", wait_until="networkidle")
        mpage.screenshot(path=str(SCREENSHOTS_DIR / "08_mobile_360px.png"), full_page=False)
        mob_ctx.close()

        if JACOCO_HTML.exists():
            jctx = browser.new_context(viewport={"width": 1180, "height": 620})
            jpage = jctx.new_page()
            jpage.goto(JACOCO_HTML.as_uri(), wait_until="networkidle")
            jpage.screenshot(path=str(SCREENSHOTS_DIR / "09_jacoco_coverage.png"), full_page=True)
            jctx.close()

        browser.close()
    print("==> Усі 9 реальних скріншотів збережено у docs/screenshots/.")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--keep-volume", action="store_true", help="Зберегти існуючий розділ volume_testing у JSON")
    parser.add_argument("--jacoco-only-screenshot", action="store_true", help="Оновити лише скріншот JaCoCo без перезапису UI-скріншотів")
    args = parser.parse_args()

    bench_path = EVIDENCE_DIR / "benchmark_results.json"
    existing = json.loads(bench_path.read_text(encoding="utf-8")) if bench_path.exists() else {}

    env_info = {
        "os": platform.platform(),
        "processor": platform.processor(),
        "python": platform.python_version(),
        "timestamp": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
    }
    load_res = run_load_tests()
    if args.keep_volume and "volume_testing" in existing:
        vol_res = existing["volume_testing"]
    else:
        vol_res = run_volume_tests()

    if args.jacoco_only_screenshot:
        capture_jacoco_screenshot()
    else:
        capture_ui_screenshots()

    EVIDENCE_DIR.mkdir(parents=True, exist_ok=True)
    summary = {
        "environment": env_info,
        "load_testing": load_res,
        "volume_testing": vol_res,
    }
    bench_path.write_text(
        json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    print("==> Протокол вимірювань збережено у evidence/benchmark_results.json")


if __name__ == "__main__":
    main()
