package dev.bankroaming;

import dev.bankroaming.sim.SimMain;
import java.util.Arrays;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 하나의 jar를 역할만 바꿔 띄운다: --role=bank, --role=hub, 또는 sim. */
@SpringBootApplication
public class App {
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("sim")) SimMain.main(Arrays.copyOfRange(args, 1, args.length));
        else SpringApplication.run(App.class, args);
    }
}
