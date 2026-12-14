@import org.hydrogen.domain.visitors.VisitorModels.VisitorRow
@param String districtName
@param VisitorRow visitor
@param String printedAt
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>Visitor badge · Hydrogen SIS</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/visitors.css">
</head>
<body class="vis-badge-body">
<main class="vis-badge-sheet">
    <div class="vis-badge-actions">
        <a class="app-button app-button--standard" href="/visitors">Back to Front Desk</a>
        <span class="b3c-quiet">Print this page with your browser's print command (Ctrl+P).</span>
    </div>
    <article class="vis-badge" aria-label="Visitor badge">
        <header class="vis-badge__band">
            <span class="vis-badge__kind">VISITOR</span>
            <span class="vis-badge__type">${visitor.typeLabel()}</span>
        </header>
        <div class="vis-badge__body">
            <h1 class="vis-badge__name" data-pii-blur="true">${visitor.firstName()} ${visitor.lastName()}</h1>
            @if (visitor.organization() != null)
                <p class="vis-badge__line" data-pii-blur="true">${visitor.organization()}</p>
            @endif
            <p class="vis-badge__line">
                <span class="vis-badge__label">Destination</span>
                ${visitor.destination() != null ? visitor.destination() : "Front Desk"}
            </p>
            @if (visitor.hostStaffName() != null)
                <p class="vis-badge__line">
                    <span class="vis-badge__label">Host</span>
                    ${visitor.hostStaffName()}
                </p>
            @endif
            <p class="vis-badge__line">
                <span class="vis-badge__label">Signed in</span>
                <span class="b3c-num">${visitor.checkedInStamp()}</span>
            </p>
            <p class="vis-badge__line">
                <span class="vis-badge__label">School</span>
                ${visitor.schoolName()}
            </p>
        </div>
        <footer class="vis-badge__code">
            <span class="vis-badge__label">Badge</span>
            <strong class="b3c-num">${visitor.badgeCode()}</strong>
        </footer>
        <p class="vis-badge__foot">${districtName} · Printed <span class="b3c-num">${printedAt}</span> · Return this badge at the Front Desk when you leave.</p>
    </article>
</main>
</body>
</html>
