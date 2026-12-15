#!/usr/bin/env bash
#
# Hydrogen SIS — Wipe Demo Data & Initialize a Clean Empty Production District on GCP VM
#
# Drops demo databases (district_a, district_b), creates a fresh empty database (hydrogen_main),
# runs Flyway V001-V042 with ZERO demo students/staff/records, seeds only:
#   - Your district name
#   - 1 starter school
#   - Current school year (2026-27)
#   - Your real district_admin account (email_otp)
# Preserves your existing /etc/hydrogen/application.yml (SMTP, keys) and Caddy HTTPS config.
#
# Usage in Google Cloud Shell:
#   bash reset-clean-district.sh --district-name "My School District" --school-name "My High School" --admin-email "bigguycrapper@gmail.com"
#

set -euo pipefail

VM_NAME="${GCP_VM_NAME:-hydrogen-sis-demo}"
ZONE="${GCP_ZONE:-us-central1-a}"
DISTRICT_NAME=""
DISTRICT_SLUG="main"
SCHOOL_NAME=""
ADMIN_EMAIL="bigguycrapper@gmail.com"
ADMIN_NAME="District Administrator"
APP_HOST="skyward.crapper.mov"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --vm-name)       VM_NAME="$2"; shift 2 ;;
    --zone)          ZONE="$2"; shift 2 ;;
    --district-name) DISTRICT_NAME="$2"; shift 2 ;;
    --slug)          DISTRICT_SLUG="$2"; shift 2 ;;
    --school-name)   SCHOOL_NAME="$2"; shift 2 ;;
    --admin-email)   ADMIN_EMAIL="$2"; shift 2 ;;
    --admin-name)    ADMIN_NAME="$2"; shift 2 ;;
    --domain)        APP_HOST="$2"; shift 2 ;;
    *) echo "Unknown option: $1" >&2; exit 1 ;;
  esac
done

if [[ -z "${DISTRICT_NAME}" ]]; then
  read -r -p "New district name [Oakridge Public Schools]: " DISTRICT_NAME
  DISTRICT_NAME="${DISTRICT_NAME:-Oakridge Public Schools}"
fi
if [[ -z "${SCHOOL_NAME}" ]]; then
  read -r -p "First school name [Oakridge High School]: " SCHOOL_NAME
  SCHOOL_NAME="${SCHOOL_NAME:-Oakridge High School}"
fi

ADMIN_EMAIL="$(printf '%s' "${ADMIN_EMAIL}" | tr '[:upper:]' '[:lower:]' | xargs)"

# Escape single quotes for T-SQL
SQL_DISTRICT_NAME="${DISTRICT_NAME//\'/\'\'}"
SQL_SCHOOL_NAME="${SCHOOL_NAME//\'/\'\'}"
SQL_ADMIN_NAME="${ADMIN_NAME//\'/\'\'}"

echo "Resetting VM '${VM_NAME}' (${ZONE}) to a clean empty district:"
echo "  District : ${DISTRICT_NAME} (slug: ${DISTRICT_SLUG})"
echo "  School   : ${SCHOOL_NAME}"
echo "  Admin    : ${ADMIN_EMAIL}"
echo "  Host     : https://${APP_HOST}"
echo ""

gcloud compute ssh "${VM_NAME}" --zone="${ZONE}" --quiet --command="sudo bash -s" <<REMOTE_EOF
set -euo pipefail
SQLCMD="/opt/mssql-tools18/bin/sqlcmd"
SQL_SA_PW="\$(cat /etc/hydrogen/sql-sa.pw)"

echo "[1/5] Stopping hydrogen-sis..."
systemctl stop hydrogen-sis

echo "[2/5] Dropping demo databases (district_a, district_b) & creating fresh hydrogen_main..."
"\${SQLCMD}" -I -S 127.0.0.1,1433 -U sa -P "\${SQL_SA_PW}" -C -b -Q "
SET QUOTED_IDENTIFIER ON;
IF DB_ID(N'district_a') IS NOT NULL BEGIN ALTER DATABASE [district_a] SET SINGLE_USER WITH ROLLBACK IMMEDIATE; DROP DATABASE [district_a]; END
IF DB_ID(N'district_b') IS NOT NULL BEGIN ALTER DATABASE [district_b] SET SINGLE_USER WITH ROLLBACK IMMEDIATE; DROP DATABASE [district_b]; END
IF DB_ID(N'hydrogen_main') IS NOT NULL BEGIN ALTER DATABASE [hydrogen_main] SET SINGLE_USER WITH ROLLBACK IMMEDIATE; DROP DATABASE [hydrogen_main]; END
CREATE DATABASE [hydrogen_main];
"

echo "[3/5] Running Flyway migrations (V001-V042) with ZERO demo data..."
rm -f /tmp/clean-setup.token /tmp/clean-setup.lock /tmp/clean-setup.log
TEMP_KEY="\$(openssl rand -base64 32)"
java -Xmx768m -jar /opt/hydrogen/hydrogen-app.jar \
  --server.address=127.0.0.1 \
  --server.port=18080 \
  --hydrogen.setup.enabled=true \
  --hydrogen.setup.token-file=/tmp/clean-setup.token \
  --hydrogen.auth.secret-key="\${TEMP_KEY}" \
  --hydrogen.worker.scheduler.polling-interval-ms=3600000 \
  >/tmp/clean-setup.log 2>&1 &
