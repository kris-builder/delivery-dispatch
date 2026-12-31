package org.example.delivery.station;

import java.util.List;

import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.web.ApiProblems;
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

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AreaFixedOwnerContractTests {
    private final EmployeePrincipal dispatcher = new EmployeePrincipal(3L, "NETWORK_DISPATCHER", 7L, "网点",
            "Asia/Shanghai",7L,null,false,0);
    private final AreaFixedOwners owners = mock(AreaFixedOwners.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                dispatcher,null,List.of(new SimpleGrantedAuthority("EMPLOYEE"))));
        mvc=MockMvcBuilders.standaloneSetup(new AreaFixedOwnerController(owners))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setControllerAdvice(new ApiProblems()).build();
    }

    @AfterEach
    void clear() { SecurityContextHolder.clearContext(); }

    @Test
    void passesTrustedEmployeeAndExplicitVersionAndKey() throws Exception {
        mvc.perform(get("/api/v1/staff/areas/9/fixed-owner")).andExpect(status().isOk());
        verify(owners).get(dispatcher,9L);
        mvc.perform(post("/api/v1/staff/areas/9/fixed-owner")
                .contentType(MediaType.APPLICATION_JSON).content("{\"workerId\":\"12\",\"expectedVersion\":\"2026-12-30T20:00+08:00\"}")
                .header("Idempotency-Key","fixed-key")).andExpect(status().isOk());
        verify(owners).change(dispatcher,9L,12L,"2026-12-30T20:00+08:00","fixed-key");
    }

    @Test
    void invalidIdDoesNotInvokeOwnerService() throws Exception {
        mvc.perform(get("/api/v1/staff/areas/0/fixed-owner")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/staff/areas/9/fixed-owner")
                .contentType(MediaType.APPLICATION_JSON).content("{\"workerId\":\"not-an-id\",\"expectedVersion\":null}")
                .header("Idempotency-Key","fixed-key")).andExpect(status().isBadRequest());
        verifyNoInteractions(owners);
    }
}
