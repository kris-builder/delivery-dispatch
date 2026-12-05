package org.example.delivery.fulfillment;

import java.io.IOException;
import java.util.List;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.example.delivery.identity.EmployeePrincipal;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/v1/staff/me")
class CourierInterceptController {
    private final CourierInterceptNotifications intercepts;

    CourierInterceptController(CourierInterceptNotifications intercepts) {
        this.intercepts = intercepts;
    }

    @GetMapping("/intercept-tasks")
    List<CourierInterceptNotifications.Task> tasks(@AuthenticationPrincipal EmployeePrincipal employee,
                                                   HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
        return intercepts.tasks(employee);
    }

    @GetMapping(value = "/intercept-events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter events(@AuthenticationPrincipal EmployeePrincipal employee, HttpServletRequest request,
                      HttpServletResponse response) throws IOException {
        var session = request.getSession(false);
        if (session == null) {
            throw new ApiProblems.Failure(HttpStatus.UNAUTHORIZED, "SESSION_EXPIRED", "请重新登录。");
        }
        var emitter = intercepts.subscribe(employee, session);
        request.setAttribute("courierInterceptStreamAdmitted", true);
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
        response.setHeader("X-Accel-Buffering", "no");
        return emitter;
    }
}
