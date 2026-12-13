package org.hydrogen.feeds.wayne;

import java.util.Comparator;
import java.util.List;

/**
 * Cafeteria / nutrition point-of-sale roster. FERPA data minimization: active students only and exactly seven
 * columns. No date of birth, address, guardian data, state id, IEP/504 flags, email or graduation year.
 */
public final class NutritionRosterFeedProvider extends AbstractWayneFeedProvider {

    public static final String FEED_ID = "nutrition-cafeteria-roster";

    static final List<String> HEADER =
            List.of("sisId", "lastName", "firstName", "schoolCode", "gradeLevel", "homeroom", "mealStatusCode");

    /** Public no-arg constructor required by {@link java.util.ServiceLoader}. */
    public NutritionRosterFeedProvider() {
        super(FEED_ID, "nutrition-roster");
    }

    @Override
    List<String> header() {
        return HEADER;
    }

    @Override
    List<List<String>> project(FeedPayload payload) {
        return payload.students().stream()
                .filter(FeedPayload.Student::active)
                .sorted(Comparator.comparing((FeedPayload.Student s) -> nz(s.schoolCode()))
                        .thenComparing(s -> nz(s.lastName()))
                        .thenComparing(s -> nz(s.firstName()))
                        .thenComparing(s -> nz(s.sisId())))
                .map(s -> List.of(
                        nz(s.sisId()),
                        nz(s.lastName()),
                        nz(s.firstName()),
                        nz(s.schoolCode()),
                        nz(s.gradeLevel()),
                        nz(s.homeroom()),
                        nz(s.mealStatusCode())))
                .toList();
    }
}
