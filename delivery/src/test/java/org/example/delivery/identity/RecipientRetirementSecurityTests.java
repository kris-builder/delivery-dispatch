package org.example.delivery.identity;

import java.util.List;

import jakarta.servlet.Filter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.convert.ConversionService;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebAppConfiguration
@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = RecipientRetirementSecurityTests.MvcConfig.class)
class RecipientRetirementSecurityTests {
    @Configuration(proxyBeanMethods = false)
    @EnableWebSecurity
    @EnableWebMvc
    @Import({EmployeeSecurity.class, EmployeeAuthController.class, AuthSessions.class})
    static class MvcConfig {
        @Bean static ConversionService conversionService() { return new ApplicationConversionService(); }
        @Bean ObjectMapper json() { return new ObjectMapper(); }
        @Bean EmployeeAccounts accounts() { return mock(EmployeeAccounts.class); }
    }

    @Autowired WebApplicationContext web;
    @Autowired @Qualifier("springSecurityFilterChain") Filter security;
    @Autowired RequestMappingHandlerMapping requestMappingHandlerMapping;
    @Autowired EmployeeAccounts accounts;
    @Autowired ObjectMapper json;
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.webAppContextSetup(web).addFilters(security).build();
    }

    @Test
    void retiredReadsAndOtpWritesAreDeniedToBothAnonymousAndEmployees() throws Exception {
        var employee = new EmployeePrincipal(19L, "NETWORK_DISPATCHER", 1L, "示例网点", "Asia/Shanghai",
                1L, null, false, 0);
        when(accounts.isCurrent(employee)).thenReturn(true);
        var staff = session(EmployeeSecurity.employeeAuthentication(employee));
        var guest = new MockHttpSession();
        var allMappings = requestMappingHandlerMapping.getHandlerMethods().keySet().stream()
                .flatMap(info -> info.getPatternValues().stream());
        assertTrue(allMappings.noneMatch(path -> path.startsWith("/api/v1/recipient-auth")
                || path.startsWith("/api/v1/me/")));

        for (String path : List.of("/recipient-auth/session", "/me/parcels", "/me/parcels/1",
                "/me/parcels/1/proof", "/me/parcels/1/pickup-code")) {
            mvc.perform(get("/api/v1" + path).session(guest)).andExpect(status().isUnauthorized());
            mvc.perform(get("/api/v1" + path).session(staff)).andExpect(status().isForbidden());
        }
        var guestCsrf = csrf(guest);
        var staffCsrf = csrf(staff);
        for (String path : List.of("/otp-challenges", "/login", "/demo-inbox")) {
            mvc.perform(post("/api/v1/recipient-auth" + path).session(guest)
                            .header(guestCsrf.path("headerName").asText(), guestCsrf.path("token").asText()))
                    .andExpect(status().isUnauthorized());
            mvc.perform(post("/api/v1/recipient-auth" + path).session(staff)
                            .header(staffCsrf.path("headerName").asText(), staffCsrf.path("token").asText()))
                    .andExpect(status().isForbidden());
        }
        var current = mvc.perform(get("/api/v1/auth/session").session(staff))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertEquals("EMPLOYEE", json.readTree(current).path("type").asText());
    }

    @Test
    void preRetirementRecipientAuthorityDoesNotBecomeStaffAndCannotReadProof() throws Exception {
        var legacy = session(UsernamePasswordAuthenticationToken.authenticated("legacy", null,
                List.of(new SimpleGrantedAuthority("RECIPIENT"))));
        mvc.perform(get("/api/v1/auth/session").session(legacy)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/staff/parcels/1/proof").session(legacy)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/staff/parcels/1/proof")).andExpect(status().isUnauthorized());
    }

    private tools.jackson.databind.JsonNode csrf(MockHttpSession session) throws Exception {
        return json.readTree(mvc.perform(get("/api/v1/auth/csrf").session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private static MockHttpSession session(Authentication auth) {
        var session = new MockHttpSession();
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(auth));
        return session;
    }
}
