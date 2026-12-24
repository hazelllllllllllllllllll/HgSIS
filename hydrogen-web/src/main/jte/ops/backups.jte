@import java.util.Locale
@import org.hydrogen.domain.ops.BackupDrModels
@import org.hydrogen.domain.ops.BackupDrModels.BackupDrDashboard
@import org.hydrogen.domain.ops.BackupDrModels.BackupPolicyView
@import org.hydrogen.domain.ops.BackupDrModels.BackupRunRow
@import org.hydrogen.domain.ops.BackupDrModels.DatabaseHealthSnapshot
@import org.hydrogen.web.ops.BackupDrController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param BackupDrDashboard dashboard
@param String notice = null
@param String error = null
!{
    BackupPolicyView policy = dashboard.policy();
    DatabaseHealthSnapshot dbHealth = dashboard.dbHealth();
    String overallTileClass = BackupDrController.healthTileClass(dashboard.overallHealthStatus());
    String overallHealthKey = dashboard.overallHealthStatus() == null
            ? ""
            : dashboard.overallHealthStatus().trim().toLowerCase(Locale.ROOT);
    String overallHealthWord = switch (overallHealthKey) {
        case BackupDrModels.HEALTH_HEALTHY -> "Healthy";
        case BackupDrModels.HEALTH_ATTENTION -> "Attention";
        case BackupDrModels.HEALTH_OVERDUE -> "Overdue";
        case BackupDrModels.HEALTH_CRITICAL -> "Critical";
        default -> "Status";
    };
    String lastBackupTileClass = policy.lastBackupAt() == null
            ? "ops-fig--danger"
            : (BackupDrModels.STATUS_FAILED.equalsIgnoreCase(policy.lastBackupStatus()) ? "ops-fig--danger" : "ops-fig--ok");
    String lastRehearsalTileClass = policy.lastRehearsalAt() == null
            ? "ops-fig--warn"
            : (BackupDrModels.REHEARSAL_STATUS_FAILED.equalsIgnoreCase(policy.lastRehearsalStatus())
                    ? "ops-fig--danger"
                    : (BackupDrModels.REHEARSAL_STATUS_SIMULATED.equalsIgnoreCase(policy.lastRehearsalStatus())
                            ? "ops-fig--warn"
                            : "ops-fig--ok"));
    String backupAgeLabel = dashboard.daysSinceBackup() == null
            ? "No real backup recorded"
            : (dashboard.daysSinceBackup().longValue() == 0L ? "Today" : dashboard.daysSinceBackup() + " day(s) ago");
    String rehearsalAgeLabel = dashboard.daysSinceRehearsal() == null
            ? "Cadence: every " + policy.rehearsalCadenceDays() + " days"
            : (dashboard.daysSinceRehearsal().longValue() == 0L
                    ? "Today · cadence " + policy.rehearsalCadenceDays() + "d"
                    : dashboard.daysSinceRehearsal() + " day(s) ago · cadence " + policy.rehearsalCadenceDays() + "d");
    boolean certConfigured = policy.encryptionCertificate() != null && !policy.encryptionCertificate().isBlank();
    boolean offsiteConfigured = policy.offsiteTargetUri() != null && !policy.offsiteTargetUri().isBlank();
    String encryptionChipClass = certConfigured
            ? "b3c-chip--ok"
            : (policy.requireEncryption() ? "b3c-chip--alert" : "b3c-chip--warn");
    String encryptionChipLabel = certConfigured
            ? "AES-256 (" + policy.encryptionCertificate() + ")"
            : (policy.requireEncryption() ? "Cert Required (Fail-Closed)" : "Encryption Optional");
    String offsiteChipClass = (offsiteConfigured && policy.offsiteImmutableLock())
            ? "b3c-chip--ok"
            : (offsiteConfigured ? "b3c-chip--info" : "b3c-chip--warn");
    String offsiteChipLabel = (offsiteConfigured && policy.offsiteImmutableLock())
            ? "Immutable Lock Enabled"
            : (offsiteConfigured ? "Offsite Configured (No Lock)" : "Local Disk Only");
}
@template.layout.district_admin_shell(
    pageTitle = "Backups & DR Operations",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Backups & DR Ops",
    activeSection = "backups",
    heading = "Backups & DR Operations",
    extraCss = extraCss,
    stepper = @`<span class="b3c-list-meta">Database <b class="b3c-num">${dbHealth.databaseName()}</b> · Schema <b class="b3c-num">V${dbHealth.latestMigrationVersion()}</b></span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/district/operations/backups/script.ps1" data-no-boost>@template.layout.icon(name = "download")Download PowerShell Script (.ps1)</a>
    `,
    main = @`
        <div class="ops-page">
            @if (notice != null && !notice.isBlank())
                <div class="ops-banner ops-banner--ok" role="status" data-toast>
                    <div class="ops-banner__body">
                        @template.layout.icon(name = "check_circle")
                        <div>
                            <p class="ops-banner__title">${notice}</p>
                        </div>
                    </div>
                </div>
            @endif

            @if (error != null && !error.isBlank())
                <div class="ops-banner ops-banner--danger" role="alert">
                    <div class="ops-banner__body">
                        @template.layout.icon(name = "error")
                        <div>
                            <p class="ops-banner__title">${error}</p>
                        </div>
                    </div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Backup and disaster recovery status summary">
                <div class="${overallTileClass}">
                    <dt>Overall DR Health</dt>
                    <dd>${overallHealthWord} <small>${dashboard.overallHealthLabel()}</small></dd>
                </div>
                <div class="ops-fig--indigo">
                    <dt>Database Size &amp; Edition</dt>
                    <dd class="b3c-num">${BackupDrController.formatSizeMb(dbHealth.totalSizeMb())} <small>${dbHealth.edition()}</small></dd>
                </div>
                <div class="${lastBackupTileClass}">
                    <dt>Last Backup</dt>
                    <dd class="b3c-num">${policy.lastBackupAt() != null ? BackupDrController.runStatusLabel(policy.lastBackupStatus()) : "None"} <small>${backupAgeLabel}</small></dd>
                </div>
                <div class="${lastRehearsalTileClass}">
                    <dt>Last DR Rehearsal</dt>
                    <dd class="b3c-num">${policy.lastRehearsalAt() != null ? BackupDrController.runStatusLabel(policy.lastRehearsalStatus()) : "Pending"} <small>${rehearsalAgeLabel}</small></dd>
                </div>
            </dl>

            <section class="ops-actions-bar" aria-labelledby="ops-immediate-title">
                <div class="ops-actions-bar__copy">
                    <h2 class="ops-actions-bar__title" id="ops-immediate-title">Immediate Operations</h2>
                    <p class="ops-actions-bar__hint">Run non-destructive integrity verification, live DR restore rehearsals, AES-256 encrypted full backups, or PITR transaction log backups.</p>
                </div>
                <div class="ops-actions-bar__buttons">
                    <form method="post" action="/district/operations/backups/run" class="ops-inline-form">
                        @template.layout.csrf()
                        <input type="hidden" name="runKind" value="${BackupDrModels.RUN_KIND_VERIFY_ONLY}">
                        <input type="hidden" name="dryRun" value="true">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "verified")Verify DB Integrity</button>
                    </form>
                    <form method="post" action="/district/operations/backups/run" class="ops-inline-form ops-inline-form--guarded">
                        @template.layout.csrf()
                        <input type="hidden" name="runKind" value="${BackupDrModels.RUN_KIND_DR_REHEARSAL}">
                        <input type="hidden" name="dryRun" value="false">
                        <label class="app-check">
                            <input class="app-check__input" type="checkbox" name="confirmDrRehearsal" value="true" required>
                            <span>Confirm live DR rehearsal</span>
                        </label>
                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "restore")Run DR Rehearsal</button>
                    </form>
                    <form method="post" action="/district/operations/backups/run" class="ops-inline-form ops-inline-form--guarded">
                        @template.layout.csrf()
                        <input type="hidden" name="runKind" value="${BackupDrModels.RUN_KIND_FULL_BACKUP}">
                        <input type="hidden" name="dryRun" value="false">
                        <label class="app-check">
                            <input class="app-check__input" type="checkbox" name="confirmFullBackup" value="true" required>
                            <span>Confirm live SQL backup</span>
                        </label>
                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "play_arrow")Run Full Backup</button>
                    </form>
                    <form method="post" action="/district/operations/backups/run" class="ops-inline-form ops-inline-form--guarded">
                        @template.layout.csrf()
                        <input type="hidden" name="runKind" value="${BackupDrModels.RUN_KIND_LOG_BACKUP}">
                        <input type="hidden" name="dryRun" value="false">
                        <label class="app-check">
                            <input class="app-check__input" type="checkbox" name="confirmLogBackup" value="true" required>
                            <span>Confirm PITR log backup</span>
                        </label>
                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "sync")Run Log Backup</button>
                    </form>
                </div>
            </section>

            <section class="b3c-box" aria-labelledby="ops-telemetry-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ops-telemetry-title">@template.layout.icon(name = "fact_check")SQL Server Telemetry &amp; Compliance Posture</h2>
                    <span class="b3c-box__meta">Live read-only server diagnostics</span>
                </div>
                <dl class="ops-health-grid">
                    <div class="ops-health-item">
                        <dt>Database</dt>
                        <dd class="b3c-num">${dbHealth.databaseName()}</dd>
                    </div>
                    <div class="ops-health-item">
                        <dt>Engine Version</dt>
                        <dd class="b3c-num">${dbHealth.productVersion()}</dd>
                    </div>
                    <div class="ops-health-item">
                        <dt>Recovery Model</dt>
                        <dd>${dbHealth.recoveryModel()}</dd>
                    </div>
                    <div class="ops-health-item">
                        <dt>Compression &amp; Schema</dt>
                        <dd>${dbHealth.compressionSupported() ? "Supported" : "Uncompressed only"} · <span class="b3c-num">V${dbHealth.latestMigrationVersion()}</span></dd>
                    </div>
                    <div class="ops-health-item">
                        <dt>AES-256 Encryption</dt>
                        <dd><span class="b3c-chip ${encryptionChipClass}">@template.layout.icon(name = "lock")${encryptionChipLabel}</span></dd>
                    </div>
                    <div class="ops-health-item">
                        <dt>Offsite 3-2-1 Target</dt>
                        <dd><span class="b3c-chip ${offsiteChipClass}">@template.layout.icon(name = offsiteConfigured ? "cloud" : "cloud_off")${offsiteChipLabel}</span></dd>
                    </div>
                    <div class="ops-health-item">
                        <dt>RPO Target</dt>
                        <dd class="b3c-num">${policy.rpoTargetMinutes()} min</dd>
                    </div>
                    <div class="ops-health-item">
                        <dt>RTO Target</dt>
                        <dd class="b3c-num">${policy.rtoTargetMinutes()} min</dd>
                    </div>
                </dl>
            </section>

            <section class="b3c-box" aria-labelledby="ops-policy-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ops-policy-title">@template.layout.icon(name = "settings")Backup Policy &amp; Schedule</h2>
                    <span class="b3c-box__meta">Last backup: ${BackupDrController.formatTimestamp(policy.lastBackupAt())} · Last rehearsal: ${BackupDrController.formatTimestamp(policy.lastRehearsalAt())}</span>
                </div>
                <form method="post" action="/district/operations/backups/policy" class="ops-form-grid">
                    @template.layout.csrf()

                    <div class="ops-field ops-form-grid__full">
                        <label class="ops-field__label" for="ops-backup-dir">Backup Directory Path</label>
                        <input class="ops-input app-code"
                               id="ops-backup-dir"
                               name="backupDirectory"
                               type="text"
                               value="${policy.backupDirectory()}"
                               maxlength="400"
                               required
                               autocomplete="off">
                        <p class="ops-field__hint">Absolute path accessible to the SQL Server service account (no path traversal or shell metacharacters).</p>
                    </div>

                    <div class="ops-field">
                        <label class="ops-field__label" for="ops-schedule-cron">Backup Schedule (Cron)</label>
                        <input class="ops-input app-code"
                               id="ops-schedule-cron"
                               name="scheduleCron"
                               type="text"
                               value="${policy.scheduleCron()}"
                               maxlength="64"
                               required
                               autocomplete="off">
                        <p class="ops-field__hint">Standard 5-field cron expression, e.g. 0 2 * * * for 2:00 AM daily.</p>
                    </div>

                    <div class="ops-field">
                        <label class="ops-field__label" for="ops-retention-days">Archive Retention (Days)</label>
                        <input class="ops-input b3c-num"
                               id="ops-retention-days"
                               name="retentionDays"
                               type="number"
                               min="7"
                               max="365"
                               value="${policy.retentionDays()}"
                               required>
                        <p class="ops-field__hint">Between 7 and 365 days before old .bak archives are pruned.</p>
                    </div>

                    <div class="ops-field">
                        <label class="ops-field__label" for="ops-rehearsal-days">DR Rehearsal Cadence (Days)</label>
                        <input class="ops-input b3c-num"
                               id="ops-rehearsal-days"
                               name="rehearsalCadenceDays"
                               type="number"
                               min="1"
                               max="180"
                               value="${policy.rehearsalCadenceDays()}"
                               required>
                        <p class="ops-field__hint">Maximum days allowed between verified DR rehearsals (1-180 days).</p>
                    </div>

                    <div class="ops-field">
                        <label class="ops-field__label" for="ops-enc-cert">Encryption Certificate Name</label>
                        <input class="ops-input app-code"
                               id="ops-enc-cert"
                               name="encryptionCertificate"
                               type="text"
                               value="${policy.encryptionCertificate() != null ? policy.encryptionCertificate() : ""}"
                               maxlength="128"
                               pattern="[A-Za-z0-9_]{1,128}"
                               placeholder="DistrictBackupCert"
                               autocomplete="off">
                        <p class="ops-field__hint">SQL Server certificate name in master used for AES-256 backup encryption (letters, digits, underscores only).</p>
                    </div>

                    <div class="ops-field ops-form-grid__full">
                        <label class="ops-field__label" for="ops-offsite-uri">Offsite Immutable Storage URI</label>
                        <input class="ops-input app-code"
                               id="ops-offsite-uri"
                               name="offsiteTargetUri"
                               type="text"
                               value="${policy.offsiteTargetUri() != null ? policy.offsiteTargetUri() : ""}"
                               maxlength="512"
                               placeholder="s3://district-backups/hydrogen-sis"
                               autocomplete="off">
                        <p class="ops-field__hint">Optional 3-2-1 offsite destination (s3://, https://, azblob://, or gs://) for encrypted archive and manifest replication.</p>
                    </div>

                    <div class="ops-field">
                        <label class="ops-field__label" for="ops-rpo-minutes">RPO Target (min)</label>
                        <input class="ops-input b3c-num"
                               id="ops-rpo-minutes"
                               name="rpoTargetMinutes"
                               type="number"
                               min="15"
                               max="10080"
                               value="${policy.rpoTargetMinutes()}"
                               required>
                        <p class="ops-field__hint">Maximum allowable recovery point age in minutes (15 to 10080; default 1440 = 24h).</p>
                    </div>

                    <div class="ops-field">
                        <label class="ops-field__label" for="ops-rto-minutes">RTO Target (min)</label>
                        <input class="ops-input b3c-num"
                               id="ops-rto-minutes"
                               name="rtoTargetMinutes"
                               type="number"
                               min="15"
                               max="4320"
                               value="${policy.rtoTargetMinutes()}"
                               required>
                        <p class="ops-field__hint">Maximum allowable restore duration in minutes during DR rehearsal (15 to 4320; default 240 = 4h).</p>
                    </div>

                    <fieldset class="ops-fieldset ops-form-grid__full">
                        <legend class="ops-fieldset__legend">Automation, Encryption &amp; Immutability Options</legend>
                        <div class="ops-check-group ops-checkbox-row">
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="enabled" value="true" checked="${policy.enabled()}">
                                <span>Enable scheduled backups</span>
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="requireEncryption" value="true" checked="${policy.requireEncryption()}">
                                <span>Require AES-256 Backup Encryption</span>
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="offsiteImmutableLock" value="true" checked="${policy.offsiteImmutableLock()}">
                                <span>Immutable Object Lock Enabled</span>
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="verifyChecksum" value="true" checked="${policy.verifyChecksum()}">
                                <span>Verify CHECKSUM &amp; RESTORE VERIFYONLY</span>
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="compressBackup" value="true" checked="${policy.compressBackup()}">
                                <span>Compress .bak archives when supported</span>
                            </label>
                        </div>
                    </fieldset>

                    <div class="ops-form-actions">
                        <span class="ops-form-actions__summary">Changes are audited under your district administrator account and apply to future runs and generated scripts.</span>
                        <div class="ops-form-actions__buttons">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save Backup Policy</button>
                        </div>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="ops-history-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ops-history-title">@template.layout.icon(name = "history")Backup &amp; DR Rehearsal History</h2>
                    <span class="b3c-box__meta"><b class="b3c-num">${dashboard.recentRuns().size()}</b> recent run(s)</span>
                </div>

                @if (dashboard.recentRuns().isEmpty())
                    <p class="b3c-box__empty">No backup or DR rehearsal runs recorded yet. Use Immediate Operations above to run a DR Rehearsal or Verify DB Integrity.</p>
                @else
                    <div class="b3c-box__scroll ops-table-scroll" tabindex="0" role="region" aria-label="Backup and DR rehearsal history">
                        <table class="b3c-table-wide ops-table" data-no-row-select>
                            <caption class="b3c-sr-only">Recent SQL Server backup, integrity verification, and DR rehearsal runs</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Started</th>
                                    <th scope="col">Operation</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Security &amp; SLA</th>
                                    <th scope="col" class="b3c-table-wide__num">Duration</th>
                                    <th scope="col" class="b3c-table-wide__num">Size</th>
                                    <th scope="col">SHA-256</th>
                                    <th scope="col">Summary</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (BackupRunRow run : dashboard.recentRuns())
                                    <tr>
                                        <th scope="row" class="b3c-num">
                                            <div class="ops-cell-stack">
                                                <span class="ops-cell-primary">${BackupDrController.formatTimestamp(run.startedAt())}</span>
                                                <span class="ops-cell-meta">${run.triggerSource()}@if (run.triggeredByName() != null && !run.triggeredByName().isBlank()) · ${run.triggeredByName()}@endif</span>
                                            </div>
                                        </th>
                                        <td>
                                            <div class="ops-cell-stack">
                                                <span class="ops-cell-primary">${BackupDrController.runKindLabel(run.runKind())}</span>
                                                <span class="ops-cell-meta b3c-num">${run.databaseName()}</span>
                                            </div>
                                        </td>
                                        <td>
                                            <span class="b3c-chip ${BackupDrController.runStatusChipClass(run.status())}">@template.layout.icon(name = BackupDrController.runStatusIcon(run.status()))${BackupDrController.runStatusLabel(run.status())}</span>
                                        </td>
                                        <td>
                                            <div class="ops-cell-stack">
                                                @if (run.encrypted())
                                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "lock")AES-256</span>
                                                @else
                                                    <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "warning")Unencrypted</span>
                                                @endif
                                                @if (run.offsiteSyncedAt() != null)
                                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "cloud")Offsite Synced</span>
                                                @endif
                                                @if (run.rpoCompliant() != null)
                                                    <span class="b3c-chip ${Boolean.TRUE.equals(run.rpoCompliant()) ? "b3c-chip--ok" : "b3c-chip--alert"}">@template.layout.icon(name = "timer")${Boolean.TRUE.equals(run.rpoCompliant()) ? "RPO OK" : "RPO Breach"}</span>
                                                @endif
                                                @if (run.rtoCompliant() != null)
                                                    <span class="b3c-chip ${Boolean.TRUE.equals(run.rtoCompliant()) ? "b3c-chip--ok" : "b3c-chip--alert"}">@template.layout.icon(name = "schedule")${Boolean.TRUE.equals(run.rtoCompliant()) ? "RTO OK" : "RTO Breach"}</span>
                                                @endif
                                            </div>
                                        </td>
                                        <td class="b3c-table-wide__num b3c-num">${BackupDrController.formatDuration(run.durationMs())}</td>
                                        <td class="b3c-table-wide__num b3c-num">${BackupDrController.formatBytes(run.fileSizeBytes())}</td>
                                        <td class="b3c-num"><code class="ops-code">${BackupDrController.shortHash(run.sha256Hex())}</code></td>
                                        <td>
                                            <div class="ops-cell-stack">
                                                <span>${run.summaryMessage() != null && !run.summaryMessage().isBlank() ? run.summaryMessage() : "—"}</span>
                                                @if (run.backupPath() != null && !run.backupPath().isBlank())
                                                    <span class="ops-cell-meta"><code class="ops-code">${run.backupPath()}</code></span>
                                                @endif
                                            </div>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        </div>
    `
)
