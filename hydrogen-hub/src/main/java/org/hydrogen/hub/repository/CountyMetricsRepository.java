package org.hydrogen.hub.repository;

import java.util.List;
import org.hydrogen.hub.model.CountyAlert;
import org.hydrogen.hub.model.CountyDistrict;
import org.hydrogen.hub.model.CountyMetricPoint;
import org.hydrogen.hub.model.CountySnapshot;

/**
 * Read contract over the aggregate-only {@code hydrogen_county} database.
 */
public interface CountyMetricsRepository {

    List<CountyDistrict> findActiveDistricts();

    List<CountySnapshot> findLatestSnapshots();

    List<CountyMetricPoint> findMetricSeries(String districtSlug, String metricKey);

    List<CountyAlert> findActiveAlerts();
}
