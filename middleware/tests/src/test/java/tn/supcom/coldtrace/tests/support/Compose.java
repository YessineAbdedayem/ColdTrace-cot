package tn.supcom.coldtrace.tests.support;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Drives Docker Compose and container commands through the docker CLI (ProcessBuilder), the way the
 * former phase-a-integration.cjs did with execFileSync. It is used only by the phase-a suite, which
 * owns an isolated Compose project with its own volumes, credentials and ports.
 */
public final class Compose {

    private final Path root;
    private final String project;
    private final Map<String, String> env;
    private final List<String> baseArgs;

    public Compose(Path root, String project, List<Path> files, Map<String, String> env) {
        this.root = root;
        this.project = project;
        this.env = env;
        this.baseArgs = new ArrayList<>(List.of("compose", "-p", project));
        for (Path f : files) {
            baseArgs.add("-f");
            baseArgs.add(f.toString());
        }
    }

    public String project() {
        return project;
    }

    /** Runs a compose subcommand (up, down, stop, start, restart, logs, cp, config, run...). */
    public String compose(String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("docker");
        cmd.addAll(baseArgs);
        cmd.addAll(List.of(args));
        return docker(cmd);
    }

    /** Runs a command inside a service container: compose exec -T &lt;service&gt; &lt;command...&gt;. */
    public String exec(String service, String... command) {
        List<String> args = new ArrayList<>(List.of("exec", "-T", service));
        args.addAll(List.of(command));
        return compose(args.toArray(new String[0]));
    }

    private String docker(List<String> cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(root.toFile());
            pb.environment().putAll(env);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = readFully(p.getInputStream());
            int code = p.waitFor();
            if (code != 0) {
                throw new RuntimeException("Command failed (" + code + "): " + String.join(" ", cmd)
                        + "\n" + out);
            }
            return out;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Command failed: " + String.join(" ", cmd) + " - " + e.getMessage(), e);
        }
    }

    private static String readFully(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        in.transferTo(buf);
        return buf.toString(StandardCharsets.UTF_8);
    }
}
