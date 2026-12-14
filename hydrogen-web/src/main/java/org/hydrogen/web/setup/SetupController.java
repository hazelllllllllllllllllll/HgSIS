package org.hydrogen.web.setup;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

/**
 * The first-run wizard: {@code GET /setup}, {@code POST /setup/test-db} and {@code POST /setup/initialize}.
 *
 * <p>It exists only when {@code hydrogen.setup.enabled=true}, and it is the one part of Hydrogen that works
 * before any district or user does. What stands in for sign-in is the {@link SetupTokenService} token, which
 * the person who installed the server reads from a file. The caller's address is deliberately not consulted:
 * a reverse proxy makes every caller look like loopback.
 *
 * <p>Every route answers in the same order, so a closed or half-open door tells a stranger nothing:
 * <ol>
 *   <li>setup already finished: {@code 404}, whatever else was sent;
 *   <li>a query string on a POST: {@code 400}, so the token can never end up in a URL or an access log;
 *   <li>no token, or the wrong one: {@code 403}, before anything is parsed or any database is contacted;
 *   <li>bad form values: {@code 400}; a database that refuses us: shown on the page.
 * </ol>
 *
 * <p>Finishing setup is permanent. If the migration fails the lock is not written, so the person can fix
 * the password and press the button again.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@ConditionalOnProperty(name = "hydrogen.setup.enabled", havingValue = "true")
@NonStudentEndpoint(reason = "First-run setup wizard")
public class SetupController {

    private static final Logger log = LoggerFactory.getLogger(SetupController.class);
    private static final String VIEW = "setup/index";

    private final SetupTokenService tokens;
    private final SetupDatabase database;

    @Autowired
    public SetupController(SetupTokenService tokens) {
        this(tokens, new SetupDatabase());
    }

    SetupController(SetupTokenService tokens, SetupDatabase database) {
        this.tokens = tokens;
        this.database = database;
    }

    @GetMapping("/setup")
    public String show(HttpServletResponse response, Model model) {
        requireOpen();
        harden(response);
        model.addAttribute("page", SetupPage.empty());
        return VIEW;
    }

    @PostMapping("/setup/test-db")
    public String testDatabase(
            @RequestParam Map<String, String> params,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        requireOpenAndAuthorized(request, params);
        harden(response);
        SetupPage page = pageFor(params);
        try {
            Forms forms = Forms.parse(params, false);
            List<String> lines = new ArrayList<>();
            boolean allConnected = true;
            for (SetupDatabase.Target target : forms.targets()) {
                SetupDatabase.Check check = database.check(target);
                if (check.connected()) {
                    lines.add("Connected to " + check.database() + ". Row versioning (RCSI): "
                            + (check.rowVersioningOn() ? "on" : "off, and Initialize will turn it on") + ".");
                } else {
                    allConnected = false;
                    lines.add("Could not connect to " + check.database() + ": " + check.message());
                }
            }
            model.addAttribute("page", page.with(allConnected ? "ok" : "error",
                    allConnected ? "The database answered" : "The database did not answer", lines));
            return VIEW;
        } catch (IllegalArgumentException e) {
            return badInput(page, e, response, model);
        }
    }

    @PostMapping("/setup/initialize")
    public String initialize(
            @RequestParam Map<String, String> params,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        requireOpenAndAuthorized(request, params);
        harden(response);
        SetupPage page = pageFor(params);
        Forms forms;
        try {
            forms = Forms.parse(params, true);
        } catch (IllegalArgumentException e) {
            return badInput(page, e, response, model);
        }
        if (!tokens.beginInitialize()) {
            // Locked in the instant since the check above, or another press is already running.
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        boolean done = false;
        try {
            if (forms.multi()) {
                database.initializeMulti(forms.targets().get(0), forms.targets().get(1));
            } else {
                database.initializeSingle(forms.slug(), forms.targets().get(0));
            }
            done = true;
        } catch (RuntimeException e) {
            String reason = SetupDatabase.oneLine(e);
            log.warn("First-run setup did not finish: {}", reason);
            response.setStatus(422);
            model.addAttribute("page", page.with("error", "Setup did not finish",
                    List.of(reason, "Nothing is locked. Fix the problem and press Initialize again.")));
            return VIEW;
        } finally {
            tokens.finishInitialize(done);
        }
        log.info("First-run setup finished in {} mode; /setup is now closed.", forms.multi() ? "multi" : "single");
        model.addAttribute("page", page.with("ok", "Setup is complete", finishedLines(forms)));
        return VIEW;
    }

    private List<String> finishedLines(Forms forms) {
        List<String> lines = new ArrayList<>();
        for (SetupDatabase.Target target : forms.targets()) {
            SetupDatabase.Check check = database.check(target);
            lines.add(target.database() + " is migrated. Row versioning (RCSI): "
                    + (check.connected() ? (check.rowVersioningOn() ? "on" : "off") : "could not be read") + ".");
        }
        lines.add("This page is now closed for good, and the setup token is deleted.");
        lines.add("Next, put these in the server's configuration and restart it:");
        if (forms.multi()) {
            lines.add("hydrogen.tenancy.mode=multi");
            lines.add("hydrogen.tenancy.multi.control.jdbc-url=" + forms.targets().get(0).jdbcUrl());
            lines.add("hydrogen.tenancy.multi.ops.jdbc-url=" + forms.targets().get(1).jdbcUrl());
        } else {
            lines.add("hydrogen.tenancy.mode=single");
            lines.add("hydrogen.tenancy.single.slug=" + forms.slug());
            lines.add("hydrogen.tenancy.single.jdbc-url=" + forms.targets().get(0).jdbcUrl());
        }
        if (forms.targets().get(0).integratedSecurity()) {
            lines.add("The running service connects with integrated security (its service account or gMSA); "
                    + "grant that account least-privilege access before restarting.");
        } else {
            lines.add("Give the running service its own limited SQL Server login, not the one you just used. "
                    + "Passwords are never shown here.");
        }
        return lines;
    }

    private String badInput(SetupPage page, IllegalArgumentException problem, HttpServletResponse response, Model model) {
        response.setStatus(HttpStatus.BAD_REQUEST.value());
        model.addAttribute("page", page.with("error", "Check the form", List.of(problem.getMessage())));
        return VIEW;
    }

    /** Locked: 404, the same as a server where setup was never switched on. */
    private void requireOpen() {
        if (tokens.isLocked()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    private void requireOpenAndAuthorized(HttpServletRequest request, Map<String, String> params) {
        requireOpen();
        if (request.getQueryString() != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Send the form in the body of the request, not the address.");
        }
        if (!tokens.matches(params.get("token"))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }

    /** The page as the person typed it: every field but the token and the password. */
    private static SetupPage pageFor(Map<String, String> params) {
        SetupPage.Form form = new SetupPage.Form(
                "multi".equals(params.get("mode")) ? "multi" : "single",
                clean(params.get("host")),
                clean(params.get("port")),
                clean(params.get("database")),
                clean(params.get("opsDatabase")),
                clean(params.get("username")),
                clean(params.get("slug")),
                isTrue(params.get("trustServerCertificate")),
                isTrue(params.get("integratedSecurity")));
        return new SetupPage(form, null, "", List.of());
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }

    private static boolean isTrue(String value) {
        return "true".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value);
    }

    private static void harden(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Pragma", "no-cache");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
    }

    /** The validated form: which mode, and the database(s) to open. */
    private record Forms(boolean multi, String slug, List<SetupDatabase.Target> targets) {

        static Forms parse(Map<String, String> params, boolean needSlug) {
            String mode = clean(params.get("mode"));
            if (!mode.equals("single") && !mode.equals("multi")) {
                throw new IllegalArgumentException("Choose one district (single) or many districts (multi).");
            }
            int port;
            try {
                port = Integer.parseInt(clean(params.get("port")));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("The port must be a number from 1 to 65535.");
            }
            String host = clean(params.get("host"));
            String user = clean(params.get("username"));
            String password = params.get("password");
            boolean trust = isTrue(params.get("trustServerCertificate"));
            boolean integrated = isTrue(params.get("integratedSecurity"));
            SetupDatabase.Target first =
                    new SetupDatabase.Target(host, port, clean(params.get("database")), user, password, trust, integrated);
            if (mode.equals("multi")) {
                SetupDatabase.Target ops =
                        new SetupDatabase.Target(host, port, clean(params.get("opsDatabase")), user, password, trust, integrated);
                return new Forms(true, null, List.of(first, ops));
            }
            String slug = clean(params.get("slug"));
            if (needSlug) {
                first.asDistrict(slug); // the district slug rules live in TenantDescriptor; fail here, before any lock
            }
            return new Forms(false, slug, List.of(first));
        }
    }
}
