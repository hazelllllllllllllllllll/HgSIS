package org.hydrogen.web.dataworkspace;

import java.util.List;
import java.util.Objects;
import org.hydrogen.domain.dataworkspace.CatalogView;
import org.hydrogen.domain.dataworkspace.QueryExecutionResult;
import org.hydrogen.domain.dataworkspace.SavedQuery;
import org.hydrogen.web.students.FormState;

/** View model rendered by {@code dataworkspace/index.jte}. */
public record DataWorkspacePage(
        String districtName,
        String scopeLabel,
        boolean privacyBlurred,
        String currentPath,
        long currentUserId,
        boolean canShareDistrict,
        List<CatalogView> reportingViews,
        List<CatalogView> planViews,
        List<SavedQuery> myQueries,
        List<SavedQuery> sharedQueries,
        SavedQuery selectedQuery,
        String sql,
        QueryExecutionResult result,
        int previewRowCap,
        int exportRowCap,
        String notice,
        boolean saveFormOpen,
        FormState saveForm) {

    public DataWorkspacePage {
        Objects.requireNonNull(districtName, "districtName");
        Objects.requireNonNull(scopeLabel, "scopeLabel");
        Objects.requireNonNull(currentPath, "currentPath");
        reportingViews = List.copyOf(Objects.requireNonNull(reportingViews, "reportingViews"));
        planViews = List.copyOf(Objects.requireNonNull(planViews, "planViews"));
        myQueries = List.copyOf(Objects.requireNonNull(myQueries, "myQueries"));
        sharedQueries = List.copyOf(Objects.requireNonNull(sharedQueries, "sharedQueries"));
        sql = sql == null ? "" : sql;
        saveForm = saveForm == null ? FormState.empty() : saveForm;
    }

    public int totalViews() {
        return reportingViews.size() + planViews.size();
    }

    public int totalSavedQueries() {
        return myQueries.size() + sharedQueries.size();
    }

    public static String formatCell(Object value) {
        return value == null ? null : value.toString();
    }
}
