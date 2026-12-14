@param String current
@param boolean canViewTier3 = false
@param boolean canManageTier3 = false
@param boolean canCep = false
@param String section = "eligibility"
@param boolean canOperatePos = false
@param boolean canAccounts = false
@param boolean canVoidAdjust = false
@param boolean canMenus = false
@param boolean canClaims = false
@param boolean canSettings = false
@param boolean posEnabled = true
@if ("pivots".equals(section))
    @if (posEnabled && canOperatePos)
        @template.layout.pivot(label = "pos", href = "/cafeteria/pos", current = "pos".equals(current))
    @endif
    @if (posEnabled && (canAccounts || canOperatePos || canVoidAdjust))
        @template.layout.pivot(label = "accounts", href = "/cafeteria/accounts", current = "accounts".equals(current))
    @endif
    @if (posEnabled && (canMenus || canOperatePos))
        @template.layout.pivot(label = "classroom counts", href = "/cafeteria/classroom-counts", current = "classroom-counts".equals(current))
    @endif
    @if (canViewTier3 || canManageTier3 || canCep)
        @template.layout.pivot(label = "eligibility", href = "/cafeteria/eligibility", current = "eligibility".equals(current))
    @endif
    @if (posEnabled && canClaims)
        @template.layout.pivot(label = "claims", href = "/cafeteria/claims", current = "claims".equals(current))
    @endif
    @if (canSettings)
        @template.layout.pivot(label = "settings", href = "/cafeteria/settings", current = "settings".equals(current))
    @endif
@elseif ("accounts".equals(section))
    <nav class="caf-subnav" aria-label="Meal accounts and shifts sections">
        @if (canAccounts || canOperatePos || canVoidAdjust)
            <a class="app-button ${"accounts".equals(current) ? "app-button--main" : "app-button--standard"}" href="/cafeteria/accounts" aria-current="${"accounts".equals(current) ? "page" : null}">Accounts</a>
            <a class="app-button ${"shifts".equals(current) ? "app-button--main" : "app-button--standard"}" href="/cafeteria/shifts" aria-current="${"shifts".equals(current) ? "page" : null}">Shifts</a>
        @endif
        @if (canVoidAdjust || canAccounts)
            <a class="app-button ${"conflicts".equals(current) ? "app-button--main" : "app-button--standard"}" href="/cafeteria/accounts#conflicts" aria-current="${"conflicts".equals(current) ? "page" : null}">Sync conflicts</a>
        @endif
    </nav>
@else
    <nav class="caf-subnav" aria-label="Meal eligibility sections">
        @if (canViewTier3)
            <a class="app-button ${"desk".equals(current) ? "app-button--main" : "app-button--standard"}" href="/cafeteria/eligibility" aria-current="${"desk".equals(current) ? "page" : null}">Desk</a>
        @endif
        @if (canManageTier3)
            <a class="app-button ${"direct-cert".equals(current) ? "app-button--main" : "app-button--standard"}" href="/cafeteria/eligibility/direct-cert" aria-current="${"direct-cert".equals(current) ? "page" : null}">Direct cert</a>
        @endif
        @if (canViewTier3)
            <a class="app-button ${"applications".equals(current) ? "app-button--main" : "app-button--standard"}" href="/cafeteria/eligibility/applications" aria-current="${"applications".equals(current) ? "page" : null}">Applications</a>
            <a class="app-button ${"carryover".equals(current) ? "app-button--main" : "app-button--standard"}" href="/cafeteria/eligibility/carryover" aria-current="${"carryover".equals(current) ? "page" : null}">Carryover</a>
        @endif
        @if (canManageTier3)
            <a class="app-button ${"verification".equals(current) ? "app-button--main" : "app-button--standard"}" href="/cafeteria/eligibility/verification" aria-current="${"verification".equals(current) ? "page" : null}">Verification</a>
        @endif
        @if (canCep || canViewTier3)
            <a class="app-button ${"cep".equals(current) ? "app-button--main" : "app-button--standard"}" href="/cafeteria/eligibility/cep" aria-current="${"cep".equals(current) ? "page" : null}">CEP</a>
        @endif
    </nav>
@endif
