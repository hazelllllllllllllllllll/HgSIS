@import org.hydrogen.domain.counseling.CounselingAccessService.StudentCounselingAccess
@import org.hydrogen.domain.counseling.CounselingModels.ResolvedCounselor
@import org.hydrogen.domain.counseling.CounselingPhase2Models.EwsStudentEvidenceView
@import org.hydrogen.domain.enrollment.Student
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentCounselingAccess access
@param ResolvedCounselor assignedCounselor = null
@param EwsStudentEvidenceView evidence
@param boolean canManageEws = false
@param boolean canManageMtss = false
@param String notice = null
@param String error = null
!{var risk = evidence.risk();}
!{var cfg = evidence.thresholds();}
@template.layout.b3c_shell(
    pageTitle = "Early warning detail",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    extraCss = "/css/students.css,/css/counseling.css",
    stepper = @`<a class="b3c-step" href="/counseling/ews">‹ Early warning queue</a>`,
    recordHeader = @`
        @template.layout.student_header(
            displayName = student.displayName(),
            generationCode = student.generationCode(),
            sisId = student.sisId(),
            stateId = student.stateStudentId(),
            gradeLevel = student.gradeLevel(),
            schoolName = student.schoolName(),
            status = student.status(),
            statusLabel = student.statusLabel(),
            preferredName = student.preferredFirstName(),
            compact = true,
            extraMeta = @`
                @if (assignedCounselor != null)
                    Counselor <b data-pii-blur="true">${assignedCounselor.counselorName()}</b>
                @else
                    Counselor <b>Unassigned</b>
                @endif
            `
        )
    `,
    pivots = @`@template.layout.student_pivots(studentId = student.id(), current = "counseling")`,
    main = @`
        <div class="cns-page cns-touch">
            @template.counseling.student_subnav(
                studentId = student.id(),
                current = "ews",
                canViewTier2 = access.canViewTier2(),
                canAccessTier3 = access.canAccessTier3()
            )
            @if (error != null && !error.isBlank())
                <div class="cns-banner cns-banner--danger" role="alert"><p class="cns-banner__title">${error}</p></div>
            @elseif (notice != null && !notice.isBlank())
                <div class="cns-banner cns-banner--ok" role="status"><p class="cns-banner__title">${notice}</p></div>
            @elseif (risk.mdrProximityWarning())
                <div class="cns-banner cns-banner--danger" role="alert">
                    <div>
                        <p class="cns-banner__title">IDEA 10-day MDR proximity alert</p>
                        <p class="cns-banner__text">Student has an active IEP or Section 504 plan with <span class="b3c-num">${risk.removalDaysYtd().toPlainString()}</span> cumulative removal days this year.</p>
                    </div>
                </div>
            @endif

            <div class="b3c-cols">
                <div class="cns-page">
                    <section class="b3c-box" aria-labelledby="ews-a-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="ews-a-title">A · Attendance evidence</h2>
                            @if ("high_risk".equals(risk.attendanceTier()))
                                <span class="b3c-chip b3c-chip--alert">High risk</span>
                            @elseif ("moderate".equals(risk.attendanceTier()))
                                <span class="b3c-chip b3c-chip--warn">Moderate</span>
                            @elseif ("watch".equals(risk.attendanceTier()))
                                <span class="b3c-chip b3c-chip--info">Watch</span>
                            @else
                                <span class="b3c-chip b3c-chip--ok">On track</span>
                            @endif
                        </div>
                        <dl class="cns-metric-list">
                            <div>
                                <dt>Absence rate YTD</dt>
                                <dd class="b3c-num">${risk.absencePercentLabel()}<small>Threshold: &gt;= ${cfg.chronicAbsenceHighPct()} high / &gt;= ${cfg.chronicAbsenceModPct()} moderate</small></dd>
                            </div>
                            <div>
                                <dt>Unexcused streak (15d)</dt>
                                <dd class="b3c-num">${risk.unexcusedStreakDays()} days<small>Threshold: &gt;= ${cfg.unexcusedStreakDays()} days moderate</small></dd>
                            </div>
                            <div>
                                <dt>Rolling tardies (20d)</dt>
                                <dd class="b3c-num">${risk.tardies20d()}<small>Threshold: &gt;= ${cfg.tardyCount20d()} watch</small></dd>
                            </div>
                        </dl>
                        @if (evidence.recentAbsences().isEmpty())
                            <p class="b3c-note">No absences or tardies recorded for this school year.</p>
                        @else
                            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Recent attendance events">
                                <table class="b3c-table-wide cns-stack">
                                    <caption class="b3c-sr-only">Recent attendance events</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col">Date</th>
                                            <th scope="col">Daily status</th>
                                            <th scope="col" class="b3c-table-wide__num">Ratio</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (var ab : evidence.recentAbsences())
                                            !{String abStatus = ab.dailyStatus() == null || ab.dailyStatus().isBlank() ? "" : Character.toUpperCase(ab.dailyStatus().charAt(0)) + ab.dailyStatus().substring(1).replace('_', ' ');}
                                            <tr>
                                                <td class="b3c-num" data-label="Date">${ab.attendanceDate().toString()}</td>
                                                <td data-label="Daily status">${abStatus}</td>
                                                <td class="b3c-table-wide__num b3c-num" data-label="Ratio">${ab.attendanceRatio() != null ? ab.attendanceRatio().toPlainString() : "—"}</td>
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </section>

                    <section class="b3c-box" aria-labelledby="ews-b-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="ews-b-title">B · Behavior evidence</h2>
                            @if ("high_risk".equals(risk.behaviorTier()))
                                <span class="b3c-chip b3c-chip--alert">High risk</span>
                            @elseif ("moderate".equals(risk.behaviorTier()))
                                <span class="b3c-chip b3c-chip--warn">Moderate</span>
                            @elseif ("watch".equals(risk.behaviorTier()))
                                <span class="b3c-chip b3c-chip--info">Watch</span>
                            @else
                                <span class="b3c-chip b3c-chip--ok">On track</span>
                            @endif
                        </div>
                        <dl class="cns-metric-list">
                            <div>
                                <dt>Major / safety incidents YTD</dt>
                                <dd class="b3c-num">${risk.majorIncidentCount()}<small>Threshold: &gt;= ${cfg.behaviorMajorHigh()} high</small></dd>
                            </div>
                            <div>
                                <dt>Minor incidents YTD</dt>
                                <dd class="b3c-num">${risk.minorIncidentCount()}<small>Threshold: &gt;= 3 moderate</small></dd>
                            </div>
                            <div>
                                <dt>Cumulative removal days</dt>
                                <dd class="b3c-num">${risk.removalDaysYtd().toPlainString()}<small>Threshold: &gt;= ${cfg.behaviorRemovalDaysHigh().toPlainString()} high</small></dd>
                            </div>
                            <div>
                                <dt>Active IEP / Section 504</dt>
                                <dd>${evidence.hasActiveIepOr504() ? "Yes" : "No"}<small>${risk.mdrProximityWarning() ? "MDR 10-day review proximity" : "Standard tracking"}</small></dd>
                            </div>
                        </dl>
                        @if (evidence.behaviorIncidents().isEmpty())
                            <p class="b3c-note">No behavior incidents recorded for this school year.</p>
                        @else
                            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Behavior incidents">
                                <table class="b3c-table-wide cns-stack">
                                    <caption class="b3c-sr-only">Behavior incidents</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col">Date</th>
                                            <th scope="col">Incident</th>
                                            <th scope="col">Behavior</th>
                                            <th scope="col">Severity</th>
                                            <th scope="col" class="b3c-table-wide__num">Removal days</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (var bi : evidence.behaviorIncidents())
                                            !{String sevLabel = bi.severity() == null || bi.severity().isBlank() ? "" : Character.toUpperCase(bi.severity().charAt(0)) + bi.severity().substring(1).replace('_', ' ');}
                                            <tr>
                                                <td class="b3c-num" data-label="Date">${bi.occurredOn().toString()}</td>
                                                <td class="b3c-num" data-label="Incident">${bi.incidentNumber()}</td>
                                                <td data-label="Behavior">${bi.behaviorCode()}</td>
                                                <td data-label="Severity">${sevLabel}</td>
                                                <td class="b3c-table-wide__num b3c-num" data-label="Removal days">${bi.removalDays().toPlainString()}</td>
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </section>

                    <section class="b3c-box" aria-labelledby="ews-c-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="ews-c-title">C · Course performance and MMC evidence</h2>
                            @if ("high_risk".equals(risk.courseTier()))
                                <span class="b3c-chip b3c-chip--alert">High risk</span>
                            @elseif ("moderate".equals(risk.courseTier()))
                                <span class="b3c-chip b3c-chip--warn">Moderate</span>
                            @elseif ("watch".equals(risk.courseTier()))
                                <span class="b3c-chip b3c-chip--info">Watch</span>
                            @else
                                <span class="b3c-chip b3c-chip--ok">On track</span>
                            @endif
                        </div>
                        <dl class="cns-metric-list">
                            <div>
                                <dt>Failing courses</dt>
                                <dd class="b3c-num">${risk.failingCourseCount()}<small>Threshold: &gt;= ${cfg.failingCoursesHigh()} high / &gt;= ${cfg.failingCoursesMod()} moderate</small></dd>
                            </div>
                            <div>
                                <dt>Unweighted GPA</dt>
                                <dd class="b3c-num">${risk.currentGpa() != null ? risk.currentGpa().toPlainString() : "—"}<small>@if (evidence.gpaDelta() != null)Delta ${evidence.gpaDelta().toPlainString()} vs. &gt;= ${cfg.gpaDropThreshold().toPlainString()} drop@else Prior period GPA not recorded@endif</small></dd>
                            </div>
                            <div>
                                <dt>MMC graduation pace</dt>
                                !{String mmcLabel = risk.mmcStatus() == null || risk.mmcStatus().isBlank() ? "N/A" : Character.toUpperCase(risk.mmcStatus().charAt(0)) + risk.mmcStatus().substring(1).replace('_', ' ');}
                                <dd>${mmcLabel}<small>Earned credits: <span class="b3c-num">${evidence.earnedCredits().toPlainString()}</span></small></dd>
                            </div>
                        </dl>
                        @if (evidence.failingCourses().isEmpty())
                            <p class="b3c-note">No current failing term marks recorded.</p>
                        @else
                            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Current failing courses">
                                <table class="b3c-table-wide cns-stack">
                                    <caption class="b3c-sr-only">Current failing courses</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col">Course</th>
                                            <th scope="col">Teacher</th>
                                            <th scope="col" class="b3c-table-wide__num">Current %</th>
                                            <th scope="col">Mark</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (var fc : evidence.failingCourses())
                                            <tr>
                                                <td data-label="Course"><span class="b3c-num">${fc.courseCode()}</span> · ${fc.courseTitle()}</td>
                                                <td data-label="Teacher">${fc.teacherName()}</td>
                                                <td class="b3c-table-wide__num b3c-num" data-label="Current %">${fc.percentage() != null ? fc.percentage().toPlainString() + "%" : "—"}</td>
                                                <td data-label="Mark">${fc.letterGrade() != null ? fc.letterGrade() : "—"}</td>
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </section>
                </div>

                <aside class="cns-page" aria-label="Early warning actions">
                    <section class="b3c-box" aria-labelledby="ews-triage-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="ews-triage-title">Triage review</h2>
                            <span class="b3c-chip">${risk.riskTierLabel()}</span>
                        </div>
                        @if (!risk.reasons().isEmpty())
                            <ul>
                                @for (var reason : risk.reasons())
                                    <li>${reason}</li>
                                @endfor
                            </ul>
                        @endif
                        @if (canManageEws)
                            <form method="post" action="/students/${student.id()}/counseling/ews/triage">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="ews-review-status">Triage status</label>
                                    <select class="app-field__select" id="ews-review-status" name="reviewStatus">
                                        <option value="unreviewed" selected="${"unreviewed".equals(risk.reviewStatus())}">Unreviewed</option>
                                        <option value="monitoring" selected="${"monitoring".equals(risk.reviewStatus())}">Monitoring</option>
                                        <option value="intervening" selected="${"intervening".equals(risk.reviewStatus())}">Intervening</option>
                                        <option value="resolved" selected="${"resolved".equals(risk.reviewStatus())}">Resolved</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="ews-review-note">Review note</label>
                                    <textarea class="app-field__input app-field__input--multiline" id="ews-review-note" name="reviewNote" rows="3" data-pii-blur="true">${risk.reviewNote() != null ? risk.reviewNote() : ""}</textarea>
                                </div>
                                <div class="cns-actions-row">
                                    <button type="submit" class="app-button app-button--main">Save triage</button>
                                </div>
                            </form>
                        @else
                            <dl class="cns-dl">
                                <div>
                                    <dt>Current status</dt>
                                    <dd>${risk.reviewStatusLabel()}</dd>
                                </div>
                                @if (risk.reviewNote() != null && !risk.reviewNote().isBlank())
                                    <div>
                                        <dt>Review note</dt>
                                        <dd data-pii-blur="true">${risk.reviewNote()}</dd>
                                    </div>
                                @endif
                            </dl>
                        @endif
                    </section>

                    <section class="b3c-box" aria-labelledby="ews-coord-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="ews-coord-title">Coordinate support</h2>
                        </div>
                        <p class="b3c-note">Active MTSS / IRIP plans: <b class="b3c-num">${evidence.activeMtssPlanCount()}</b></p>
                        <div class="cns-actions-row">
                            @if (canManageMtss)
                                <a class="app-button app-button--standard" href="/counseling/mtss?studentId=${student.id()}#new-plan-box">Start MTSS intervention</a>
                            @endif
                            <a class="app-button app-button--standard" href="/students/${student.id()}/counseling/conferences">Log parent conference</a>
                            <a class="app-button app-button--text" href="/students/${student.id()}/counseling">Open student Counseling tab</a>
                        </div>
                    </section>
                </aside>
            </div>
        </div>
    `
)
