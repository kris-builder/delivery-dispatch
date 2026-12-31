package org.example.delivery.identity;

public record EmployeePrincipal(long accountId, String role, long unitId, String unitName,
                                String timeZone, long networkId, Long workerId,
                                boolean mustChangePassword, long sessionVersion) {
    /** Canonical employee.id of this principal's bound operational worker, never the public v1 alias. */
    public Long workerEmployeeId() {
        return workerId == null ? null : accountId;
    }
}
