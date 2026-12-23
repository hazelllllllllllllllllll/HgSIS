@import org.hydrogen.domain.lockers.LockerParkingModels.PortalLockerParkingSummary
@import org.hydrogen.domain.lockers.LockerParkingModels.StudentLockerSummary
@import org.hydrogen.domain.lockers.LockerParkingModels.StudentParkingPermitSummary
@param PortalLockerParkingSummary summary = null
<%-- Read-only Family and Student Portal Locker & Parking Permit card.
     Respects PortalAccessService and FERPA Age-18 consent; never displays staff notes or combination history. --%>
@if (summary != null && summary.hasContent())
    !{StudentLockerSummary locker = summary.locker();
      StudentParkingPermitSummary permit = summary.parkingPermit();}
    <section class="b3c-box b3c-box--flush" aria-labelledby="portal-locker-parking-title">
        <div class="b3c-box__head">
            <h2 class="b3c-box__title" id="portal-locker-parking-title">@template.layout.icon(name = "lock")Locker &amp; Parking Permit</h2>
            <span class="b3c-box__meta">Current school year</span>
        </div>

        @if (locker != null)
            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Assigned school locker">
                <table class="b3c-table-wide pt-stack">
                    <caption class="b3c-sr-only">Assigned school locker</caption>
                    <thead>
                        <tr>
                            <th scope="col">Locker</th>
                            <th scope="col">Building</th>
                            <th scope="col">Hallway</th>
                            <th scope="col">Combination</th>
                        </tr>
                    </thead>
                    <tbody>
                        <tr>
                            <td class="b3c-num" data-label="Locker"><strong>${locker.lockerNumber()}</strong></td>
                            <td data-label="Building">${locker.building()}</td>
                            <td data-label="Hallway">${locker.hallway() != null && !locker.hallway().isBlank() ? locker.hallway() : "—"}</td>
                            <td class="b3c-num" data-label="Combination"><span data-pii-blur>${locker.currentCombination() != null && !locker.currentCombination().isBlank() ? locker.currentCombination() : "Not set"}</span></td>
                        </tr>
                    </tbody>
                </table>
            </div>
        @endif

        @if (permit != null)
            !{String rawStatus = permit.status() == null ? "" : permit.status().trim();
              String statusLabel = "active".equalsIgnoreCase(rawStatus) ? "Active"
                      : ("revoked".equalsIgnoreCase(rawStatus) ? "Revoked"
                      : ("expired".equalsIgnoreCase(rawStatus) ? "Expired"
                      : (rawStatus.isEmpty() ? "Active" : rawStatus)));
              String statusChip = "active".equalsIgnoreCase(rawStatus) ? "b3c-chip--ok"
                      : ("revoked".equalsIgnoreCase(rawStatus) ? "b3c-chip--alert" : "b3c-chip--warn");}
            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Assigned student parking permit">
                <table class="b3c-table-wide pt-stack">
                    <caption class="b3c-sr-only">Assigned student parking permit</caption>
                    <thead>
                        <tr>
                            <th scope="col">Permit</th>
                            <th scope="col">Parking lot</th>
                            <th scope="col">License plate</th>
                            <th scope="col">Vehicle</th>
                            <th scope="col">Status</th>
                        </tr>
                    </thead>
                    <tbody>
                        <tr>
                            <td class="b3c-num" data-label="Permit"><strong>${permit.permitNumber()}</strong></td>
                            <td data-label="Parking lot">${permit.lotName()}${permit.lotCode() != null && !permit.lotCode().isBlank() ? " (" + permit.lotCode() + ")" : ""}</td>
                            <td class="b3c-num" data-label="License plate"><span data-pii-blur>${permit.licensePlate()}</span></td>
                            <td data-label="Vehicle">${permit.vehicleSummary() != null && !permit.vehicleSummary().isBlank() ? permit.vehicleSummary() : "On file"}</td>
                            <td data-label="Status"><span class="b3c-chip ${statusChip}">${statusLabel}</span></td>
                        </tr>
                    </tbody>
                </table>
            </div>
        @endif
    </section>
@endif
