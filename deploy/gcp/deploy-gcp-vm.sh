#!/usr/bin/env bash
#
# Hydrogen SIS — One-Command Google Cloud Shell Deployer (Single Cheapest Reasonable VM)
#
# Provisions a single GCE e2-medium VM (2 vCPU, 4 GB RAM, 30 GB pd-standard, ~$26/mo in GCP credits)
# running:
#   - Microsoft SQL Server 2022 Express (Linux, capped at 1400 MB RAM)
#   - Eclipse Temurin JDK 25 + Hydrogen SIS (production mode, real sign-in, zero dev-sign-in bypass)
#   - Caddy reverse proxy with automatic Let's Encrypt HTTPS (<ip>.sslip.io or custom domain)
#   - Full 150-student District A showcase dataset (V001-V042) pre-seeded on first boot
#   - Real Email OTP sign-in (via your SMTP relay, OR built-in loopback-only OTP viewer via SSH)
#     + real WebAuthn Passkeys over HTTPS at /account/security
#
# Usage in Google Cloud Shell (https://shell.cloud.google.com):
#   bash deploy-gcp-vm.sh --jar-url "https://.../hydrogen-app.jar" --jar-sha256 "<sha256>"
#   # or with a locally uploaded JAR in Cloud Shell:
#   bash deploy-gcp-vm.sh --jar ./hydrogen-app-0.1.0-SNAPSHOT.jar
#

set -euo pipefail

# ---- Defaults ------------------------------------------------------------------------------------
PROJECT_ID="${GCP_PROJECT_ID:-$(gcloud config get-value project 2>/dev/null || true)}"
ZONE="${GCP_ZONE:-us-central1-a}"
VM_NAME="${GCP_VM_NAME:-hydrogen-sis-demo}"
MACHINE_TYPE="${GCP_MACHINE_TYPE:-e2-medium}"
DISK_SIZE="${GCP_DISK_SIZE:-30GB}"
CUSTOM_DOMAIN="${HYDROGEN_DOMAIN:-}"
ADMIN_EMAIL="${HYDROGEN_ADMIN_EMAIL:-}"
ADMIN_NAME="${HYDROGEN_ADMIN_NAME:-District Administrator}"
JAR_LOCAL="${HYDROGEN_JAR_LOCAL:-}"
JAR_URL="${HYDROGEN_JAR_URL:-}"
JAR_SHA256="${HYDROGEN_JAR_SHA256:-}"
SEED_DEMO="${HYDROGEN_SEED_DEMO:-true}"

SMTP_HOST="${HYDROGEN_SMTP_HOST:-}"
SMTP_PORT="${HYDROGEN_SMTP_PORT:-587}"
SMTP_TLS="${HYDROGEN_SMTP_TLS:-starttls}"
SMTP_USER="${HYDROGEN_SMTP_USER:-}"
SMTP_PASS="${HYDROGEN_SMTP_PASS:-}"
SMTP_FROM="${HYDROGEN_SMTP_FROM:-}"
NON_INTERACTIVE="false"

# ---- CLI Flag Parsing ----------------------------------------------------------------------------
while [[ $# -gt 0 ]]; do
  case "$1" in
    --project)       PROJECT_ID="$2"; shift 2 ;;
    --zone)          ZONE="$2"; shift 2 ;;
    --vm-name)       VM_NAME="$2"; shift 2 ;;
    --machine-type)  MACHINE_TYPE="$2"; shift 2 ;;
    --disk-size)     DISK_SIZE="$2"; shift 2 ;;
    --domain)        CUSTOM_DOMAIN="$2"; shift 2 ;;
    --admin-email)   ADMIN_EMAIL="$2"; shift 2 ;;
    --admin-name)    ADMIN_NAME="$2"; shift 2 ;;
    --jar)           JAR_LOCAL="$2"; shift 2 ;;
    --jar-url)       JAR_URL="$2"; shift 2 ;;
    --jar-sha256)    JAR_SHA256="$2"; shift 2 ;;
    --seed-demo)     SEED_DEMO="$2"; shift 2 ;;
    --smtp-host)     SMTP_HOST="$2"; shift 2 ;;
    --smtp-port)     SMTP_PORT="$2"; shift 2 ;;
    --smtp-tls)      SMTP_TLS="$2"; shift 2 ;;
    --smtp-user)     SMTP_USER="$2"; shift 2 ;;
    --smtp-pass)     SMTP_PASS="$2"; shift 2 ;;
    --smtp-from)     SMTP_FROM="$2"; shift 2 ;;
    --yes)           NON_INTERACTIVE="true"; shift ;;
    -h|--help)
      sed -n '3,22p' "$0"
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      exit 1
      ;;
  esac
done

echo "================================================================================"
echo "  Hydrogen SIS — Google Cloud Single-VM Production Pilot Deployer"
echo "================================================================================"
echo ""

# ---- 1. Verify gcloud & Select Project -----------------------------------------------------------
if ! command -v gcloud >/dev/null 2>&1; then
  echo "ERROR: gcloud CLI not found. Run this script inside Google Cloud Shell:" >&2
  echo "       https://shell.cloud.google.com" >&2
  exit 1
fi

