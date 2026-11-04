package xln.common.web;

import org.springframework.boot.web.error.ErrorAttributeOptions;
import org.springframework.boot.webflux.error.DefaultErrorAttributes;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;

import java.util.Map;

@Component
public class DefaultErrorAttribute extends DefaultErrorAttributes {

    @Override
    public Map<String, Object> getErrorAttributes(ServerRequest request, ErrorAttributeOptions options) {
        Map<String, Object> attributes = super.getErrorAttributes(request, options);
        attributes.remove("message");
        attributes.remove("requestId");
        attributes.remove("path");
        return attributes;
    }

    public Map<String, Object> getErrorAttributes(ServerRequest request, boolean includeStackTrace) {
        ErrorAttributeOptions options = ErrorAttributeOptions.of(ErrorAttributeOptions.Include.values());
        if (!includeStackTrace) {
            options = options.excluding(ErrorAttributeOptions.Include.STACK_TRACE);
        }
        return getErrorAttributes(request, options);
    }
}
