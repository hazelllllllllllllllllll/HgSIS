/* Front Desk Fee Cashier: selected-total recomputation, change due, and tender panel visibility. */
(function () {
    'use strict';

    if (window.__hydrogenBound_feesDesk) {
        if (typeof window.__hydrogenInit_feesDesk === 'function') {
            window.__hydrogenInit_feesDesk();
        }
        return;
    }
    window.__hydrogenBound_feesDesk = true;

    function initFeeDesk() {
        var totalEl = document.getElementById('fee-selected-total');
        var cashEl = document.getElementById('fee-cash-tendered');
        var changeEl = document.getElementById('fee-change-due');
        var btnEl = document.getElementById('fee-collect-btn');
        var feeInputs = document.querySelectorAll('[data-fee-ob-check], [data-fee-ob-amt]');
        var methodRadios = document.querySelectorAll('[data-fee-method]');
        if (!totalEl && !cashEl && !changeEl && !btnEl && feeInputs.length === 0 && methodRadios.length === 0) {
            return;
        }

        function recompute() {
            var sum = 0;
            document.querySelectorAll('[data-fee-ob-check]').forEach(function (chk) {
                if (chk.checked) {
                    var inp = document.getElementById('amt-' + chk.getAttribute('data-fee-ob-id'));
                    var v = inp ? parseFloat(inp.value) : 0;
                    if (!isNaN(v) && v > 0) {
                        sum += v;
                    }
                }
            });
            var txt = '$' + sum.toFixed(2);
            if (totalEl) {
                totalEl.textContent = txt;
            }
            if (btnEl) {
                btnEl.textContent = 'Collect ' + txt + ' and print';
            }
            if (cashEl && changeEl) {
                var tendered = parseFloat(cashEl.value);
                var chg = (!isNaN(tendered) && tendered > sum) ? (tendered - sum) : 0;
                changeEl.textContent = '$' + chg.toFixed(2);
            }
        }

        function syncPanels() {
            var sel = document.querySelector('[data-fee-method]:checked');
            var mode = sel ? sel.value : 'cash';
            document.querySelectorAll('[data-fee-panel]').forEach(function (panel) {
                var kind = panel.getAttribute('data-fee-panel');
                var show = (kind === mode)
                    || (mode === 'split' && (kind === 'check' || kind === 'card_terminal' || kind === 'cash' || kind === 'split'));
                panel.hidden = !show;
            });
        }

        feeInputs.forEach(function (el) {
            if (el.getAttribute('data-fee-desk-bound') === '1') {
                return;
            }
            el.setAttribute('data-fee-desk-bound', '1');
            el.addEventListener('input', recompute);
            el.addEventListener('change', recompute);
        });
        if (cashEl && cashEl.getAttribute('data-fee-desk-bound') !== '1') {
            cashEl.setAttribute('data-fee-desk-bound', '1');
            cashEl.addEventListener('input', recompute);
        }
        methodRadios.forEach(function (radio) {
            if (radio.getAttribute('data-fee-desk-bound') === '1') {
                return;
            }
            radio.setAttribute('data-fee-desk-bound', '1');
            radio.addEventListener('change', syncPanels);
        });
        syncPanels();
    }

    window.__hydrogenInit_feesDesk = initFeeDesk;
    document.addEventListener('hydrogen:load', initFeeDesk);

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', initFeeDesk);
    } else {
        initFeeDesk();
    }
})();
