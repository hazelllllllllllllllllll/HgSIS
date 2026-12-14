@param String current
@param boolean canViewTier3
@param boolean canManageTier3
@param boolean canCep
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
