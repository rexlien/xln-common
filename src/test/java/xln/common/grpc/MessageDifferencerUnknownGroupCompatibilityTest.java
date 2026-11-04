package xln.common.grpc;

import com.google.protobuf.StringValue;
import com.google.protobuf.UnknownFieldSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@Timeout(10)
public class MessageDifferencerUnknownGroupCompatibilityTest {

    @Test
    public void addedUnknownGroupKeepsCompactUnredactedFormatting() {
        var group = UnknownFieldSet.newBuilder().addField(1,
                UnknownFieldSet.Field.newBuilder().addVarint(7).build()).build();
        assertEquals("added: 100[0]: { 1: 7 }\n\n", reportAddedGroup(group));
    }

    @Test
    public void emptyUnknownGroupKeepsEmptyBracesFormatting() {
        assertEquals("added: 100[0]: { }\n\n", reportAddedGroup(UnknownFieldSet.getDefaultInstance()));
    }

    private String reportAddedGroup(UnknownFieldSet group) {
        var fields = UnknownFieldSet.newBuilder().addField(100,
                UnknownFieldSet.Field.newBuilder().addGroup(group).build()).build();
        var message = StringValue.newBuilder().setUnknownFields(fields).build();
        StringBuilder output = new StringBuilder();
        assertFalse(MessageDifferencer.newBuilder().build().compare(StringValue.getDefaultInstance(), message,
                new MessageDifferencer.StreamReporter(output)));
        return output.toString();
    }
}