if [[ -z "${PROJECT_ID}" || "${PROJECT_ID}" == "(unset)" ]]; then
  echo "Available GCP projects:"
  gcloud projects list --format="table(projectId,name)"
  echo ""
  read -r -p "Enter your GCP Project ID: " PROJECT_ID
fi
if [[ -z "${PROJECT_ID}" ]]; then
  echo "ERROR: A GCP Project ID is required." >&2
  exit 1
fi

gcloud config set project "${PROJECT_ID}" >/dev/null
echo "Using GCP Project : ${PROJECT_ID}"
echo "Zone / Machine    : ${ZONE} / ${MACHINE_TYPE} (${DISK_SIZE} pd-standard, ~\$26/mo)"
echo "VM Name           : ${VM_NAME}"
echo ""

# ---- 2. Verify JAR Source ------------------------------------------------------------------------
if [[ -z "${JAR_LOCAL}" && -z "${JAR_URL}" ]]; then
  for candidate in "./hydrogen-app-0.1.0-SNAPSHOT.jar" "./hydrogen-app.jar" "$HOME/hydrogen-app-0.1.0-SNAPSHOT.jar"; do
    if [[ -f "${candidate}" ]]; then
      JAR_LOCAL="${candidate}"
      break
    fi
  done
fi

if [[ -z "${JAR_LOCAL}" && -z "${JAR_URL}" ]]; then
  echo "ERROR: No Hydrogen JAR provided. Pass --jar-url <url> or upload hydrogen-app-0.1.0-SNAPSHOT.jar" >&2
  echo "       to Cloud Shell and pass --jar ./hydrogen-app-0.1.0-SNAPSHOT.jar." >&2
  exit 1
fi
if [[ -n "${JAR_LOCAL}" && ! -f "${JAR_LOCAL}" ]]; then
  echo "ERROR: Local JAR not found: ${JAR_LOCAL}" >&2
  exit 1
fi

# ---- 3. Interactive Prompts (Email & Optional SMTP) ----------------------------------------------
if [[ "${NON_INTERACTIVE}" != "true" ]]; then
  if [[ -z "${ADMIN_EMAIL}" ]]; then
    echo "Enter the email address you want to sign in with as District Administrator"
    echo "(real Email OTP sign-in; you can register a Passkey right after first login):"
    read -r -p "Admin email [admin@pilot.local]: " ADMIN_EMAIL
  fi
  if [[ -z "${CUSTOM_DOMAIN}" ]]; then
    echo ""
    read -r -p "Custom domain pointing to this VM (press Enter for automatic free <ip>.sslip.io HTTPS): " CUSTOM_DOMAIN
  fi
  if [[ -z "${SMTP_HOST}" ]]; then
    echo ""
    echo "Optional: Configure real SMTP now so 6-digit sign-in codes go straight to your inbox"
    echo "(e.g. smtp.gmail.com, smtp-relay.brevo.com, smtp.resend.com)."
    echo "Press Enter to skip for now — a private loopback-only OTP viewer will be enabled instead,"
    echo "and you can configure SMTP anytime inside /district/communications."
    read -r -p "SMTP host (blank = use SSH OTP viewer): " SMTP_HOST
    if [[ -n "${SMTP_HOST}" ]]; then
      read -r -p "SMTP port [587]: " _port
      SMTP_PORT="${_port:-587}"
      read -r -p "SMTP TLS mode (starttls/smtps) [starttls]: " _tls
      SMTP_TLS="${_tls:-starttls}"
      read -r -p "SMTP username: " SMTP_USER
      read -r -s -p "SMTP password / app password: " SMTP_PASS
      echo ""
      read -r -p "SMTP From address [${SMTP_USER}]: " _from
      SMTP_FROM="${_from:-${SMTP_USER}}"
    fi
  fi
fi

ADMIN_EMAIL="${ADMIN_EMAIL:-admin@pilot.local}"
ADMIN_EMAIL="$(printf '%s' "${ADMIN_EMAIL}" | tr '[:upper:]' '[:lower:]' | xargs)"
CUSTOM_DOMAIN="$(printf '%s' "${CUSTOM_DOMAIN}" | tr '[:upper:]' '[:lower:]' | xargs)"

# Validate admin email characters before SQL interpolation
if [[ ! "${ADMIN_EMAIL}" =~ ^[a-z0-9._%+-]+@[a-z0-9.-]+\.[a-z]{2,}$ ]]; then
  echo "ERROR: Invalid admin email format: ${ADMIN_EMAIL}" >&2
  exit 1
fi
if [[ -n "${CUSTOM_DOMAIN}" && ! "${CUSTOM_DOMAIN}" =~ ^[a-z0-9.-]+\.[a-z]{2,}$ ]]; then
  echo "ERROR: Invalid custom domain format: ${CUSTOM_DOMAIN}" >&2
  exit 1
fi

# ---- 4. Enable Compute API & Firewall ------------------------------------------------------------
echo ""
echo "[1/5] Ensuring Compute Engine API & HTTP/HTTPS firewall rule..."
gcloud services enable compute.googleapis.com --project="${PROJECT_ID}" --quiet

