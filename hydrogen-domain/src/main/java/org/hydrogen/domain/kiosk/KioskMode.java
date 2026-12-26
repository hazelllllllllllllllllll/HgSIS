package org.hydrogen.domain.kiosk;

import java.util.Locale;
import java.util.Optional;

/** Supported dedicated kiosk station modes. */
public enum KioskMode {
    VISITORS("visitors", "Visitor Check-In", "Lobby visitor sign-in, badge code, and sign-out", "badge", "/kiosk/visitors"),
    HALL_PASS("hall_pass", "Hall Pass Kiosk", "Classroom or hallway tablet for issuing and returning hall passes", "timer", "/kiosk/hall-pass"),
    DISMISSAL("dismissal", "Daily Dismissal Board", "Live hallway and car-line dismissal status board", "route", "/kiosk/dismissal"),
    SUB_PASS("sub_pass", "Substitute Day-Pass", "Front-office substitute check-in using a 1-day access code", "supervisor_account", "/kiosk/sub-pass"),
    CAFETERIA_POS("cafeteria_pos", "Cafeteria POS", "Touch-friendly lunch-line point-of-sale register", "shopping_bag", "/kiosk/pos"),
    ASSETS_SCAN("assets_scan", "Device Barcode Scan", "IT and library barcode station for device checkout and returns", "devices", "/kiosk/assets-scan"),
    TV_SIGNAGE("tv_signage", "Hallway TV Signage", "16:9 hallway and lobby display running live SIS widgets and custom slide decks", "tv", "/kiosk/signage");

    private final String key;
    private final String label;
    private final String description;
    private final String icon;
    private final String kioskPath;

    KioskMode(String key, String label, String description, String icon, String kioskPath) {
        this.key = key;
        this.label = label;
        this.description = description;
        this.icon = icon;
        this.kioskPath = kioskPath;
    }

    public String key() {
        return key;
    }

    public String label() {
        return label;
    }

    public String description() {
        return description;
    }

    public String icon() {
        return icon;
    }

    public String kioskPath() {
        return kioskPath;
    }

    public static Optional<KioskMode> fromKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (KioskMode mode : values()) {
            if (mode.key.equals(normalized)) {
                return Optional.of(mode);
            }
        }
        return Optional.empty();
    }
}
