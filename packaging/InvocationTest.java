package coda.launcher;

import java.util.Arrays;

public final class InvocationTest {
    public static void main(String[] ignored) {
        if (Invocation.decode("1").length != 0) throw new AssertionError();
        var actual = Invocation.decode("10:7:音 乐🎵:*3:@x!4:x:\\y");
        if (!Arrays.equals(actual, new String[]{"", "音 乐🎵:*", "@x!", "x:\\y"}))
            throw new AssertionError(Arrays.toString(actual));
        for (var broken : new String[]{"", "0", "11:", "1-1:x", "1xx:x", "11"}) {
            try {
                Invocation.decode(broken);
                throw new AssertionError("Accepted " + broken);
            } catch (IllegalArgumentException | IndexOutOfBoundsException expected) {
                // Invalid input must not dispatch a partial invocation.
            }
        }
    }
}