if ! gcloud compute firewall-rules describe allow-hydrogen-http-https --project="${PROJECT_ID}" >/dev/null 2>&1; then
  gcloud compute firewall-rules create allow-hydrogen-http-https \
    --project="${PROJECT_ID}" \
    --allow=tcp:80,tcp:443 \
    --target-tags=hydrogen-web \
    --description="Allow HTTP/HTTPS (Caddy + Let's Encrypt) to Hydrogen SIS" \
    --quiet
else
  echo "      Firewall rule allow-hydrogen-http-https already exists."
fi

# ---- 5. Create GCE VM (Idempotent) ---------------------------------------------------------------
echo "[2/5] Creating GCE VM '${VM_NAME}' (${MACHINE_TYPE}, Ubuntu 22.04 LTS, ${DISK_SIZE})..."
if ! gcloud compute instances describe "${VM_NAME}" --zone="${ZONE}" --project="${PROJECT_ID}" >/dev/null 2>&1; then
  gcloud compute instances create "${VM_NAME}" \
    --project="${PROJECT_ID}" \
    --zone="${ZONE}" \
    --machine-type="${MACHINE_TYPE}" \
    --image-family=ubuntu-2204-lts \
    --image-project=ubuntu-os-cloud \
    --boot-disk-size="${DISK_SIZE}" \
    --boot-disk-type=pd-standard \
    --tags=hydrogen-web \
    --quiet
else
  echo "      VM '${VM_NAME}' already exists — reusing it."
fi

EXTERNAL_IP="$(gcloud compute instances describe "${VM_NAME}" \
  --zone="${ZONE}" --project="${PROJECT_ID}" \
  --format='get(networkInterfaces[0].accessConfigs[0].natIP)')"

if [[ -z "${EXTERNAL_IP}" ]]; then
  echo "ERROR: Could not resolve external IP for VM '${VM_NAME}'." >&2
  exit 1
fi

if [[ -n "${CUSTOM_DOMAIN}" ]]; then
  APP_HOST="${CUSTOM_DOMAIN}"
else
  APP_HOST="$(printf '%s' "${EXTERNAL_IP}" | tr '.' '-').sslip.io"
fi

echo "      External IP : ${EXTERNAL_IP}"
echo "      HTTPS Host  : https://${APP_HOST}"

# ---- 6. Wait for SSH & Upload/Stage Artifacts ----------------------------------------------------
echo "[3/5] Waiting for SSH on '${VM_NAME}'..."
SSH_OK="false"
for attempt in $(seq 1 24); do
  if gcloud compute ssh "${VM_NAME}" --zone="${ZONE}" --project="${PROJECT_ID}" --quiet --command="echo ssh-ready" >/dev/null 2>&1; then
    SSH_OK="true"
    break
  fi
  sleep 5
done
if [[ "${SSH_OK}" != "true" ]]; then
  echo "ERROR: Timed out waiting for SSH on '${VM_NAME}'." >&2
  exit 1
fi

if [[ -n "${JAR_LOCAL}" ]]; then
  echo "      Uploading ${JAR_LOCAL} to VM..."
  gcloud compute scp "${JAR_LOCAL}" "${VM_NAME}:/tmp/hydrogen-app.jar" \
    --zone="${ZONE}" --project="${PROJECT_ID}" --quiet
fi

# ---- 7. Write Remote Bootstrap Script & Env File -------------------------------------------------
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "${TMP_DIR}"' EXIT

cat > "${TMP_DIR}/deploy-vars.env" <<EOF
APP_HOST='${APP_HOST}'
ADMIN_EMAIL='${ADMIN_EMAIL}'
ADMIN_NAME='${ADMIN_NAME//\'/\'\'}'
SEED_DEMO='${SEED_DEMO}'
JAR_URL='${JAR_URL}'
JAR_SHA256='${JAR_SHA256}'
SMTP_HOST='${SMTP_HOST}'
SMTP_PORT='${SMTP_PORT}'
SMTP_TLS='${SMTP_TLS}'
SMTP_USER='${SMTP_USER}'
SMTP_PASS='${SMTP_PASS//\'/\'\"\'\"\'}'
SMTP_FROM='${SMTP_FROM}'
EOF

cat > "${TMP_DIR}/vm-bootstrap.sh" <<'REMOTE_EOF'
#!/usr/bin/env bash
set -euo pipefail

export DEBIAN_FRONTEND=noninteractive
source /tmp/hydrogen-deploy-vars.env
rm -f /tmp/hydrogen-deploy-vars.env

echo "=== [VM 1/8] Adding 2 GB swapfile (safety headroom on 4 GB VM) ==="
if [[ ! -f /swapfile ]]; then
  fallocate -l 2G /swapfile
  chmod 600 /swapfile
  mkswap /swapfile >/dev/null
  swapon /swapfile
  grep -q '/swapfile' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
  sysctl -w vm.swappiness=10 >/dev/null
fi

echo "=== [VM 2/8] Installing base packages, Temurin JDK 25, SQL Server 2022 Express & Caddy ==="
apt-get update -qq
apt-get install -y -qq curl gnupg ca-certificates apt-transport-https lsb-release python3 openssl unixodbc >/dev/null

