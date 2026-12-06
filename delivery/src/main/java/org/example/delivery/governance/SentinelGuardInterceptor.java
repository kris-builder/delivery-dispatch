package org.example.delivery.governance;

import java.io.IOException;
import java.util.List;

import com.alibaba.csp.sentinel.Entry;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.Tracer;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;
import org.springframework.web.ErrorResponse;
import org.springframework.web.servlet.AsyncHandlerInterceptor;
import tools.jackson.databind.ObjectMapper;

final class SentinelGuardInterceptor implements AsyncHandlerInterceptor {
    private static final String ENTRY = SentinelGuardInterceptor.class.getName() + ".entry";
    static final String FAILURE = SentinelGuardInterceptor.class.getName() + ".failure";
    private final String resource;
    private final List<String> methods;
    private final SentinelConfig.Counters counters;
    private final ObjectMapper json;

    SentinelGuardInterceptor(String resource, List<String> methods, SentinelConfig.Counters counters, ObjectMapper json) {
        this.resource = resource;
        this.methods = methods;
        this.counters = counters;
        this.json = json;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        if (!methods.contains(request.getMethod())) {
            return true;
        }
        try {
            request.setAttribute(ENTRY, SphU.entry(resource));
            counters.passed.increment();
            return true;
        } catch (DegradeException failure) {
            counters.degraded.increment();
            ApiProblems.write(json, response, HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_DEGRADED", "服务暂不可用，请稍后再试。");
        } catch (BlockException failure) {
            counters.blocked.increment();
            ApiProblems.write(json, response, HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "请求过于频繁，请稍后再试。");
        }
        return false;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        if (request.getAttribute(ENTRY) instanceof Entry entry) {
            try {
                var failure = request.getAttribute(FAILURE) instanceof Exception resolved ? resolved : ex;
                int status = response.getStatus();
                if (failure != null && !(failure instanceof ApiProblems.Failure)
                        && !(failure instanceof SecurityException)
                        && !(failure instanceof BlockException)
                        && !(failure instanceof ErrorResponse error && !error.getStatusCode().is5xxServerError())
                        && (status >= 500 || (status < 400 && ex != null))) {
                    Tracer.traceEntry(failure, entry);
                }
            } finally {
                request.removeAttribute(ENTRY);
                entry.exit();
            }
        }
    }

    @Override
    public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response, Object handler) {
        afterCompletion(request, response, handler, null);
    }
}