SETUP_PID=\$!

READY="false"
for i in \$(seq 1 45); do
  if ! kill -0 "\${SETUP_PID}" 2>/dev/null; then
    echo "ERROR: Setup server exited early:" >&2
    tail -n 40 /tmp/clean-setup.log >&2
    exit 1
  fi
  if [[ -s /tmp/clean-setup.token ]] && curl -fsS "http://127.0.0.1:18080/healthz" >/dev/null 2>&1; then
    READY="true"
    break
  fi
  sleep 1
done
if [[ "\${READY}" != "true" ]]; then
  kill "\${SETUP_PID}" 2>/dev/null || true
  echo "ERROR: Setup server timed out." >&2
  tail -n 40 /tmp/clean-setup.log >&2
  exit 1
fi

SETUP_TOKEN="\$(tr -d '[:space:]' < /tmp/clean-setup.token)"
HTTP_CODE="\$(curl -s -o /tmp/setup-resp.html -w '%{http_code}' -X POST "http://127.0.0.1:18080/setup/initialize" \
  --data-urlencode "token=\${SETUP_TOKEN}" \
  --data-urlencode "mode=single" \
  --data-urlencode "slug=${DISTRICT_SLUG}" \
  --data-urlencode "host=127.0.0.1" \
  --data-urlencode "port=1433" \
  --data-urlencode "database=hydrogen_main" \
  --data-urlencode "username=sa" \
  --data-urlencode "password=\${SQL_SA_PW}" \
  --data-urlencode "trustServerCertificate=true")"

kill "\${SETUP_PID}" 2>/dev/null || true
wait "\${SETUP_PID}" 2>/dev/null || true
rm -f /tmp/clean-setup.token /tmp/clean-setup.lock

if [[ "\${HTTP_CODE}" != "200" ]]; then
  echo "ERROR: /setup/initialize returned HTTP \${HTTP_CODE}" >&2
  tail -n 40 /tmp/clean-setup.log >&2
  exit 1
fi
echo "      All 42 Flyway migrations applied cleanly."

echo "[4/5] Registering clean district, starter school, 2026-27 year & admin account..."
"\${SQLCMD}" -I -S 127.0.0.1,1433 -U sa -P "\${SQL_SA_PW}" -C -d hydrogen_control -b -Q "
SET QUOTED_IDENTIFIER ON;
DELETE FROM dbo.district_hostnames;
DELETE FROM dbo.districts;
INSERT INTO dbo.districts (slug, display_name, jdbc_url, username, password, status)
VALUES (
  N'${DISTRICT_SLUG}',
  N'${SQL_DISTRICT_NAME}',
  N'jdbc:sqlserver://127.0.0.1:1433;databaseName=hydrogen_main;encrypt=true;trustServerCertificate=true',
  N'sa',
  N'\${SQL_SA_PW}',
  N'active'
);
INSERT INTO dbo.district_hostnames (hostname, district_id)
SELECT N'${APP_HOST}', id FROM dbo.districts WHERE slug = N'${DISTRICT_SLUG}';
"

"\${SQLCMD}" -I -S 127.0.0.1,1433 -U sa -P "\${SQL_SA_PW}" -C -d hydrogen_main -b -Q "
SET QUOTED_IDENTIFIER ON;
INSERT INTO dbo.districts (slug, name) VALUES (N'${DISTRICT_SLUG}', N'${SQL_DISTRICT_NAME}');
DECLARE @did BIGINT = SCOPE_IDENTITY();
INSERT INTO dbo.schools (district_id, name) VALUES (@did, N'${SQL_SCHOOL_NAME}');
INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1);

INSERT INTO dbo.users (email, display_name, status)
VALUES (N'${ADMIN_EMAIL}', N'${SQL_ADMIN_NAME}', N'active');
DECLARE @uid BIGINT = SCOPE_IDENTITY();
DECLARE @rid BIGINT = (SELECT id FROM dbo.roles WHERE role_key = N'district_admin');
INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
VALUES (@uid, @rid, NULL, 1);
INSERT INTO dbo.auth_identities (user_id, provider, email)
VALUES (@uid, N'email_otp', N'${ADMIN_EMAIL}');
"

echo "[5/5] Restarting hydrogen-sis..."
systemctl start hydrogen-sis
for i in \$(seq 1 45); do
  if curl -fsS "http://127.0.0.1:8080/healthz" >/dev/null 2>&1; then
    echo "DONE! Clean district '${DISTRICT_NAME}' is live at https://${APP_HOST}/sign-in"
    exit 0
  fi
  sleep 2
done
echo "ERROR: hydrogen-sis did not become healthy:" >&2
journalctl -u hydrogen-sis -n 40 --no-pager >&2
exit 1
REMOTE_EOF