# Eclipse Temurin 25 JRE
if ! java -version 2>&1 | grep -q 'version "25'; then
  install -d -m 0755 /etc/apt/keyrings
  curl -fsSL https://packages.adoptium.net/artifactory/api/gpg/key/public | gpg --dearmor --yes -o /etc/apt/keyrings/adoptium.gpg
  echo "deb [signed-by=/etc/apt/keyrings/adoptium.gpg] https://packages.adoptium.net/artifactory/deb $(lsb_release -cs) main" \
    > /etc/apt/sources.list.d/adoptium.list
  apt-get update -qq
  apt-get install -y -qq temurin-25-jre >/dev/null
fi

# Microsoft SQL Server 2022 Express + sqlcmd (mssql-tools18)
if ! command -v /opt/mssql/bin/sqlservr >/dev/null 2>&1; then
  curl -fsSL https://packages.microsoft.com/keys/microsoft.asc | gpg --dearmor --yes -o /usr/share/keyrings/microsoft-prod.gpg
  echo "deb [arch=amd64 signed-by=/usr/share/keyrings/microsoft-prod.gpg] https://packages.microsoft.com/ubuntu/22.04/mssql-server-2022 jammy main" \
    > /etc/apt/sources.list.d/mssql-server-2022.list
  echo "deb [arch=amd64 signed-by=/usr/share/keyrings/microsoft-prod.gpg] https://packages.microsoft.com/ubuntu/22.04/prod jammy main" \
    > /etc/apt/sources.list.d/msprod.list
  apt-get update -qq
  apt-get install -y -qq mssql-server >/dev/null
  ACCEPT_EULA=Y apt-get install -y -qq mssql-tools18 msodbcsql18 >/dev/null
fi

# Caddy (automatic Let's Encrypt HTTPS)
if ! command -v caddy >/dev/null 2>&1; then
  curl -fsSL https://dl.cloudsmith.io/public/caddy/stable/gpg.key | gpg --dearmor --yes -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
  curl -fsSL https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt > /etc/apt/sources.list.d/caddy-stable.list
  apt-get update -qq
  apt-get install -y -qq caddy >/dev/null
fi

echo "=== [VM 3/8] Creating Hydrogen system user & secrets ==="
id -u hydrogen >/dev/null 2>&1 || useradd --system --home-dir /var/lib/hydrogen --shell /usr/sbin/nologin hydrogen
install -d -m 0755 /opt/hydrogen
install -d -m 0750 -o root -g hydrogen /etc/hydrogen
install -d -m 0750 -o hydrogen -g hydrogen /var/lib/hydrogen

if [[ -f /etc/hydrogen/sql-sa.pw ]]; then
  SQL_SA_PW="$(cat /etc/hydrogen/sql-sa.pw)"
else
  # Guaranteed SQL Server complexity (upper + lower + digit + symbol, no YAML/shell metacharacters)
  SQL_SA_PW="H2g!$(openssl rand -hex 12)9Z"
  printf '%s' "${SQL_SA_PW}" > /etc/hydrogen/sql-sa.pw
  chmod 600 /etc/hydrogen/sql-sa.pw
fi

echo "=== [VM 4/8] Configuring SQL Server 2022 Express (2048 MB RAM cap) ==="
# Prevent mssql-server's default 30-minute TimeoutStopSec from ever hanging a restart
install -d -m 0755 /etc/systemd/system/mssql-server.service.d
cat > /etc/systemd/system/mssql-server.service.d/timeout.conf <<'DROPINEOF'
[Service]
TimeoutStopSec=45s
DROPINEOF
systemctl daemon-reload

# Unstick any prior deactivating mssql-server unit (happens if SIGTERM arrives during cold boot)
if [[ "$(systemctl is-active mssql-server 2>/dev/null || true)" == "deactivating" ]]; then
  echo "      Clearing stuck deactivating mssql-server state..."
  systemctl kill -s SIGKILL mssql-server 2>/dev/null || true
  sleep 2
  systemctl reset-failed mssql-server 2>/dev/null || true
fi

if [[ ! -f /var/opt/mssql/mssql.conf ]]; then
  MSSQL_PID=Express ACCEPT_EULA=Y MSSQL_SA_PASSWORD="${SQL_SA_PW}" /opt/mssql/bin/mssql-conf -n setup </dev/null
fi

CURRENT_MEM="$(grep -E '^\s*memorylimitmb\s*=' /var/opt/mssql/mssql.conf 2>/dev/null | awk -F= '{gsub(/[[:space:]]/,"",$2); print $2}' || true)"
NEED_RESTART="false"
if [[ "${CURRENT_MEM}" != "2048" ]]; then
  /opt/mssql/bin/mssql-conf set memory.memorylimitmb 2048 </dev/null
  NEED_RESTART="true"
fi

systemctl enable mssql-server >/dev/null 2>&1 || true
if [[ "$(systemctl is-active mssql-server 2>/dev/null || true)" != "active" ]]; then
  systemctl start mssql-server
elif [[ "${NEED_RESTART}" == "true" ]]; then
  # Wait briefly for sqlservr to finish booting before sending SIGTERM
  sleep 10
  systemctl restart mssql-server
fi

