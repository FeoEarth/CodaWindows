package coda.launcher;

import java.util.ArrayList;

/** UTF-16 code-unit lengths, matching CommandLineToArgvW and wcslen. */
final class Invocation {
    static String[] decode(String encoded) {
        if (!encoded.startsWith("1")) throw new IllegalArgumentException("Invalid invocation");
        var args = new ArrayList<String>();
        for (int i = 1; i < encoded.length();) {
            int colon = encoded.indexOf(':', i);
            int size = Integer.parseInt(encoded, i, colon, 10);
            int start = colon + 1;
            args.add(encoded.substring(start, start + size));
            i = start + size;
        }
        return args.toArray(String[]::new);
    }
}
