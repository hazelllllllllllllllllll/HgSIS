@import org.hydrogen.web.staff.StaffPageModels.PortalInvitationsPrintPage
@param PortalInvitationsPrintPage page
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="robots" content="noindex, nofollow">
    <title>Guardian Portal Invitation Letters · Hydrogen SIS</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/staff_admin.css">
</head>
<body class="stf-print-body${page.privacyBlurred() ? " is-privacy-blurred" : ""}">
<div class="stf-print-toolbar">
    <div class="stf-print-toolbar__group">
        <a class="app-button app-button--standard" href="/portals/invitations">@template.layout.icon(name = "arrow_back")Back to invitations</a>
        <span class="b3c-quiet">Use your browser print menu (Ctrl+P) to print or save as PDF. Each letter starts on a new page.</span>
    </div>
    @if (!page.letters().isEmpty())
        <form method="post" action="/portals/invitations/print/clear" class="stf-inline-form">
            @template.layout.csrf()
            <button type="submit" class="app-button app-button--danger">Clear print batch</button>
        </form>
    @endif
</div>

<main>
    @if (page.letters().isEmpty())
        <article class="stf-letter">
            <div class="stf-letter__head">
                <h1>No active print batch</h1>
                <div class="stf-letter__meta">${page.districtName()}</div>
            </div>
            <p>There are no freshly generated activation codes waiting to print in this session. Generate a new printable letter batch from Guardian Portal Invitations to create a packet.</p>
            <p><a class="app-button app-button--standard" href="/portals/invitations">Return to guardian portal invitations</a></p>
        </article>
    @else
        @for (var letter : page.letters())
            <article class="stf-letter">
                <div class="stf-letter__head">
                    <div>
                        <h1>${letter.districtName()}</h1>
                        <div>${letter.schoolName()}</div>
                    </div>
                    <div class="stf-letter__meta">
                        <div>Parent Portal activation letter</div>
                        <div class="b3c-num">${letter.generatedOnText()}</div>
                    </div>
                </div>

                <p data-pii-blur>Dear <strong>${letter.guardianName()}</strong>,</p>
                <p>You are invited to activate your Parent Portal account for <strong data-pii-blur>${letter.studentDisplayName()}</strong> (Student ID <span class="b3c-num" data-pii-blur>${letter.studentSisId()}</span>, Grade <span class="b3c-num">${letter.gradeLevelOrDash()}</span>) at ${letter.schoolName()}.</p>

                <div class="stf-letter__codebox">
                    <div><strong>Activation website:</strong> <code class="app-code">${letter.activationUrl()}</code></div>
                    <div><strong>Your personal activation code:</strong></div>
                    <code class="app-code stf-letter__code" data-pii-blur>${letter.plainCode()}</code>
                    <div><strong>Email address on file:</strong> <span data-pii-blur>${letter.emailOnFileOrPrompt()}</span></div>
                    <div><strong>Code expires:</strong> <span class="b3c-num">${letter.expiresOnText()}</span></div>
                </div>

                <ol class="stf-letter__steps">
                    <li>Open <code class="app-code">${letter.activationUrl()}</code> on any phone, tablet, or computer.</li>
                    <li>Enter your personal activation code, your student's date of birth, and your email address.</li>
                    <li>Sign in to Parent Portal using a six-digit email sign-in code or a passkey.</li>
                </ol>

                <div class="stf-letter__foot">
                    Need assistance? Contact ${letter.schoolName()} front desk. This notice contains confidential family onboarding details protected under FERPA.
                </div>
            </article>
        @endfor
    @endif
</main>
</body>
</html>