SQLCMD="/opt/mssql-tools18/bin/sqlcmd"
SQL_READY="false"
for i in $(seq 1 30); do
  if "${SQLCMD}" -S 127.0.0.1,1433 -U sa -P "${SQL_SA_PW}" -C -Q "SELECT 1" >/dev/null 2>&1; then
    SQL_READY="true"
    break
  fi
  sleep 2
done
if [[ "${SQL_READY}" != "true" ]]; then
  echo "ERROR: SQL Server failed to become ready on 127.0.0.1:1433" >&2
  journalctl -u mssql-server -n 40 --no-pager >&2
  exit 1
fi

echo "=== [VM 5/8] Staging Hydrogen SIS JAR ==="
SKIP_JAR="false"
if [[ -f /opt/hydrogen/hydrogen-app.jar && -n "${JAR_SHA256}" ]]; then
  EXISTING_SHA="$(sha256sum /opt/hydrogen/hydrogen-app.jar | awk '{print $1}')"
  if [[ "${EXISTING_SHA,,}" == "${JAR_SHA256,,}" ]]; then
    echo "      Existing /opt/hydrogen/hydrogen-app.jar already matches SHA-256 — reusing."
    SKIP_JAR="true"
  fi
fi
if [[ "${SKIP_JAR}" != "true" ]]; then
  if [[ -n "${JAR_URL}" ]]; then
    echo "      Downloading hydrogen-app.jar..."
    curl -fSL --retry 3 -o /tmp/hydrogen-app.jar "${JAR_URL}"
  fi
  if [[ ! -f /tmp/hydrogen-app.jar ]]; then
    echo "ERROR: /tmp/hydrogen-app.jar is missing." >&2
    exit 1
  fi
  if [[ -n "${JAR_SHA256}" ]]; then
    ACTUAL_SHA="$(sha256sum /tmp/hydrogen-app.jar | awk '{print $1}')"
    if [[ "${ACTUAL_SHA,,}" != "${JAR_SHA256,,}" ]]; then
      echo "ERROR: JAR SHA-256 mismatch! Expected ${JAR_SHA256}, got ${ACTUAL_SHA}" >&2
      exit 1
    fi
    echo "      SHA-256 verified: ${ACTUAL_SHA}"
  fi
  mv -f /tmp/hydrogen-app.jar /opt/hydrogen/hydrogen-app.jar
  chown root:hydrogen /opt/hydrogen/hydrogen-app.jar
  chmod 640 /opt/hydrogen/hydrogen-app.jar
fi

# Stop existing production service before seeding/reconfiguring
systemctl stop hydrogen-sis 2>/dev/null || true

echo "=== [VM 6/8] Running one-shot Flyway migrations & rich showcase seed (V001-V042) ==="
ALREADY_SEEDED="$("${SQLCMD}" -I -S 127.0.0.1,1433 -U sa -P "${SQL_SA_PW}" -C -h -1 -W -Q "
SET NOCOUNT ON;
IF DB_ID(N'district_a') IS NOT NULL AND OBJECT_ID(N'district_a.dbo.students') IS NOT NULL
  SELECT CASE WHEN (SELECT COUNT(*) FROM district_a.dbo.students) >= 50 THEN 1 ELSE 0 END;
ELSE
  SELECT 0;
" 2>/dev/null | tr -d '[:space:]' || echo 0)"

if [[ "${ALREADY_SEEDED}" == "1" ]]; then
  echo "      District A already migrated & seeded — skipping one-shot seed."
else
  SEED_LOG="/tmp/hydrogen-seed.log"
  HYDROGEN_SQL_URL="jdbc:sqlserver://127.0.0.1:1433;encrypt=true;trustServerCertificate=true" \
  HYDROGEN_SQL_USER="sa" \
  HYDROGEN_SQL_PASSWORD="${SQL_SA_PW}" \
  java -Xmx1024m -jar /opt/hydrogen/hydrogen-app.jar \
    --spring.profiles.active=conformance \
    --hydrogen.conformance.seed-count=0 \
    --hydrogen.conformance.rich-showcase="${SEED_DEMO}" \
    --server.address=127.0.0.1 \
    --server.port=18080 \
    --hydrogen.worker.scheduler.polling-interval-ms=3600000 \
    >"${SEED_LOG}" 2>&1 &
  SEED_PID=$!

  SEED_OK="false"
  for i in $(seq 1 180); do
    if ! kill -0 "${SEED_PID}" 2>/dev/null; then
      echo "ERROR: One-shot seed process exited unexpectedly:" >&2
      tail -n 60 "${SEED_LOG}" >&2
      exit 1
    fi
    if curl -fsS "http://127.0.0.1:18080/healthz" >/dev/null 2>&1; then
      SEED_OK="true"
      break
    fi
    sleep 2
  done
  kill "${SEED_PID}" 2>/dev/null || true
  wait "${SEED_PID}" 2>/dev/null || true

  if [[ "${SEED_OK}" != "true" ]]; then
    echo "ERROR: Timed out waiting for one-shot seed to finish." >&2
    tail -n 60 "${SEED_LOG}" >&2
    exit 1
  fi
  echo "      Migrations & District A showcase data ready."
fi

