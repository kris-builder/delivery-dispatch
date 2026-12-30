package org.example.delivery.pickupstation;

import java.util.List;

import org.example.delivery.fulfillment.StationPickups;
import org.example.delivery.identity.EmployeePrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class StationScopeContractTests {
    private final StationPickups pickups = mock(StationPickups.class);
    private final EmployeePrincipal leader = new EmployeePrincipal(19L, "PICKUP_STATION_LEADER", 7L, "示例驿站",
            "Asia/Shanghai", 1L, null, false, 0);
    private final ObjectMapper json = new ObjectMapper();
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                leader, null, List.of(new SimpleGrantedAuthority("EMPLOYEE"))));
        mvc = MockMvcBuilders.standaloneSetup(new StationPickupController(pickups))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver()).build();
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void noNewHomeRequestsOrLegacyGeoRoutesAreRegistered() throws Exception {
        mvc.perform(post("/api/v1/staff/pickup-stations/7/home-delivery-requests")
                .contentType(MediaType.APPLICATION_JSON).content("{\"waybillNo\":\"000007\",\"reason\":\"retired\"}")
                .header("Idempotency-Key", "old"))
                .andExpect(status().isNotFound());
        verifyNoInteractions(pickups);
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("org.example.delivery.station.PickupPointGeoController"));
    }

    @Test
    void confirmReadyUsesExistingPathAndAcceptsLegacyOptionalShelf() throws Exception {
        var waybill = json.readTree("\"000007\"");
        mvc.perform(post("/api/v1/staff/pickup-stations/7/shelvings")
                .contentType(MediaType.APPLICATION_JSON).content("{\"waybillNo\":\"000007\"}")
                .header("Idempotency-Key", "ready"))
                .andExpect(status().isOk());
        verify(pickups).record(leader, 7L, waybill, null, "ready", StationPickups.Action.SHELVE);

        mvc.perform(post("/api/v1/staff/pickup-stations/7/shelvings")
                .contentType(MediaType.APPLICATION_JSON).content("{\"waybillNo\":\"000007\",\"shelf\":\"A-01\"}")
                .header("Idempotency-Key", "old-ready"))
                .andExpect(status().isOk());
        verify(pickups).record(leader, 7L, waybill, "A-01", "old-ready", StationPickups.Action.SHELVE);
    }

    @Test
    void pickupCodeAndManualVerificationRemainDistinct() throws Exception {
        var waybill = json.readTree("\"000007\"");
        mvc.perform(post("/api/v1/staff/pickup-stations/7/pickup-confirmations")
                .contentType(MediaType.APPLICATION_JSON).content("{\"waybillNo\":\"000007\",\"pickupCode\":\"000031\"}")
                .header("Idempotency-Key", "code"))
                .andExpect(status().isOk());
        verify(pickups).record(leader, 7L, waybill, null, "code", StationPickups.Action.PICKUP, "000031", false);
        mvc.perform(post("/api/v1/staff/pickup-stations/7/pickup-confirmations")
                .contentType(MediaType.APPLICATION_JSON).content("{\"waybillNo\":\"000007\",\"manualVerified\":true}")
                .header("Idempotency-Key", "manual"))
                .andExpect(status().isOk());
        verify(pickups).record(leader, 7L, waybill, null, "manual", StationPickups.Action.PICKUP, null, true);
    }
}
