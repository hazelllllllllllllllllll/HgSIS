@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.discipline.DisciplineModels.StudentOption
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param List<StudentOption> students
@param Long preselectedStudentId = null
@param Map<String, String> locations
@param Map<String, String> behaviors
@param Map<String, String> severities
@param Map<String, String> roles
@param String todayIso
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Log Discipline Incident",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Discipline",
    heading = "Log discipline incident",
    stepper = @`<a class="b3c-step" href="/discipline">‹ Discipline Console</a>`,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/discipline.css">
        <div class="disc-page">
            @if (error != null && !error.isBlank())
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            <section class="b3c-box" aria-labelledby="new-inc-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="new-inc-title">Incident details</h2>
                    <span class="b3c-box__meta">Audited to record history</span>
                </div>
                <form method="post" action="/discipline" class="disc-form-grid">
                    @template.layout.csrf()

                    <div class="sx-field">
                        <label for="disc-school">School</label>
                        <select id="disc-school" name="schoolId" required>
                            @for (var sc : schools)
                                <option value="${sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>

                    <div class="sx-field">
                        <label for="disc-student">Student</label>
                        <select id="disc-student" name="primaryStudentId" required>
                            @for (var st : students)
                                <option value="${st.id()}" selected="${preselectedStudentId != null && preselectedStudentId.longValue() == st.id()}">${st.displayName()} (${st.sisId()} · Gr ${st.gradeLevel() != null ? st.gradeLevel() : "—"})</option>
                            @endfor
                        </select>
                    </div>

                    <div class="sx-field">
                        <label for="disc-date">Date occurred</label>
                        <input id="disc-date" type="date" name="occurredOn" value="${todayIso}" required>
                    </div>

                    <div class="sx-field">
                        <label for="disc-time">Time (optional)</label>
                        <input id="disc-time" type="text" name="occurredTime" maxlength="16" placeholder="10:15">
                    </div>

                    <div class="sx-field">
                        <label for="disc-behavior">Behavior (MSDS category)</label>
                        <select id="disc-behavior" name="behaviorCode" required>
                            @for (var b : behaviors.entrySet())
                                <option value="${b.getKey()}">${b.getValue()}</option>
                            @endfor
                        </select>
                    </div>

                    <div class="sx-field">
                        <label for="disc-location">Location</label>
                        <select id="disc-location" name="locationCode" required>
                            @for (var l : locations.entrySet())
                                <option value="${l.getKey()}">${l.getValue()}</option>
                            @endfor
                        </select>
                    </div>

                    <div class="sx-field">
                        <label for="disc-severity">Severity</label>
                        <select id="disc-severity" name="severity" required>
                            @for (var sev : severities.entrySet())
                                <option value="${sev.getKey()}">${sev.getValue()}</option>
                            @endfor
                        </select>
                    </div>

                    <div class="sx-field">
                        <label for="disc-role">Student role</label>
                        <select id="disc-role" name="participantRole" required>
                            @for (var r : roles.entrySet())
                                <option value="${r.getKey()}">${r.getValue()}</option>
                            @endfor
                        </select>
                    </div>

                    <div class="disc-form-grid__full disc-checks">
                        <label><input type="checkbox" name="seclusionUsed" value="true"> Emergency seclusion used (PA 394)</label>
                        <label><input type="checkbox" name="restraintUsed" value="true"> Emergency physical restraint used (PA 394)</label>
                    </div>

                    <div class="sx-field disc-form-grid__full">
                        <label for="disc-summary">Factual incident summary</label>
                        <textarea id="disc-summary" name="summary" rows="4" maxlength="1000" required placeholder="Document factual observations without unrelated students' names."></textarea>
                    </div>

                    <div class="sx-field disc-form-grid__full">
                        <label for="disc-notes">Participant notes (optional)</label>
                        <textarea id="disc-notes" name="participantNotes" rows="2" maxlength="1000"></textarea>
                    </div>

                    <div class="sx-actions disc-form-grid__full">
                        <a class="app-button app-button--standard" href="/discipline">Cancel</a>
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save incident</button>
                    </div>
                </form>
            </section>
        </div>
    `
)