# Register VM HTTPS hostname in hydrogen_control & user's real admin email in district_a
"${SQLCMD}" -I -S 127.0.0.1,1433 -U sa -P "${SQL_SA_PW}" -C -d hydrogen_control -b -Q "
SET QUOTED_IDENTIFIER ON;
IF NOT EXISTS (SELECT 1 FROM dbo.district_hostnames WHERE hostname = N'${APP_HOST}')
BEGIN
  INSERT INTO dbo.district_hostnames (hostname, district_id)
  SELECT N'${APP_HOST}', id FROM dbo.districts WHERE slug = N'district-a';
END
"

"${SQLCMD}" -I -S 127.0.0.1,1433 -U sa -P "${SQL_SA_PW}" -C -d district_a -b -Q "
SET QUOTED_IDENTIFIER ON;
DECLARE @uid BIGINT;
SELECT @uid = id FROM dbo.users WHERE email = N'${ADMIN_EMAIL}';
IF @uid IS NULL
BEGIN
  INSERT INTO dbo.users (email, display_name, status) VALUES (N'${ADMIN_EMAIL}', N'${ADMIN_NAME}', N'active');
  SET @uid = SCOPE_IDENTITY();
END
DECLARE @rid BIGINT = (SELECT id FROM dbo.roles WHERE role_key = N'district_admin');
IF @rid IS NOT NULL AND NOT EXISTS (
  SELECT 1 FROM dbo.user_role_assignments WHERE user_id = @uid AND role_id = @rid AND school_id IS NULL AND active = 1
)
BEGIN
  INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (@uid, @rid, NULL, 1);
END
IF NOT EXISTS (SELECT 1 FROM dbo.auth_identities WHERE user_id = @uid AND provider = N'email_otp')
BEGIN
  INSERT INTO dbo.auth_identities (user_id, provider, email) VALUES (@uid, N'email_otp', N'${ADMIN_EMAIL}');
END
-- Also ensure all seeded demo accounts have email_otp identities so any demo persona can sign in via real OTP
INSERT INTO dbo.auth_identities (user_id, provider, email)
SELECT u.id, N'email_otp', u.email
FROM dbo.users u
WHERE u.status = N'active'
  AND NOT EXISTS (SELECT 1 FROM dbo.auth_identities ai WHERE ai.user_id = u.id AND ai.provider = N'email_otp');
"

echo "=== [VM 7/8] Writing production /etc/hydrogen/application.yml (real sign-in, no conformance bypass) ==="
# Generate fresh random 32-byte base64 keys for production compartments, and matching demo KEKs
# for the 3 pre-seeded showcase Tier-3 compartments so seeded demo records decrypt cleanly.
AUTH_SECRET_KEY="$(openssl rand -base64 32)"
SPED_CLINICAL_KEK="$(openssl rand -base64 32)"
HEALTH_KEK="$(openssl rand -base64 32)"
COUNSELING_KEK="$(openssl rand -base64 32)"
TRANSPORT_KEK="$(openssl rand -base64 32)"
COMMS_KEK="$(openssl rand -base64 32)"

# Exact SHA-256 of the showcase seeder's demo compartment labels (so pre-seeded Tier-3 demo rows open cleanly)
STABILITY_KEK="$(printf '%s' 'hydrogen-conformance-only-sped-stability-liaison-kek:v1' | openssl dgst -sha256 -binary | openssl base64 -A)"
CAFETERIA_KEK="$(printf '%s' 'hydrogen-conformance-only-cafeteria-eligibility-kek:v1' | openssl dgst -sha256 -binary | openssl base64 -A)"
FEES_KEK="$(printf '%s' 'hydrogen-conformance-only-fees-waiver-kek:v1' | openssl dgst -sha256 -binary | openssl base64 -A)"

# Optional loopback-only SMTP OTP catcher when no external SMTP relay is configured yet
if [[ -z "${SMTP_HOST}" ]]; then
  cat > /opt/hydrogen/otp_sink.py <<'PYEOF'
#!/usr/bin/env python3
import datetime, re, socket, threading

LOG_PATH = "/var/log/hydrogen-otp.log"

def handle(conn):
    try:
        conn.sendall(b"220 localhost Hydrogen Loopback OTP Catcher\r\n")
        buf = b""
        in_data = False
        rcpt = ""
        data_lines = []
        while True:
            chunk = conn.recv(4096)
            if not chunk:
                break
            buf += chunk
            while b"\n" in buf:
                line, buf = buf.split(b"\n", 1)
                text = line.rstrip(b"\r").decode("utf-8", errors="replace")
                if in_data:
                    if text == ".":
                        in_data = False
                        body = "\n".join(data_lines)
                        m = re.search(r"\b(\d{6})\b", body)
                        code = m.group(1) if m else "(no 6-digit code found)"
                        ts = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%d %H:%M:%S UTC")
                        with open(LOG_PATH, "a", encoding="utf-8") as f:
                            f.write(f"[{ts}] TO={rcpt}  CODE={code}\n")
                        data_lines.clear()
                        conn.sendall(b"250 OK\r\n")
                    else:
                        data_lines.append(text)
                    continue
                upper = text.upper()
                if upper.startswith("EHLO") or upper.startswith("HELO"):
                    conn.sendall(b"250-localhost\r\n250 SIZE 10485760\r\n")
                elif upper.startswith("MAIL FROM"):
                    conn.sendall(b"250 OK\r\n")
                elif upper.startswith("RCPT TO"):
                    rcpt = text.split(":", 1)[-1].strip().strip("<>")
                    conn.sendall(b"250 OK\r\n")
                elif upper == "DATA":
                    in_data = True
                    data_lines = []
                    conn.sendall(b"354 End data with <CR><LF>.<CR><LF>\r\n")
                elif upper == "RSET":
                    data_lines = []
                    conn.sendall(b"250 OK\r\n")
                elif upper == "QUIT":
                    conn.sendall(b"221 Bye\r\n")
                    return
                else:
                    conn.sendall(b"250 OK\r\n")
    finally:
        conn.close()

