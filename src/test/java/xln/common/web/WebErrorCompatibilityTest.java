package xln.common.web;

import jakarta.validation.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.web.error.ErrorAttributeOptions;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.server.HandlerStrategies;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.server.ResponseStatusException;

import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(10)
public class WebErrorCompatibilityTest {

    @Test
    public void optionsKeepStatusAndRedactSensitiveFields() {
        DefaultErrorAttribute attributes = new DefaultErrorAttribute();
        ServerRequest request = request(attributes);
        Map<String, Object> result = attributes.getErrorAttributes(request,
                ErrorAttributeOptions.of(ErrorAttributeOptions.Include.values()));

        assertEquals(400, result.get("status"));
        assertEquals("Bad Request", result.get("error"));
        assertTrue(result.containsKey("timestamp"));
        assertTrue(result.containsKey("trace"));
        assertFalse(result.containsKey("message"));
        assertFalse(result.containsKey("requestId"));
        assertFalse(result.containsKey("path"));
    }

    @Test
    public void legacyBooleanEntryPointPreservesTraceControl() {
        DefaultErrorAttribute attributes = new DefaultErrorAttribute();
        ServerRequest request = request(attributes);
        Map<String, Object> withoutTrace = attributes.getErrorAttributes(request, false);
        Map<String, Object> withTrace = attributes.getErrorAttributes(request, true);

        assertEquals(400, withoutTrace.get("status"));
        assertEquals(ResponseStatusException.class.getName(), withoutTrace.get("exception"));
        assertFalse(withoutTrace.containsKey("trace"));
        assertTrue(withTrace.get("trace").toString().contains("synthetic failure"));
        assertFalse(withTrace.containsKey("message"));
        assertFalse(withTrace.containsKey("requestId"));
        assertFalse(withTrace.containsKey("path"));
    }

    @Test
    public void jakartaValidationRetainsBadRequestBody() {
        var result = new BaseController().handleException(
                new ConstraintViolationException("invalid synthetic input", Collections.emptySet()));

        assertEquals(HttpStatus.BAD_REQUEST, result.getStatusCode());
        BaseResponse body = assertInstanceOf(BaseResponse.class, result.getBody());
        assertEquals(400, body.getResultCode());
        assertEquals("invalid synthetic input", body.getResult());
    }

    private ServerRequest request(DefaultErrorAttribute attributes) {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/synthetic/private-path"));
        attributes.storeErrorInformation(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "synthetic failure"), exchange);
        return ServerRequest.create(exchange, HandlerStrategies.withDefaults().messageReaders());
    }
}
