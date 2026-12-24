@import java.util.Collection
@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.assets.AssetModels.WithdrawalGuardSummary
@import org.hydrogen.domain.enrollment.Enrollment
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.web.students.FormState
@import org.hydrogen.web.students.StudentFrame
@param StudentFrame frame
@param List<Enrollment> enrollments
@param List<SchoolOption> schools
@param Map<String, String> exitCodes
@param Collection<String> roles
@param List<String> grades
@param FormState form
@param String activeForm
@param long activeEnrollment
@param String today
@param WithdrawalGuardSummary assetGuard = null
@template.students.frame(
    frame = frame,
    main = @`
        @if(!frame.canEdit())
            <p class="sx-warn" role="status">Sign in to make changes. You can look at the enrollments, but the forms will not save.</p>
        @endif
        @if(!activeForm.isEmpty())
            @template.students.problems(form = form)
        @endif
        <section class="b3c-box" aria-label="Registrar lifecycle actions">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title">Registrar Actions &amp; Cumulative Record</h2>
                <span class="b3c-box__meta">Guided withdrawal clearance and state cumulative folder export</span>
            </div>
            <div class="b3c-actions-row">
                <a class="app-button app-button--standard" href="/students/${frame.student().id()}/withdraw-wizard">@template.layout.icon(name = "assignment_return")Transfer-Out &amp; Clearance Wizard</a>
                <a class="app-button app-button--standard" href="/students/${frame.student().id()}/ca60.pdf" data-no-boost>@template.layout.icon(name = "picture_as_pdf")Michigan CA-60 Folder PDF</a>
            </div>
        </section>
        <section class="b3c-box" aria-labelledby="enr-list-title">
        <div class="b3c-box__head"><h2 class="b3c-box__title" id="enr-list-title">Enrollments</h2><span class="b3c-box__meta">An enrollment is closed with an exit code, never deleted</span></div>
        @if(enrollments.isEmpty())
            <p class="b3c-note">This student isn't enrolled in any classes yet.</p>
        @else
            <div class="sx-table-wrap">
            <table class="b3c-table">
                <caption class="b3c-sr-only">Enrollments, newest first</caption>
                <thead>
                    <tr><th scope="col">School</th><th scope="col">Year</th><th scope="col">Grade</th><th scope="col">From</th><th scope="col">To</th><th scope="col">FTE</th><th scope="col">Kind</th><th scope="col">Status</th></tr>
                </thead>
                <tbody>
                    @for (var enrollment : enrollments)
                        !{String enrRole = enrollment.role() == null || enrollment.role().isBlank() ? "" : Character.toUpperCase(enrollment.role().charAt(0)) + enrollment.role().substring(1).replace('_', ' ');
                          String enrStatus = enrollment.status() == null || enrollment.status().isBlank() ? "" : Character.toUpperCase(enrollment.status().charAt(0)) + enrollment.status().substring(1).replace('_', ' ');}
                        <tr>
                            <td>${enrollment.schoolName()}</td>
                            <td class="b3c-num">@if(enrollment.schoolYearName() != null)${enrollment.schoolYearName()}@else<span class="b3c-quiet">Not on file</span>@endif</td>
                            <td class="b3c-num">${enrollment.gradeLevel()}</td>
                            <td class="b3c-num">${enrollment.startDate().toString()}</td>
                            <td class="b3c-num">@if(enrollment.endDate() != null)${enrollment.endDate().toString()}@if(enrollment.exitCode() != null) (exit ${enrollment.exitCode()})@endif@else Open@endif</td>
                            <td class="b3c-num">${enrollment.fte().toPlainString()}</td>
                            <td>${enrRole}@if(enrollment.primary() && enrollment.open()), primary@endif</td>
                            <td>${enrStatus}</td>
                        </tr>
                    @endfor
                </tbody>
            </table>
            </div>
        @endif
        </section>

        @for (var enrollment : enrollments)
            @if(enrollment.open())
                <section class="b3c-box" aria-labelledby="enr-open-${enrollment.id()}">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="enr-open-${enrollment.id()}">${enrollment.schoolName()}, grade <span class="b3c-num">${enrollment.gradeLevel()}</span></h2><span class="b3c-box__meta">Open since <span class="b3c-num">${enrollment.startDate().toString()}</span></span></div>
                <details class="sx-details" open="${activeForm.equals("change") && activeEnrollment == enrollment.id()}">
                    <summary>Change grade, FTE or kind</summary>
                    <form method="post" action="/students/${frame.student().id()}/enrollments/${enrollment.id()}" class="sx-form">
                        @template.layout.csrf()
                        <input type="hidden" name="q" value="${frame.q()}">
                        <p class="sx-hint sx-span">This does not change class schedules.</p>
                        @if(activeForm.equals("change") && activeEnrollment == enrollment.id())
                            @template.students.field(form = form, name = "gradeLevel", label = "Grade", required = true, prefix = "c" + enrollment.id() + "-")
                            @template.students.field(form = form, name = "fte", label = "FTE", required = true, prefix = "c" + enrollment.id() + "-")
                        @else
                            <div class="sx-field"><label for="c${enrollment.id()}-grade">Grade <span class="sx-req">(required)</span></label><input id="c${enrollment.id()}-grade" name="gradeLevel" value="${enrollment.gradeLevel()}" required autocomplete="off"></div>
                            <div class="sx-field"><label for="c${enrollment.id()}-fte">FTE <span class="sx-req">(required)</span></label><input id="c${enrollment.id()}-fte" name="fte" value="${enrollment.fte().toPlainString()}" required autocomplete="off"><span class="sx-hint">1.00 is full time</span></div>
                        @endif
                        <div class="sx-field">
                            <label for="c${enrollment.id()}-role">Kind of enrollment</label>
                            <select id="c${enrollment.id()}-role" name="role">
                                @for (var role : roles)
                                    <option value="${role}" selected="${role.equals(enrollment.role())}">${role.replace('_', ' ')}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-actions"><button type="submit" class="sx-button" disabled="${!frame.canEdit()}">Save change</button></div>
                    </form>
                </details>
                <details class="sx-details" open="${activeForm.equals("transfer") && activeEnrollment == enrollment.id()}">
                    <summary>Transfer to another school</summary>
                    <form method="post" action="/students/${frame.student().id()}/enrollments/${enrollment.id()}/transfer" class="sx-form">
                        @template.layout.csrf()
                        <input type="hidden" name="q" value="${frame.q()}">
                        <p class="sx-hint sx-span">The enrollment here ends on the transfer date, and a new one starts at the other school the same day with the same grade and FTE.</p>
                        <div class="sx-field">
                            <label for="t${enrollment.id()}-school">New school <span class="sx-req">(required)</span></label>
                            <select id="t${enrollment.id()}-school" name="schoolId" required>
                                <option value="">Choose a school</option>
                                @for (var school : schools)
                                    @if(school.id() != enrollment.schoolId())
                                        <option value="${school.id()}" selected="${activeForm.equals("transfer") && form.is("schoolId", Long.toString(school.id()))}">${school.name()}</option>
                                    @endif
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field"><label for="t${enrollment.id()}-date">Transfer date <span class="sx-req">(required)</span></label><input id="t${enrollment.id()}-date" type="date" name="date" value="${activeForm.equals("transfer") && !form.v("date").isEmpty() ? form.v("date") : today}" required></div>
                        <div class="sx-field">
                            <label for="t${enrollment.id()}-exit">Exit code <span class="sx-req">(required)</span></label>
                            <select id="t${enrollment.id()}-exit" name="exitCode" required>
                                <option value="">Choose the reason</option>
                                @for (var code : exitCodes.entrySet())
                                    <option value="${code.getKey()}" selected="${activeForm.equals("transfer") && form.is("exitCode", code.getKey())}">${code.getKey()} ${code.getValue()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field"><label for="t${enrollment.id()}-entry">Entry code at the new school</label><input id="t${enrollment.id()}-entry" name="entryCode" value="${activeForm.equals("transfer") ? form.v("entryCode") : ""}" autocomplete="off"></div>
                        @if (assetGuard != null)
                            <div class="sx-span">@template.assets.withdrawal_guard_fragment(guard = assetGuard, transferMode = true)</div>
                        @endif
                        <div class="sx-actions"><button type="submit" class="sx-button" disabled="${!frame.canEdit()}">Transfer</button></div>
                    </form>
                </details>
                <details class="sx-details" open="${activeForm.equals("withdraw") && activeEnrollment == enrollment.id()}">
                    <summary>Withdraw</summary>
                    <form method="post" action="/students/${frame.student().id()}/enrollments/${enrollment.id()}/withdraw" class="sx-form">
                        @template.layout.csrf()
                        <input type="hidden" name="q" value="${frame.q()}">
                        <p class="sx-hint sx-span">Withdrawing ends this enrollment. The student, guardians, history, attendance and grades are kept.</p>
                        @if (assetGuard != null)
                            <div class="sx-span">@template.assets.withdrawal_guard_fragment(guard = assetGuard, transferMode = false)</div>
                        @endif
                        <div class="sx-field"><label for="w${enrollment.id()}-date">Last day <span class="sx-req">(required)</span></label><input id="w${enrollment.id()}-date" type="date" name="date" value="${activeForm.equals("withdraw") && !form.v("date").isEmpty() ? form.v("date") : today}" required></div>
                        <div class="sx-field">
                            <label for="w${enrollment.id()}-exit">Exit code <span class="sx-req">(required)</span></label>
                            <select id="w${enrollment.id()}-exit" name="exitCode" required>
                                <option value="">Choose the reason</option>
                                @for (var code : exitCodes.entrySet())
                                    <option value="${code.getKey()}" selected="${activeForm.equals("withdraw") && form.is("exitCode", code.getKey())}">${code.getKey()} ${code.getValue()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-actions"><button type="submit" class="sx-button" disabled="${!frame.canEdit()}">Withdraw student</button></div>
                    </form>
                </details>
                </section>
            @endif
        @endfor

        <section class="b3c-box" aria-labelledby="enr-new-title">
        <div class="b3c-box__head"><h2 class="b3c-box__title" id="enr-new-title">Enroll</h2><span class="b3c-box__meta">A new enrollment, such as a student coming back</span></div>
        <form method="post" action="/students/${frame.student().id()}/enrollments" class="sx-form">
            @template.layout.csrf()
            <input type="hidden" name="q" value="${frame.q()}">
            <div class="sx-field">
                <label for="n-school">School <span class="sx-req">(required)</span></label>
                <select id="n-school" name="schoolId" required>
                    <option value="">Choose a school</option>
                    @for (var school : schools)
                        <option value="${school.id()}" selected="${activeForm.equals("enroll") && form.is("schoolId", Long.toString(school.id()))}">${school.name()}</option>
                    @endfor
                </select>
                @if(activeForm.equals("enroll") && form.error("schoolId") != null)<span class="sx-error">${form.error("schoolId")}</span>@endif
            </div>
            <div class="sx-field">
                <label for="n-grade">Grade <span class="sx-req">(required)</span></label>
                <select id="n-grade" name="gradeLevel" required>
                    <option value="">Choose a grade</option>
                    @for (var grade : grades)
                        <option value="${grade}" selected="${activeForm.equals("enroll") && form.is("gradeLevel", grade)}">${grade}</option>
                    @endfor
                </select>
            </div>
            <div class="sx-field"><label for="n-start">Start date <span class="sx-req">(required)</span></label><input id="n-start" type="date" name="startDate" value="${activeForm.equals("enroll") && !form.v("startDate").isEmpty() ? form.v("startDate") : today}" required></div>
            <div class="sx-field"><label for="n-fte">FTE</label><input id="n-fte" name="fte" value="${activeForm.equals("enroll") && !form.v("fte").isEmpty() ? form.v("fte") : "1.00"}" autocomplete="off"><span class="sx-hint">1.00 is full time</span></div>
            <div class="sx-field">
                <label for="n-role">Kind of enrollment</label>
                <select id="n-role" name="role">
                    @for (var role : roles)
                        <option value="${role}" selected="${activeForm.equals("enroll") && form.is("role", role)}">${role.replace('_', ' ')}</option>
                    @endfor
                </select>
            </div>
            <div class="sx-field"><label for="n-entry">Entry code</label><input id="n-entry" name="entryCode" value="${activeForm.equals("enroll") ? form.v("entryCode") : ""}" autocomplete="off"></div>
            <div class="sx-actions"><button type="submit" class="sx-button" disabled="${!frame.canEdit()}">Enroll</button></div>
        </form>
        </section>
    `
)
