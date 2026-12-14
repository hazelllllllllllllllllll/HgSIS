package org.hydrogen.web.setup;

import java.util.List;

/**
 * What {@code setup/index.jte} shows: the form as the person last filled it (never the token or the
 * password, which are always typed again) and, after a button press, what happened.
 *
 * @param outcome {@code null} before anything was pressed, then {@code ok} or {@code error}
 * @param title headline of the result box
 * @param lines the result, one fact per line
 */
public record SetupPage(Form form, String outcome, String title, List<String> lines) {

    /** The non-secret form fields. */
    public record Form(
            String mode,
            String host,
            String port,
            String database,
            String opsDatabase,
            String username,
            String slug,
            boolean trustServerCertificate,
            boolean integratedSecurity) {

        static Form blank() {
            return new Form("single", "", "1433", "", "", "", "", false, false);
        }

        public boolean isMulti() {
            return "multi".equals(mode);
        }
    }

    static SetupPage empty() {
        return new SetupPage(Form.blank(), null, "", List.of());
    }

    SetupPage with(String outcome, String title, List<String> lines) {
        return new SetupPage(form, outcome, title, List.copyOf(lines));
    }

    public boolean hasResult() {
        return outcome != null;
    }

    public boolean isOk() {
        return "ok".equals(outcome);
    }
}
