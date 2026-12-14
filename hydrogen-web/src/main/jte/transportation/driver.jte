@import org.hydrogen.domain.transportation.DailyDismissalModels.DriverDepotView
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param DriverDepotView portal
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>Pre-trip route roster · Hydrogen SIS</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/transportation.css">
</head>
<body class="trn-driver-body trn-touch${privacyBlurred ? " is-privacy-blurred" : ""}">
    <div class="trn-driver-safety-strip" role="alert">
        Pre-trip and depot use only · never operate while driving
    </div>
    <header class="trn-driver-header">
        <div>
            <h1>Pre-trip route roster</h1>
            <div>${districtName} · <span class="b3c-num">${portal.today().toString()}</span></div>
        </div>
        @if (!portal.assignedRoutes().isEmpty())
            <form method="get" action="/transportation/driver" class="trn-inline-form">
                <label for="drv-route-select" class="b3c-sr-only">Select assigned route</label>
                <select class="app-field__select trn-driver-header__select" id="drv-route-select" name="routeId">
                    @for (var r : portal.assignedRoutes())
                        <option value="${r.id()}" selected="${portal.activeRoster() != null && portal.activeRoster().route().id() == r.id()}">
                            ${r.routeCode()} (${r.legType()}) — Bus ${r.busNumber() != null ? r.busNumber() : "—"}
                        </option>
                    @endfor
                </select>
                <button type="submit" class="app-button app-button--standard">Load route</button>
            </form>
        @endif
    </header>

    <main id="main-content" class="trn-driver-main">
        @if (portal.activeRoster() == null)
            <section class="b3c-box">
                <p class="b3c-box__empty">No active routes are currently assigned to your account.</p>
            </section>
        @else
            !{var roster = portal.activeRoster();}
            <dl class="b3c-figures" aria-label="Route pre-trip metrics">
                <div>
                    <dt>Route</dt>
                    <dd>${roster.route().routeCode()}</dd>
                    <dd class="trn-fig__sub">${roster.route().routeName()}</dd>
                </div>
                <div>
                    <dt>Active riders</dt>
                    <dd class="b3c-num">${roster.totalActiveRiders()}</dd>
                    <dd class="trn-fig__sub">Leg: ${roster.route().legType()}</dd>
                </div>
                <div class="${roster.excludedTodayCount() > 0 ? "trn-fig--warn" : "trn-fig--ok"}">
                    <dt>Not riding today</dt>
                    <dd class="b3c-num">${roster.excludedTodayCount()}</dd>
                    <dd class="trn-fig__sub">Absent, early departure, or change</dd>
                </div>
                <div class="trn-fig--ok">
                    <dt>Stops</dt>
                    <dd class="b3c-num">${roster.route().stops().size()}</dd>
                    <dd class="trn-fig__sub">Bus ${roster.route().busNumber() != null ? roster.route().busNumber() : "—"}</dd>
                </div>
            </dl>

            @if (!roster.addedToday().isEmpty() || !roster.removedToday().isEmpty())
                <section class="b3c-box" aria-labelledby="drv-changes-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="drv-changes-title">Changed today</h2>
                        <span class="b3c-box__meta">
                            +<span class="b3c-num">${roster.addedToday().size()}</span> added ·
                            <span class="b3c-num">${roster.removedToday().size()}</span> removed
                        </span>
                    </div>
                    <ul class="trn-flat-list">
                        @for (var added : roster.addedToday())
                            <li>
                                <strong data-pii-blur="true">${added.studentDisplayName()}</strong>
                                <span class="b3c-chip b3c-chip--info" data-pii-blur="true">Added via bus pass ${added.busPassCode()}</span>
                            </li>
                        @endfor
                        @for (var removed : roster.removedToday())
                            <li>
                                <strong data-pii-blur="true">${removed.studentDisplayName()}</strong>
                                <span class="b3c-chip b3c-chip--warn">Removed today</span>
                            </li>
                        @endfor
                    </ul>
                </section>
            @endif

            @if (roster.riders().isEmpty())
                <section class="b3c-box">
                    <p class="b3c-box__empty">No riders assigned to this route today.</p>
                </section>
            @else
                @for (var rider : roster.riders())
                    <article class="trn-driver-card">
                        <div class="trn-driver-card__head">
                            <div>
                                <strong data-pii-blur="true">${rider.studentDisplayName()}</strong>
                                <span class="b3c-quiet"> · Grade ${rider.gradeLevel()} · ${rider.schoolName()}</span>
                            </div>
                            <span class="b3c-chip ${rider.removedToday() ? "b3c-chip--warn" : (rider.addedViaBusPass() ? "b3c-chip--info" : "b3c-chip--ok")}" data-pii-blur="true">${rider.todayStatusBadge()}</span>
                        </div>
                        <div class="b3c-quiet">
                            @if (rider.stopSequence() != null)
                                <span class="b3c-num">Stop #${String.valueOf(rider.stopSequence())}</span> ·
                            @endif
                            @if (rider.scheduledTime() != null)
                                <span class="b3c-num">${rider.scheduledTime().toString()}</span> ·
                            @endif
                            ${rider.stopDescription() != null ? rider.stopDescription() : "Assigned stop"} · ${rider.daysLabel()}
                        </div>
                        <div class="trn-driver-chips">
                            @if (rider.handToHandRequired())
                                <span class="b3c-chip b3c-chip--warn">Hand-to-hand release</span>
                            @endif
                            @for (var flag : rider.accommodationFlags())
                                <span class="b3c-chip b3c-chip--info">${flag}</span>
                            @endfor
                            @for (var ha : rider.healthAlerts())
                                <span class="b3c-chip b3c-chip--alert">${ha.chipLabel()}</span>
                            @endfor
                        </div>
                        @if (rider.handToHandRequired() && !rider.authorizedPickups().isEmpty())
                            <div>
                                <strong>Authorized stop pickup:</strong>
                                @for (var c : rider.authorizedPickups())
                                    <span data-pii-blur="true">${c.name()}</span>
                                    @if (c.custodyRestricted())
                                        <span class="b3c-chip b3c-chip--alert">Do not release</span>
                                    @endif
                                @endfor
                            </div>
                        @endif
                    </article>
                @endfor
            @endif
        @endif
    </main>
</body>
</html>
