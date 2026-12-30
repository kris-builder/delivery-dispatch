package org.example.delivery.settlement;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SettlementScopeTests {
    @Test
    void retiredFeeAndPenaltyPathsHaveNoHandlerButLegacyReversalRemains() throws Exception {
        var ledger = mock(SettlementLedgerService.class);
        var reconcile = mock(SettlementReconcileService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new SettlementController(ledger, reconcile))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver()).build();

        mvc.perform(post("/api/v1/staff/settlement/accrue")
                .header("Idempotency-Key", "retired-accrue")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"waybillNo":"0001","amount":99.00}
                        """))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/staff/settlement/penalties")
                .header("Idempotency-Key", "retired-penalty")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"waybillNo":"0001","workerId":1,"amount":99.00}
                        """))
                .andExpect(status().isNotFound());
        verifyNoInteractions(ledger, reconcile);

        // This standalone mapping test deliberately does not load security. Role and legacy
        // reversal validation remain covered by SettlementServiceTests with real MySQL.
        mvc.perform(post("/api/v1/staff/settlement/appeals/42/approve")
                .header("Idempotency-Key", "legacy-correction"))
                .andExpect(status().isOk());
        verify(ledger).approveAppealReversal(null, 42L, "legacy-correction");
        verifyNoInteractions(reconcile);
    }
}
