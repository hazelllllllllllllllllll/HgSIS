package org.hydrogen.domain.conferences;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;
import org.hydrogen.domain.conferences.ConferenceModels.BookingView;

/**
 * RFC 5545 iCalendar ({@code .ics}) exporter for individual conference bookings and combined family itineraries.
 *
 * <p>Produces standards-compliant {@code BEGIN:VCALENDAR} / {@code VEVENT} payloads with UTC {@code DTSTART} /
 * {@code DTEND}, proper RFC 5545 text escaping, 75-octet UTF-8 line folding, and {@code CRLF} line endings.
 */
public final class ConferenceIcsExporter {

    public static final String MEDIA_TYPE = "text/calendar; charset=utf-8";
    public static final String PRODID = "-//Hydrogen SIS//Parent-Teacher Conferences//EN";

    private static final String CRLF = "\r\n";
    private static final int MAX_LINE_OCTETS = 75;
    private static final DateTimeFormatter UTC_ICS_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private final Clock clock;

    public ConferenceIcsExporter() {
        this(Clock.systemUTC());
    }

    public ConferenceIcsExporter(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Builds an RFC 5545 {@code .ics} payload containing a single conference booking event. */
    public String exportBooking(BookingView booking) {
        Objects.requireNonNull(booking, "booking");
        return exportFamilyItinerary(List.of(booking), "Parent-Teacher Conference");
    }

    /** Builds an RFC 5545 {@code .ics} payload containing a combined family conference itinerary. */
    public String exportFamilyItinerary(List<BookingView> bookings) {
        return exportFamilyItinerary(bookings, "Parent-Teacher Conferences");
    }

    /** Builds an RFC 5545 {@code .ics} payload containing all supplied bookings under a custom calendar name. */
    public String exportFamilyItinerary(List<BookingView> bookings, String calendarName) {
        Objects.requireNonNull(bookings, "bookings");
        String effectiveName = calendarName == null || calendarName.isBlank()
                ? "Parent-Teacher Conferences"
                : calendarName.trim();
        Instant dtStamp = clock.instant();

        StringBuilder sb = new StringBuilder();
        appendFoldedLine(sb, "BEGIN:VCALENDAR");
        appendFoldedLine(sb, "VERSION:2.0");
        appendFoldedLine(sb, "PRODID:" + PRODID);
        appendFoldedLine(sb, "CALSCALE:GREGORIAN");
        appendFoldedLine(sb, "METHOD:PUBLISH");
        appendFoldedLine(sb, "X-WR-CALNAME:" + escapeText(effectiveName));

        for (BookingView booking : bookings) {
            if (booking == null) {
                continue;
            }
            appendEvent(sb, booking, dtStamp);
        }

        appendFoldedLine(sb, "END:VCALENDAR");
        return sb.toString();
    }

    private static void appendEvent(StringBuilder sb, BookingView booking, Instant dtStamp) {
        appendFoldedLine(sb, "BEGIN:VEVENT");
        appendFoldedLine(sb, "UID:conference-booking-" + booking.id() + "@hydrogen-sis.local");
        appendFoldedLine(sb, "DTSTAMP:" + formatUtc(dtStamp));
        appendFoldedLine(sb, "DTSTART:" + formatUtc(booking.startsAt()));
        appendFoldedLine(sb, "DTEND:" + formatUtc(booking.endsAt()));
        appendFoldedLine(sb, "SUMMARY:" + escapeText(buildSummary(booking)));

        String location = buildLocation(booking);
        if (location != null && !location.isBlank()) {
            appendFoldedLine(sb, "LOCATION:" + escapeText(location));
        }

        appendFoldedLine(sb, "DESCRIPTION:" + escapeText(buildDescription(booking)));

        if ("virtual".equals(booking.meetingMode())
                && booking.virtualMeetingUrl() != null
                && !booking.virtualMeetingUrl().isBlank()) {
            appendFoldedLine(sb, "URL:" + sanitizeUriLine(booking.virtualMeetingUrl()));
        }

        appendFoldedLine(sb, "STATUS:" + ("cancelled".equals(booking.status()) ? "CANCELLED" : "CONFIRMED"));
        appendFoldedLine(sb, "END:VEVENT");
    }

    private static String buildSummary(BookingView booking) {
        String student = booking.studentName() == null || booking.studentName().isBlank()
                ? "Student"
                : booking.studentName().trim();
        String teacher = booking.teacherName() == null || booking.teacherName().isBlank()
                ? "Teacher"
                : booking.teacherName().trim();
        return "Conference: " + student + " with " + teacher;
    }

    private static String buildLocation(BookingView booking) {
        if ("virtual".equals(booking.meetingMode())) {
            if (booking.virtualMeetingUrl() != null && !booking.virtualMeetingUrl().isBlank()) {
                return "Virtual Conference (" + booking.virtualMeetingUrl().trim() + ")";
            }
            return "Virtual Conference";
        }
        StringBuilder loc = new StringBuilder();
        if (booking.schoolName() != null && !booking.schoolName().isBlank()) {
            loc.append(booking.schoolName().trim());
        }
        if (booking.locationLabel() != null && !booking.locationLabel().isBlank()) {
            if (!loc.isEmpty()) {
                loc.append(" - ");
            }
            loc.append(booking.locationLabel().trim());
        }
        return loc.toString();
    }

    private static String buildDescription(BookingView booking) {
        StringBuilder desc = new StringBuilder();
        if (booking.eventTitle() != null && !booking.eventTitle().isBlank()) {
            desc.append("Event: ").append(booking.eventTitle().trim()).append('\n');
        }
        if (booking.schoolName() != null && !booking.schoolName().isBlank()) {
            desc.append("School: ").append(booking.schoolName().trim()).append('\n');
        }
        if (booking.studentName() != null && !booking.studentName().isBlank()) {
            desc.append("Student: ").append(booking.studentName().trim()).append('\n');
        }
        if (booking.teacherName() != null && !booking.teacherName().isBlank()) {
            desc.append("Teacher: ").append(booking.teacherName().trim()).append('\n');
        }
        desc.append("Mode: ").append("virtual".equals(booking.meetingMode()) ? "Virtual" : "In Person");
        if ("virtual".equals(booking.meetingMode())
                && booking.virtualMeetingUrl() != null
                && !booking.virtualMeetingUrl().isBlank()) {
            desc.append('\n').append("Meeting Link: ").append(booking.virtualMeetingUrl().trim());
        } else if (booking.locationLabel() != null && !booking.locationLabel().isBlank()) {
            desc.append('\n').append("Room: ").append(booking.locationLabel().trim());
        }
        if (booking.interpreterNeeded()) {
            desc.append('\n').append("Interpreter Requested");
            if (booking.interpreterLanguage() != null && !booking.interpreterLanguage().isBlank()) {
                desc.append(" (").append(booking.interpreterLanguage().trim()).append(')');
            }
        }
        return desc.toString();
    }

    static String formatUtc(Instant instant) {
        Objects.requireNonNull(instant, "instant");
        return UTC_ICS_FORMAT.format(instant);
    }

    /** Escapes RFC 5545 TEXT values ({@code \}, {@code ;}, {@code ,}, and line breaks). */
    static String escapeText(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder out = new StringBuilder(normalized.length() + 16);
        for (int i = 0; i < normalized.length(); i++) {
            char ch = normalized.charAt(i);
            switch (ch) {
                case '\\' -> out.append("\\\\");
                case ';' -> out.append("\\;");
                case ',' -> out.append("\\,");
                case '\n' -> out.append("\\n");
                default -> out.append(ch);
            }
        }
        return out.toString();
    }

    private static String sanitizeUriLine(String raw) {
        return raw.replace("\r", "").replace("\n", "").trim();
    }

    /** Folds a content line at 75 UTF-8 octets per RFC 5545 section 3.1 without splitting multi-byte chars. */
    static void appendFoldedLine(StringBuilder sb, String line) {
        int octetsOnLine = 0;
        int i = 0;
        while (i < line.length()) {
            int codePoint = line.codePointAt(i);
            int charCount = Character.charCount(codePoint);
            String chunk = line.substring(i, i + charCount);
            int chunkOctets = chunk.getBytes(StandardCharsets.UTF_8).length;
            if (octetsOnLine + chunkOctets > MAX_LINE_OCTETS && octetsOnLine > 0) {
                sb.append(CRLF).append(' ');
                octetsOnLine = 1;
            }
            sb.append(chunk);
            octetsOnLine += chunkOctets;
            i += charCount;
        }
        sb.append(CRLF);
    }
}
