package org.hydrogen.cepi.mi.xml;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Objects;

/**
 * Deterministic UTF-8 XML 1.0 writer for Michigan CEPI submissions.
 * Every text value and attribute value passes through {@link CepiXmlEscaper#escape(String)}.
 */
public final class CepiXmlWriter {

    private static final String XML_DECLARATION = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n";
    private final StringBuilder sb = new StringBuilder(2048);
    private int indent = 0;

    public CepiXmlWriter() {
        sb.append(XML_DECLARATION);
    }

    public CepiXmlWriter openTag(String name, String... attrPairs) {
        Objects.requireNonNull(name, "name");
        if (attrPairs.length % 2 != 0) {
            throw new IllegalArgumentException("Attribute pairs must be key/value pairs.");
        }
        appendIndent();
        sb.append('<').append(name);
        for (int i = 0; i < attrPairs.length; i += 2) {
            String key = Objects.requireNonNull(attrPairs[i], "attribute key");
            String val = attrPairs[i + 1];
            if (val != null) {
                sb.append(' ').append(key).append("=\"").append(CepiXmlEscaper.escape(val)).append('"');
            }
        }
        sb.append(">\n");
        indent++;
        return this;
    }

    public CepiXmlWriter closeTag(String name) {
        Objects.requireNonNull(name, "name");
        if (indent <= 0) {
            throw new IllegalStateException("Unbalanced closeTag for <" + name + ">");
        }
        indent--;
        appendIndent();
        sb.append("</").append(name).append(">\n");
        return this;
    }

    public CepiXmlWriter element(String name, String value) {
        Objects.requireNonNull(name, "name");
        appendIndent();
        sb.append('<').append(name).append('>')
                .append(CepiXmlEscaper.escape(value == null ? "" : value))
                .append("</").append(name).append(">\n");
        return this;
    }

    public CepiXmlWriter optionalElement(String name, String value) {
        if (value != null && !value.isBlank()) {
            element(name, value);
        }
        return this;
    }

    public CepiXmlWriter dateElement(String name, LocalDate date) {
        if (date != null) {
            element(name, DateTimeFormatter.ISO_LOCAL_DATE.format(date));
        }
        return this;
    }

    public CepiXmlWriter decimalElement(String name, BigDecimal value, int minScale) {
        if (value != null) {
            element(name, CepiXmlEscaper.formatDecimal(value, minScale));
        }
        return this;
    }

    public CepiXmlWriter booleanElement(String name, boolean value) {
        return element(name, Boolean.toString(value));
    }

    public String toXml() {
        if (indent != 0) {
            throw new IllegalStateException("XML document has " + indent + " unclosed tag(s).");
        }
        return sb.toString();
    }

    public byte[] toUtf8Bytes() {
        return toXml().getBytes(StandardCharsets.UTF_8);
    }

    private void appendIndent() {
        for (int i = 0; i < indent; i++) {
            sb.append("  ");
        }
    }
}
