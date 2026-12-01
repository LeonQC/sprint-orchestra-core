package com.jiraagentic.app.logging;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class RequestIdFilterTest {

    private final RequestIdFilter filter = new RequestIdFilter();

    /** Runs the filter and returns the request id that was in the MDC while the request ran. */
    private String idSeenDuringRequest(MockHttpServletRequest request, MockHttpServletResponse response)
            throws Exception {
        AtomicReference<String> seen = new AtomicReference<>();
        FilterChain chain = (req, res) -> seen.set(MDC.get(RequestIdFilter.MDC_KEY));
        filter.doFilter(request, response, chain);
        return seen.get();
    }

    @Test
    void reusesTheCallersRequestId() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/issues");
        request.addHeader(RequestIdFilter.HEADER, "a1b2c3d4e5f6");
        MockHttpServletResponse response = new MockHttpServletResponse();

        String id = idSeenDuringRequest(request, response);

        assertThat(id).isEqualTo("a1b2c3d4e5f6");
        assertThat(response.getHeader(RequestIdFilter.HEADER)).isEqualTo("a1b2c3d4e5f6");
    }

    @Test
    void makesANewIdWhenTheHeaderIsMissing() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        String id = idSeenDuringRequest(new MockHttpServletRequest("GET", "/api/issues"), response);

        assertThat(id).matches("[0-9a-f]{12}");
        assertThat(response.getHeader(RequestIdFilter.HEADER)).isEqualTo(id);
    }

    @Test
    void replacesAnIdThatCouldForgeALogLine() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/issues");
        request.addHeader(RequestIdFilter.HEADER, "abc\n2026-11-24 INFO fake line");

        String id = idSeenDuringRequest(request, new MockHttpServletResponse());

        assertThat(id).matches("[0-9a-f]{12}");
    }

    @Test
    void clearsTheIdAfterTheRequest() throws Exception {
        idSeenDuringRequest(new MockHttpServletRequest("GET", "/api/issues"), new MockHttpServletResponse());

        assertThat(MDC.get(RequestIdFilter.MDC_KEY)).isNull();
    }
}
