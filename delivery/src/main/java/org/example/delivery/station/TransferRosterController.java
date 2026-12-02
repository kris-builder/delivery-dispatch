package org.example.delivery.station;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.station.StationQueries.Page;
import org.example.delivery.station.TransferRoster.Driver;
import org.example.delivery.station.TransferRoster.DriverInput;
import org.example.delivery.station.TransferRoster.Station;
import org.example.delivery.station.TransferRoster.StationInput;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/staff")
class TransferRosterController {
    private final TransferRoster roster;

    TransferRosterController(TransferRoster roster) {
        this.roster = roster;
    }

    @GetMapping("/pickup-stations")
    Page<Station> stations(@AuthenticationPrincipal EmployeePrincipal employee,
                           @RequestParam(defaultValue = "1") int page,
                           @RequestParam(defaultValue = "20") int pageSize) {
        StationQueryController.requireValidPage(page, pageSize);
        return roster.stations(employee, page, pageSize);
    }

    @PostMapping("/pickup-stations")
    @ResponseStatus(HttpStatus.CREATED)
    Station registerStation(@AuthenticationPrincipal EmployeePrincipal employee, @RequestBody StationInput input) {
        return roster.registerStation(employee, input);
    }

    @GetMapping("/transfer-drivers")
    Page<Driver> drivers(@AuthenticationPrincipal EmployeePrincipal employee,
                         @RequestParam(defaultValue = "1") int page,
                         @RequestParam(defaultValue = "20") int pageSize) {
        StationQueryController.requireValidPage(page, pageSize);
        return roster.drivers(employee, page, pageSize);
    }

    @PostMapping("/transfer-drivers")
    @ResponseStatus(HttpStatus.CREATED)
    Driver registerDriver(@AuthenticationPrincipal EmployeePrincipal employee, @RequestBody DriverInput input) {
        return roster.registerDriver(employee, input);
    }
}
