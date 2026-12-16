@import org.hydrogen.domain.transportation.DailyDismissalModels.HomeroomDismissalView
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param HomeroomDismissalView view
@template.layout.b3c_shell(
    pageTitle = "Homeroom dismissal",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Home",
    heading = "Homeroom dismissal",
    stepper = @`<span class="b3c-list-meta"><span class="b3c-num">${view.todayLabel()}</span> · <span class="b3c-num">${view.totalStudents()}</span> students</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/home">Back to Home</a>
    `,
    extraCss = "/css/students.css,/css/transportation.css",
    main = @`
        <div class="trn-page trn-touch">
            @if (view.sections().size() > 1)
                <form method="get" action="/dismissal/homeroom" class="b3c-filter">
                    <div class="app-field trn-filter-field">
                        <label class="app-field__label" for="hr-section">Release roster section</label>
                        <select class="app-field__select" id="hr-section" name="sectionId">
                            @for (var sec : view.sections())
                                <option value="${sec.sectionId()}" selected="${view.selectedSection() != null && view.selectedSection().sectionId() == sec.sectionId()}">${sec.label()} · ${sec.teacherName()}</option>
                            @endfor
                        </select>
                    </div>
                    <button type="submit" class="app-button app-button--standard">Show</button>
                </form>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="hr-changed-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="hr-changed-title">Changed today and early departures</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${view.changedAndEarlyDepartures().size()}</span> student(s)</span>
                </div>
                @if (view.changedAndEarlyDepartures().isEmpty())
                    <p class="b3c-box__empty">No dismissal changes or early departures in this homeroom today.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide trn-stack">
                            <caption class="b3c-sr-only">Homeroom dismissal changes and early departures</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Today's plan</th>
                                    <th scope="col">Usual plan</th>
                                    <th scope="col">Status</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var s : view.changedAndEarlyDepartures())
                                    <tr>
                                        <td data-label="Student"><strong data-pii-blur="true">${s.studentDisplayName()}</strong></td>
                                        <td data-label="Today's plan">
                                            <strong>${s.resolvedModeLabel()}</strong>
                                            @if (s.isBusRider() && s.routeCode() != null)
                                                · Bus ${s.busNumber() != null ? s.busNumber() : s.routeCode()}
                                            @endif
                                            @if (s.busPassCode() != null)
                                                · <span class="b3c-num" data-pii-blur="true">${s.busPassCode()}</span>
                                            @endif
                                        </td>
                                        <td data-label="Usual plan" class="b3c-quiet">${s.baselinePlanLabel()}</td>
                                        <td data-label="Status">
                                            @if (s.departedEarlyOrAbsent())
                                                <span class="b3c-chip b3c-chip--alert">${s.departureBadge()}</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">Changed today</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @for (var group : view.modeGroups())
                <section class="b3c-box b3c-box--flush" aria-labelledby="hr-grp-${group.modeKey()}">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="hr-grp-${group.modeKey()}">${group.modeHeading()}</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${group.students().size()}</span> student(s)</span>
                    </div>
                    <ul class="trn-flat-list trn-homeroom-list">
                        @for (var st : group.students())
                            <li>
                                <div>
                                    <strong data-pii-blur="true">${st.studentDisplayName()}</strong>
                                    @if (st.stopDescription() != null)
                                        <span class="b3c-quiet"> · ${st.stopDescription()}</span>
                                    @endif
                                    @if (st.carlineTagCode() != null && !st.carlineTagCode().isBlank() && st.isCarRider())
                                        <span class="b3c-quiet"> · Tag <span class="b3c-num" data-pii-blur="true">#${st.carlineTagCode()}</span></span>
                                    @endif
                                </div>
                                <div class="trn-queue-card__chips">
                                    @if (st.changedToday())
                                        <span class="b3c-chip b3c-chip--warn">Changed today</span>
                                    @endif
                                    @if (st.handToHandRequired())
                                        <span class="b3c-chip b3c-chip--info">Hand-to-hand</span>
                                    @endif
                                    @if (st.isCompleted())
                                        <span class="b3c-chip b3c-chip--ok">${"boarded".equals(st.liveState()) ? "Boarded" : "Released"}</span>
                                    @endif
                                </div>
                            </li>
                        @endfor
                    </ul>
                </section>
            @endfor
        </div>
    `
)