def main():
    open(LOG_PATH, "a", encoding="utf-8").close()
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 1025))
    srv.listen(32)
    while True:
        conn, _ = srv.accept()
        threading.Thread(target=handle, args=(conn,), daemon=True).start()

if __name__ == "__main__":
    main()
PYEOF
  chmod 750 /opt/hydrogen/otp_sink.py
  touch /var/log/hydrogen-otp.log
  chmod 600 /var/log/hydrogen-otp.log

  cat > /etc/systemd/system/hydrogen-otp-sink.service <<'UNITEOF'
[Unit]
Description=Hydrogen Loopback-Only Email OTP Viewer Sink (127.0.0.1:1025)
After=network.target

[Service]
Type=simple
ExecStart=/usr/bin/python3 /opt/hydrogen/otp_sink.py
Restart=always
RestartSec=2

[Install]
WantedBy=multi-user.target
UNITEOF

  cat > /usr/local/bin/hydrogen-otp <<'HELPEREOF'
#!/usr/bin/env bash
echo "Recent Hydrogen SIS Email Sign-In Codes (/var/log/hydrogen-otp.log):"
tail -n 20 /var/log/hydrogen-otp.log
HELPEREOF
  chmod 755 /usr/local/bin/hydrogen-otp

  systemctl daemon-reload
  systemctl enable --now hydrogen-otp-sink.service

  SMTP_YAML="    smtp:
      enabled: true
      host: 127.0.0.1
      port: 1025
      tls-mode: starttls
      allow-loopback-plaintext: true
      from-address: noreply@${APP_HOST}
      from-name: Hydrogen SIS Pilot"
else
  systemctl disable --now hydrogen-otp-sink.service 2>/dev/null || true
  SMTP_YAML="    smtp:
      enabled: true
      host: \"${SMTP_HOST}\"
      port: ${SMTP_PORT}
      tls-mode: \"${SMTP_TLS}\"
      username: \"${SMTP_USER}\"
      password: \"${SMTP_PASS}\"
      from-address: \"${SMTP_FROM}\"
      from-name: Hydrogen SIS Pilot"
fi

cat > /etc/hydrogen/application.yml <<YMLEOF
server:
  address: 127.0.0.1
  port: 8080

hydrogen:
  roles: all
  proxy:
    trusted-cidrs: 127.0.0.1/32,::1/128
  db:
    max-total-connections: 20
    per-district-max-pool-size: 8
  worker:
    scheduler:
      polling-interval-ms: 60000
  tenancy:
    mode: multi
    multi:
      control:
        jdbc-url: jdbc:sqlserver://127.0.0.1:1433;databaseName=hydrogen_control;encrypt=true;trustServerCertificate=true
        username: sa
        password: "${SQL_SA_PW}"
      ops:
        jdbc-url: jdbc:sqlserver://127.0.0.1:1433;databaseName=hydrogen_ops;encrypt=true;trustServerCertificate=true
        username: sa
        password: "${SQL_SA_PW}"
      registry-cache-ttl: 30s
  auth:
    secret-key: "${AUTH_SECRET_KEY}"
    session:
      secure-cookie: true
    webauthn:
      allow-http-localhost: false
  sped:
    clinical-notes:
      kek: "${SPED_CLINICAL_KEK}"
    stability-liaison:
      kek: "${STABILITY_KEK}"
  health:
    clinical-notes:
      kek: "${HEALTH_KEK}"
  cafeteria:
    eligibility:
      kek: "${CAFETERIA_KEK}"
  counseling:
    confidential-notes:
      kek: "${COUNSELING_KEK}"
  fees:
    waiver:
      kek: "${FEES_KEK}"
  transportation:
    confidential:
      kek: "${TRANSPORT_KEK}"
  comms:
    provider-secrets:
      kek: "${COMMS_KEK}"
${SMTP_YAML}
YMLEOF

chown root:hydrogen /etc/hydrogen/application.yml
chmod 640 /etc/hydrogen/application.yml

echo "=== [VM 8/8] Enabling hydrogen-sis & Caddy HTTPS (${APP_HOST}) ==="
cat > /etc/systemd/system/hydrogen-sis.service <<'UNITEOF'
[Unit]
Description=Hydrogen SIS (Production Pilot)
After=network.target mssql-server.service
Requires=mssql-server.service

