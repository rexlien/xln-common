package xln.common.json;

import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.spi.json.JsonSmartJsonProvider;
import com.jayway.jsonpath.spi.mapper.JsonSmartMappingProvider;
import net.minidev.asm.BeansAccess;
import net.minidev.json.JSONValue;
import net.minidev.json.parser.ParseException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.StringReader;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(10)
public class JsonSmartCompatibilityTest {

    @Test
    public void jsonPathRetainsNestedFilteringAndMutation() {
        var configuration = Configuration.builder()
                .jsonProvider(new JsonSmartJsonProvider())
                .mappingProvider(new JsonSmartMappingProvider()).build();
        var document = JsonPath.using(configuration).parse("""
                {"items":[{"name":"first","enabled":true,"count":2},
                          {"name":"second","enabled":false,"count":5}]}
                """);

        assertEquals(List.of("first"), document.read("$.items[?(@.enabled == true)].name"));
        document.set("$.items[1].enabled", true);
        assertEquals(List.of("first", "second"), document.read("$.items[?(@.enabled == true)].name"));
        assertEquals(List.of(2, 5), document.read("$.items[*].count"));
    }

    @Test
    public void generatedAccessorRetainsBeanConstructionAndRoundTrip() {
        BeansAccess<SampleBean> access = BeansAccess.get(SampleBean.class);
        SampleBean bean = access.newInstance();
        access.set(bean, "name", "synthetic-name");
        access.set(bean, "count", 7);

        assertNotEquals(BeansAccess.class, access.getClass());
        assertTrue(access.getIndex("name") >= 0);
        assertEquals("synthetic-name", access.get(bean, "name"));
        assertEquals(7, access.get(bean, "count"));
        SampleBean decoded = JSONValue.parse(JSONValue.toJSONString(bean), SampleBean.class);
        assertEquals("synthetic-name", decoded.getName());
        assertEquals(7, decoded.getCount());
    }

    @Test
    public void strictParserRejectsTrailingControlCharacterAndContent() throws Exception {
        String valid = "{\"name\":\"synthetic\"}";
        String trailingContent = valid + (char) 0x1a + "trailing-content";

        assertTrue(JSONValue.isValidJsonStrict(valid));
        assertFalse(JSONValue.isValidJsonStrict(trailingContent));
        assertFalse(JSONValue.isValidJsonStrict(new StringReader(trailingContent)));
        assertThrows(ParseException.class, () -> JSONValue.parseStrict(trailingContent));
        assertThrows(ParseException.class, () -> JSONValue.parseStrict(new StringReader(trailingContent)));
    }

    public static class SampleBean {
        private String name;
        private int count;

        public SampleBean() {
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public int getCount() {
            return count;
        }

        public void setCount(int count) {
            this.count = count;
        }
    }
}
