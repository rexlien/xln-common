package xln.common.expression;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.HttpMethod;
import xln.common.utils.HttpUtils;

import java.util.Collections;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

@Timeout(10)
public class APIActionMethodCompatibilityTest {

    @Test
    public void resolutionKeepsStandardMethodsAndRejectsNullUnknownAndDifferentCase() {
        Context context = mock(Context.class);
        when(context.patternReplace(anyString())).thenAnswer(invocation -> invocation.getArgument(0));

        for (HttpMethod method : HttpMethod.values()) {
            verifyResolution(context, method.name(), method);
        }
        verifyResolution(context, null, null);
        verifyResolution(context, "UNKNOWN", null);
        verifyResolution(context, "post", null);
        verifyResolution(context, "", null);
    }

    private void verifyResolution(Context context, String value, HttpMethod expected) {
        try (var calls = mockStatic(HttpUtils.class)) {
            new APIAction().setPath("/synthetic").setMethod(value).invoke(context);
            calls.verify(() -> HttpUtils.httpCallMonoResponseEntity("/synthetic", null, expected,
                    Object.class, Collections.emptyMap(), ""));
        }
    }
}
