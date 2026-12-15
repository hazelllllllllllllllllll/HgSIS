# Hydrogen SIS — Google Cloud Single-VM Deployment

Cheapest reasonable Google Cloud setup for running a real-sign-in Hydrogen SIS demo or non-PII pilot on GCP credits.

## Architecture & Estimated Cost
- **Compute:** 1× `e2-medium` VM (2 vCPU, 4 GB RAM, Ubuntu 22.04 LTS, 30 GB `pd-standard` + 2 GB swap) — **~$26/month** in GCP credits (~$1.20/month when stopped).
- **Database:** Microsoft SQL Server 2022 Express on Linux (free license, capped at `2048 MB` RAM).
- **Application:** Hydrogen SIS (`hydrogen-app.jar` on Eclipse Temurin JDK 25, `systemd` service, `-Xmx1024m`) running in **production `multi` tenancy mode** (zero `conformance` profile / zero dev-sign-in bypass).
- **TLS & Routing:** Caddy reverse proxy with automatic Let's Encrypt HTTPS on `<EXTERNAL_IP>.sslip.io` (or your custom domain), enabling real `Secure` session cookies and **real WebAuthn / FIDO2 Passkeys**.
- **Demo Data:** One-shot first-boot seed populates District A (`V001`–`V042`, 150 students, 190+ tables, live daily ops), registers your HTTPS hostname, and creates your real `district_admin` email identity.

## Running from Google Cloud Shell

Open [https://shell.cloud.google.com](https://shell.cloud.google.com) and run:

```bash
# Option A: Download JAR directly onto the VM (zero manual upload)
bash deploy-gcp-vm.sh --jar-url "https://<your-artifact-url>/hydrogen-app.jar" --jar-sha256 "<sha256>"

# Option B: Upload hydrogen-app-0.1.0-SNAPSHOT.jar to Cloud Shell first, then run
bash deploy-gcp-vm.sh --jar ./hydrogen-app-0.1.0-SNAPSHOT.jar
```

## Useful Operations Commands

```bash
# View recent Email OTP sign-in codes (when using the built-in loopback OTP catcher)
gcloud compute ssh hydrogen-sis-demo --zone=us-central1-a --command='sudo hydrogen-otp'

# Tail Hydrogen SIS application logs
gcloud compute ssh hydrogen-sis-demo --zone=us-central1-a --command='sudo journalctl -u hydrogen-sis -f'

# Pause VM when not demoing (~$1.20/mo disk only)
gcloud compute instances stop hydrogen-sis-demo --zone=us-central1-a

# Resume VM (note: ephemeral IP may change unless you reserve a static IP or use a custom domain)
gcloud compute instances start hydrogen-sis-demo --zone=us-central1-a

# Delete VM completely
gcloud compute instances delete hydrogen-sis-demo --zone=us-central1-a --quiet
```
