package org.hydrogen.domain.documents;

import static org.hydrogen.domain.documents.StudentDocumentModels.EVENT_PROMOTE;
import static org.hydrogen.domain.documents.StudentDocumentModels.VALID_LINKED_ENTITY_KINDS;
import static org.hydrogen.domain.documents.StudentDocumentService.SELECT_DOCUMENT_COLUMNS;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentAccessDeniedException;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentCategory;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentSummary;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Cross-module document query and pre-enrollment promotion service ({@code V082}).
 *
 * <p>Enables Pre-Enrollment packets, Health (immunizations, waivers, sports physicals), Special Education
 * (IEP/504 support plans), and Guardians (custody court orders) to surface tier-gated linked documents and
 * atomically promote pre-enrollment packet uploads onto the newly created student record.
 */
@Service
public class StudentDocumentLinkService {

    private final StudentDocumentAccessService accessService;

    @Autowired
    public StudentDocumentLinkService(StudentDocumentAccessService accessService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
    }

    /**
     * Lists active documents attached to pre-enrollment packet {@code packetId}, filtered strictly by
     * {@link StudentDocumentAccessService#canViewDocument}.
     */
    public List<DocumentSummary> listForPacket(DataSource ds, long actorUserId, long packetId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || packetId <= 0) {
            return List.of();
        }
        String sql = "SELECT " + SELECT_DOCUMENT_COLUMNS
                + " FROM dbo.student_documents"
                + " WHERE pre_enrollment_packet_id = ?"
                + "   AND status = N'active'"
                + " ORDER BY created_at DESC, id DESC";

        List<DocumentSummary> rows = new ArrayList<>();
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, packetId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(StudentDocumentService.mapDocumentSummary(rs));
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list documents for pre-enrollment packet " + packetId, ex);
        }
        return filterVisible(ds, actorUserId, rows);
    }

    /**
     * Lists active documents for {@code studentId} linked to a specific domain entity
     * ({@code linkedEntityKind}, {@code linkedEntityId}), filtered strictly by
     * {@link StudentDocumentAccessService#canViewDocument}.
     */
    public List<DocumentSummary> listByLinkedEntity(
            DataSource ds,
            long actorUserId,
            long studentId,
            String linkedEntityKind,
            long linkedEntityId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || studentId <= 0 || linkedEntityId <= 0
                || linkedEntityKind == null || linkedEntityKind.isBlank()) {
            return List.of();
        }
        String normalizedKind = linkedEntityKind.trim().toLowerCase(Locale.ROOT);
        if (!VALID_LINKED_ENTITY_KINDS.contains(normalizedKind)) {
            return List.of();
        }

        String sql = "SELECT " + SELECT_DOCUMENT_COLUMNS
                + " FROM dbo.student_documents"
                + " WHERE student_id = ?"
                + "   AND linked_entity_kind = ?"
                + "   AND linked_entity_id = ?"
                + "   AND status = N'active'"
                + " ORDER BY created_at DESC, id DESC";

        List<DocumentSummary> rows = new ArrayList<>();
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, studentId);
            ps.setString(2, normalizedKind);
            ps.setLong(3, linkedEntityId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(StudentDocumentService.mapDocumentSummary(rs));
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Failed to list linked documents (" + normalizedKind + ":" + linkedEntityId
                            + ") for student " + studentId, ex);
        }
        return filterVisible(ds, actorUserId, rows);
    }

    /**
     * Lists active documents for {@code studentId} matching any category in {@code categoryKeys},
     * filtered strictly by {@link StudentDocumentAccessService#canViewDocument}.
     */
    public List<DocumentSummary> listByCategories(
            DataSource ds,
            long actorUserId,
            long studentId,
            List<String> categoryKeys) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || studentId <= 0 || categoryKeys == null || categoryKeys.isEmpty()) {
            return List.of();
        }
        Set<String> validKeys = new LinkedHashSet<>();
        for (String key : categoryKeys) {
            if (key != null && !key.isBlank()) {
                validKeys.add(DocumentCategory.fromKey(key).key());
            }
        }
        if (validKeys.isEmpty()) {
            return List.of();
        }

        String placeholders = String.join(", ", Collections.nCopies(validKeys.size(), "?"));
        String sql = "SELECT " + SELECT_DOCUMENT_COLUMNS
                + " FROM dbo.student_documents"
                + " WHERE student_id = ?"
                + "   AND status = N'active'"
                + "   AND category_key IN (" + placeholders + ")"
                + " ORDER BY created_at DESC, id DESC";

        List<DocumentSummary> rows = new ArrayList<>();
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, studentId);
            int idx = 2;
            for (String key : validKeys) {
                ps.setString(idx++, key);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(StudentDocumentService.mapDocumentSummary(rs));
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to list categorized documents for student " + studentId, ex);
        }
        return filterVisible(ds, actorUserId, rows);
    }

    /**
     * Atomically transfers all non-archived documents attached to {@code packetId} (with {@code student_id IS NULL})
     * onto {@code promotedStudentId} and appends an immutable {@code promote} chain-of-custody event for each.
     *
     * @return number of documents promoted onto {@code promotedStudentId}.
     */
    public int promotePacketDocumentsToStudent(
            DataSource ds,
            long actorUserId,
            long packetId,
            long promotedStudentId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || packetId <= 0 || promotedStudentId <= 0) {
            throw new IllegalArgumentException("actorUserId, packetId, and promotedStudentId must be positive.");
        }

        return StudentDocumentService.inAuditedTx(ds, actorUserId, conn -> {
            record PendingDoc(long id, long schoolId) {}
            List<PendingDoc> pending = new ArrayList<>();
            try (PreparedStatement sel = conn.prepareStatement("""
                    SELECT id, school_id
                    FROM dbo.student_documents
                    WHERE pre_enrollment_packet_id = ?
                      AND student_id IS NULL
                      AND status <> N'archived'
                    ORDER BY id ASC
                    """)) {
                sel.setLong(1, packetId);
                try (ResultSet rs = sel.executeQuery()) {
                    while (rs.next()) {
                        pending.add(new PendingDoc(rs.getLong("id"), rs.getLong("school_id")));
                    }
                }
            }

            if (pending.isEmpty()) {
                return 0;
            }

            Set<Long> checkedSchools = new LinkedHashSet<>();
            for (PendingDoc doc : pending) {
                if (checkedSchools.add(doc.schoolId())
                        && !accessService.canPromotePacketDocuments(ds, actorUserId, doc.schoolId())) {
                    throw new DocumentAccessDeniedException(
                            "User " + actorUserId + " is not authorized to promote documents for packet " + packetId);
                }
            }

            int updated;
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.student_documents
                    SET student_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE pre_enrollment_packet_id = ?
                      AND student_id IS NULL
                      AND status <> N'archived'
                    """)) {
                upd.setLong(1, promotedStudentId);
                upd.setLong(2, packetId);
                updated = upd.executeUpdate();
            }

            for (PendingDoc doc : pending) {
                StudentDocumentService.insertEvent(
                        conn,
                        doc.id(),
                        promotedStudentId,
                        EVENT_PROMOTE,
                        actorUserId,
                        "Promoted from pre-enrollment packet #" + packetId);
            }
            return updated;
        });
    }

    private List<DocumentSummary> filterVisible(DataSource ds, long actorUserId, List<DocumentSummary> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<DocumentSummary> visible = new ArrayList<>(rows.size());
        for (DocumentSummary doc : rows) {
            if (accessService.canViewDocument(ds, actorUserId, doc)) {
                visible.add(doc);
            }
        }
        return List.copyOf(visible);
    }
}
