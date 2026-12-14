package org.example.delivery.station;

import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.example.delivery.station.StationQueries.StaffContext;
import org.springframework.jdbc.core.simple.JdbcClient;

final class StationAccess {
    private StationAccess() {}

    static void requireNetworkStaff(JdbcClient jdbc, StaffContext staff, boolean dispatcherOnly) {
        if (staff == null || !("NETWORK_DISPATCHER".equals(staff.roleCode())
                || (!dispatcherOnly && "NETWORK_OPERATOR".equals(staff.roleCode())))) {
            throw new SecurityException("This station operation requires an authorized network employee");
        }
        jdbc.sql("SELECT id FROM org_unit WHERE id = :unitId AND kind = 'NETWORK' AND active = TRUE")
                .param("unitId", staff.unitId()).query(Long.class).optional()
                .orElseThrow(() -> new SecurityException("This station operation requires an active delivery network"));
    }

    static void requireActiveArea(JdbcClient jdbc, long network, long areaId) {
        jdbc.sql("SELECT id FROM delivery_area WHERE network_id = :network AND id = :area AND active = TRUE FOR SHARE")
                .param("network", network).param("area", areaId).query(Long.class).optional().orElseThrow(() ->
                        new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_AREA", "请选择本网点启用的片区。"));
    }
}