[Service]
Type=simple
User=hydrogen
Group=hydrogen
WorkingDirectory=/var/lib/hydrogen
ExecStart=/usr/bin/java -Xmx1024m -XX:+ExitOnOutOfMemoryError -Dfile.encoding=UTF-8 -jar /opt/hydrogen/hydrogen-app.jar --spring.config.additional-location=optional:file:/etc/hydrogen/
Restart=always
RestartSec=5
LimitNOFILE=65536

[Install]
WantedBy=multi-user.target
UNITEOF

cat > /etc/caddy/Caddyfile <<CADDYEOF
${APP_HOST} {
    encode gzip zstd
    reverse_proxy 127.0.0.1:8080 {
        header_up X-Forwarded-Host {host}
        header_up X-Forwarded-Proto {scheme}
    }
}
CADDYEOF

systemctl daemon-reload
systemctl enable --now hydrogen-sis.service
systemctl enable --now caddy.service
systemctl reload caddy.service || systemctl restart caddy.service

APP_READY="false"
for i in $(seq 1 60); do
  if curl -fsS "http://127.0.0.1:8080/healthz" >/dev/null 2>&1; then
    APP_READY="true"
    break
  fi
  sleep 2
done
if [[ "${APP_READY}" != "true" ]]; then
  echo "ERROR: hydrogen-sis failed to answer /healthz:" >&2
  journalctl -u hydrogen-sis -n 60 --no-pager >&2
  exit 1
fi

echo "      hydrogen-sis is UP on 127.0.0.1:8080 and proxied via Caddy HTTPS!"
REMOTE_EOF

echo "[4/5] Copying bootstrap files and configuring VM (takes ~4-5 minutes on first run)..."
gcloud compute scp "${TMP_DIR}/deploy-vars.env" "${VM_NAME}:/tmp/hydrogen-deploy-vars.env" \
  --zone="${ZONE}" --project="${PROJECT_ID}" --quiet
gcloud compute scp "${TMP_DIR}/vm-bootstrap.sh" "${VM_NAME}:/tmp/hydrogen-vm-bootstrap.sh" \
  --zone="${ZONE}" --project="${PROJECT_ID}" --quiet

gcloud compute ssh "${VM_NAME}" --zone="${ZONE}" --project="${PROJECT_ID}" --quiet \
  --command="chmod +x /tmp/hydrogen-vm-bootstrap.sh && sudo /tmp/hydrogen-vm-bootstrap.sh && rm -f /tmp/hydrogen-vm-bootstrap.sh"

echo "[5/5] Verifying live HTTPS endpoint (waiting for Let's Encrypt certificate)..."
HTTPS_OK="false"
for attempt in $(seq 1 18); do
  CODE="$(curl -s -o /dev/null -w '%{http_code}' "https://${APP_HOST}/sign-in" 2>/dev/null || echo '000')"
  if [[ "${CODE}" == "200" ]]; then
    HTTPS_OK="true"
    break
  fi
  sleep 5
done

echo ""
echo "================================================================================"
echo "  Hydrogen SIS is LIVE on Google Cloud!"
echo "================================================================================"
echo "  URL          : https://${APP_HOST}/sign-in"
echo "  HTTPS check  : $(if [[ "${HTTPS_OK}" == "true" ]]; then echo "200 OK (Let's Encrypt TLS active)"; else echo "Certificate still provisioning — retry in 30s"; fi)"
echo "  VM / Zone    : ${VM_NAME} (${ZONE}, ${MACHINE_TYPE}, IP ${EXTERNAL_IP})"
echo "  Admin Email  : ${ADMIN_EMAIL} (role: district_admin)"
echo ""
if [[ -z "${SMTP_HOST}" ]]; then
  echo "  How to sign in right now (Real Email OTP + Passkeys):"
  echo "    1. Open https://${APP_HOST}/sign-in"
  echo "    2. Enter ${ADMIN_EMAIL} (or any seeded persona like teacher.a@a.test, parent.a@a.test, liaison@a.test)"
  echo "    3. Grab your 6-digit email sign-in code in Cloud Shell:"
  echo "         gcloud compute ssh ${VM_NAME} --zone=${ZONE} --command='sudo hydrogen-otp'"
  echo "    4. Once signed in, register a real Passkey at https://${APP_HOST}/account/security"
  echo "       and/or connect real Gmail/Brevo/Resend SMTP at https://${APP_HOST}/district/communications"
else
  echo "  Real SMTP is configured (${SMTP_HOST}:${SMTP_PORT})."
  echo "  Open https://${APP_HOST}/sign-in and enter ${ADMIN_EMAIL} to receive your 6-digit code by email!"
  echo "  Once signed in, register a Passkey at https://${APP_HOST}/account/security."
fi
echo ""
echo "  Cost-saving tip (pause when not demoing -> drops from ~\$26/mo to ~\$1.20/mo):"
echo "    Stop : gcloud compute instances stop ${VM_NAME} --zone=${ZONE}"
echo "    Start: gcloud compute instances start ${VM_NAME} --zone=${ZONE}"
echo "  Full teardown:"
echo "    gcloud compute instances delete ${VM_NAME} --zone=${ZONE} --quiet"
echo "================================================================================"
