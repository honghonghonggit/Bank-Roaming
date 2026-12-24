package dev.bankroaming;

import dev.bankroaming.sim.SimMain;
import java.util.Arrays;

public final class App {
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("sim")) SimMain.main(Arrays.copyOfRange(args, 1, args.length));
    }
}
