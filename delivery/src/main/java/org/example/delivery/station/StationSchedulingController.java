package org.example.delivery.station;

import java.time.Instant;
import java.time.LocalDate;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.station.StationQueries.Page;
import org.example.delivery.station.StationQueries.StaffContext;
import org.example.delivery.station.StationQueries.Worker;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 出勤管理：在职默认在岗，仅登记请假与当日片区替班；精确班次入口已随 B6 退役。 */
@RestController
@RequestMapping("/api/v1/staff")
class StationSchedulingController {
    private final StationQueries queries;
    private final CourierAttendance attendance;

    StationSchedulingController(StationQueries queries, CourierAttendance attendance) {
        this.queries = queries;
        this.attendance = attendance;
    }

    @GetMapping("/courier-leaves")
    java.util.List<StationQueries.Leave> leaves(@AuthenticationPrincipal EmployeePrincipal employee,
                                                @RequestParam(required = false) Instant at,
                                                @RequestParam(required = false) LocalDate date) {
        return queries.leavesCovering(context(employee), StationQueryController.resolveInstant(at, date));
    }

    @PostMapping("/courier-leaves")
    Scheduled registerLeave(@AuthenticationPrincipal EmployeePrincipal employee, @RequestBody LeaveInput input) {
        try {
            long id = attendance.registerLeave(context(employee), employee.accountId(), parseId(input.workerId()),
                    input.startDate(), input.endDate(), input.reason());
            return new Scheduled(Long.toString(id));
        } catch (IllegalArgumentException invalid) {
            throw invalidSchedulingRequest();
        }
    }

    @PostMapping("/courier-leaves/{leaveId}/cancel")
    Updated cancelLeave(@AuthenticationPrincipal EmployeePrincipal employee,
                        @PathVariable long leaveId, @RequestBody StatusInput input) {
        try {
            long version = attendance.cancelLeave(context(employee), employee.accountId(), leaveId,
                    parseUnsigned(input.expectedVersion()));
            return new Updated(Long.toString(version));
        } catch (CourierAttendance.LeaveVersionConflictException conflict) {
            throw new ApiProblems.Failure(HttpStatus.CONFLICT, "LEAVE_VERSION_CONFLICT", "请假记录已被修改，请核对最新名单后再提交。");
        } catch (IllegalArgumentException invalid) {
            throw invalidSchedulingRequest();
        }
    }

    @GetMapping("/area-substitutes")
    java.util.List<StationQueries.Substitute> substitutes(@AuthenticationPrincipal EmployeePrincipal employee,
                                                          @RequestParam(required = false) Instant at,
                                                          @RequestParam(required = false) LocalDate date) {
        return queries.substitutesAt(context(employee), StationQueryController.resolveInstant(at, date));
    }

    @PostMapping("/area-substitutes")
    void setSubstitute(@AuthenticationPrincipal EmployeePrincipal employee, @RequestBody SubstituteInput input) {
        try {
            attendance.setSubstitute(context(employee), employee.accountId(), parseId(input.areaId()),
                    input.serviceDate(), parseId(input.workerId()));
        } catch (IllegalArgumentException invalid) {
            throw invalidSchedulingRequest();
        }
    }

    @org.springframework.web.bind.annotation.DeleteMapping("/area-substitutes")
    void clearSubstitute(@AuthenticationPrincipal EmployeePrincipal employee,
                         @RequestParam long areaId, @RequestParam LocalDate date) {
        attendance.clearSubstitute(context(employee), areaId, date);
    }

    @GetMapping("/shift-couriers")
    Page<Worker> couriers(@AuthenticationPrincipal EmployeePrincipal employee,
                         @RequestParam(defaultValue = "1") int page,
                         @RequestParam(defaultValue = "20") int pageSize) {
        StationQueryController.requireValidPage(page, pageSize);
        return queries.couriersForScheduling(context(employee), page, pageSize);
    }

    private static ApiProblems.Failure invalidSchedulingRequest() {
        return new ApiProblems.Failure(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请检查人员、日期和提交参数。");
    }

    private static StaffContext context(EmployeePrincipal employee) {
        return new StaffContext(employee.unitId(), employee.role());
    }

    private static long parseId(String value) {
        long id = parseUnsigned(value);
        if (id == 0) throw new IllegalArgumentException();
        return id;
    }

    private static long parseUnsigned(String value) {
        if (value == null || !value.matches("[0-9]+")) throw new IllegalArgumentException();
        return Long.parseLong(value);
    }

    record StatusInput(String expectedVersion) {}
    record LeaveInput(String workerId, LocalDate startDate, LocalDate endDate, String reason) {}
    record SubstituteInput(String areaId, LocalDate serviceDate, String workerId) {}
    record Scheduled(String shiftId) {}
    record Updated(String version) {}
}