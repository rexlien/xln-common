package xln.common.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(5)
public class RandomSequenceCompatibilityTest {
    @Test
    public void fixedSignedInputsProduceEveryPositionExactlyOnce() {
        int[][] inputs = {
                {0, 0}, {1, 1}, {-1, -1}, {255, 256}, {-257, 511},
                {1024, -513}, {Integer.MAX_VALUE, Integer.MAX_VALUE},
                {-Integer.MAX_VALUE, -Integer.MAX_VALUE}, {17, Integer.MIN_VALUE}
        };
        Set<Long> expected = new HashSet<>();
        for (long position = 0; position < 256; position++) {
            expected.add(position);
        }

        // MIN_VALUE offsets retain the preexisting Math.abs(int) limitation;
        // these fixed inputs do not claim a universal signed-int contract.
        for (int[] input : inputs) {
            String description = "offset=" + input[0] + ", base=" + input[1];
            Set<Long> positions = new HashSet<>();
            long[] first = new long[256];
            long[] repeated = new long[256];
            for (int index = 0; index < 256; index++) {
                long position = RandomUtils.randomSeq(input[0], index, input[1], 256);
                assertTrue(position >= 0 && position < 256, description + ", index=" + index);
                assertTrue(positions.add(position), description + ", duplicate=" + position);
                first[index] = position;
            }
            assertEquals(expected, positions, description);
            for (int index = 0; index < 256; index++) {
                repeated[index] = RandomUtils.randomSeq(input[0], index, input[1], 256);
            }
            assertArrayEquals(first, repeated, description);
        }
    }
}
