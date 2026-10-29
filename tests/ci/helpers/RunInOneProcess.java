import io.github.dcc5480.dragonbackup.core.cli.Main;

import java.util.ArrayList;
import java.util.List;

/** Runs several CLI commands, separated by "--then", one after another in this one process (run with the engine jar). */
public class RunInOneProcess {
    public static void main(String[] args) {
        List<String> command = new ArrayList<>();
        for (int i = 0; i <= args.length; i++) {
            if (i < args.length && !args[i].equals("--then")) {
                command.add(args[i]);
                continue;
            }
            int code = Main.run(command.toArray(new String[0]), System.out, System.err);
            if (code != 0) {
                System.exit(code);
            }
            command.clear();
        }
    }
}
