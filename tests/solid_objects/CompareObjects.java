package org.loa.companion.core;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * The check of the generation, for files that the real programs have written.
 * Arguments: the extractor's folder, the finished folder, the table of doors,
 * the maps without terrain.
 */
public final class CompareObjects {
    public static void main(String[] args) throws Exception {
        List<Integer> maps = new ArrayList<>();
        for (int at = 3; at < args.length; at++) {
            maps.add(Integer.valueOf(args[at]));
        }
        Path raw = Paths.get(args[0]);
        try {
            System.out.println("COMPLETE " + SolidObjects.verify(raw,
                    Paths.get(args[1]), Paths.get(args[2]), maps).summary());
        } catch (java.io.IOException exc) {
            System.out.println("REFUSED " + exc.getMessage());
        }
    }
}
