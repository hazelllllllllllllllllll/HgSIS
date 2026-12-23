@import org.hydrogen.domain.lockers.LockerParkingModels.StudentLockerSummary
@import org.hydrogen.domain.lockers.LockerParkingModels.StudentParkingPermitSummary
@import org.hydrogen.domain.lockers.LockerParkingModels.StudentProfileLockerParkingSummary
@param StudentProfileLockerParkingSummary summary = null
<%-- Read-only current school-year Locker & Parking Permit card for Student Profile (/students/{id}/record).
     Never displays staff notes, out-of-service reasons, or combination history. --%>
@if (summary != null && summary.hasContent())
    !{StudentLockerSummary locker = summary.canViewLocker() ? summary.locker() : null;
      StudentParkingPermitSummary permit = summary.canViewParking() ? summary.parkingPermit() : null;}
    @if (locker != null || permit != null)
        <section class="app-flat-box app-flat-box--wide" aria-labelledby="student-locker-parking-title">
            <h2 class="app-flat-box__title" id="student-locker-parking-title">Locker &amp; Parking Permit</h2>
            @if (locker != null)
                <dl class="sis-kv">
                    <dt>Locker number</dt>
                    <dd class="b3c-num">${locker.lockerNumber()}</dd>
                    <dt>Building &amp; hallway</dt>
                    <dd>${locker.building()}${locker.hallway() != null && !locker.hallway().isBlank() ? " · " + locker.hallway() : ""}</dd>
                    <dt>Active combination</dt>
                    <dd class="b3c-num"><span data-pii-blur>${locker.currentCombination() != null && !locker.currentCombination().isBlank() ? locker.currentCombination() : "Not set"}</span></dd>
                    @if (locker.schoolName() != null && !locker.schoolName().isBlank())
                        <dt>School</dt>
                        <dd>${locker.schoolName()}</dd>
                    @endif
                </dl>
            @endif
            @if (permit != null)
                !{String rawStatus = permit.status() == null ? "" : permit.status().trim();
                  String statusLabel = "active".equalsIgnoreCase(rawStatus) ? "Active"
                          : ("revoked".equalsIgnoreCase(rawStatus) ? "Revoked"
                          : ("expired".equalsIgnoreCase(rawStatus) ? "Expired"
                          : (rawStatus.isEmpty() ? "Active" : rawStatus)));
                  String statusChip = "active".equalsIgnoreCase(rawStatus) ? "b3c-chip--ok"
                          : ("revoked".equalsIgnoreCase(rawStatus) ? "b3c-chip--alert" : "b3c-chip--warn");}
                <dl class="sis-kv">
                    <dt>Parking permit</dt>
                    <dd><span class="b3c-num">${permit.permitNumber()}</span> · <span class="b3c-chip ${statusChip}">${statusLabel}</span></dd>
                    <dt>Lot</dt>
                    <dd>${permit.lotName()}${permit.lotCode() != null && !permit.lotCode().isBlank() ? " (" + permit.lotCode() + ")" : ""}</dd>
                    <dt>License plate</dt>
                    <dd class="b3c-num"><span data-pii-blur>${permit.licensePlate()}</span></dd>
                    <dt>Vehicle</dt>
                    <dd>${permit.vehicleSummary() != null && !permit.vehicleSummary().isBlank() ? permit.vehicleSummary() : "On file"}</dd>
                </dl>
            @endif
        </section>
    @endif
@endif
