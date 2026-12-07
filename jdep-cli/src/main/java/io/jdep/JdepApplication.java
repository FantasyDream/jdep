package io.jdep;

import io.jdep.cli.JdepCommand;
import io.jdep.resolver.maven.MavenExecutor;
import picocli.CommandLine;

public final class JdepApplication {
    private JdepApplication() {
    }

    public static void main(String[] args) {
        CommandLine commandLine = new CommandLine(new JdepCommand());
        commandLine.setCaseInsensitiveEnumValuesAllowed(true);
        commandLine.setExecutionStrategy(parseResult -> {
            Log.verbose = hasVerbose(parseResult);
            return new CommandLine.RunLast().execute(parseResult);
        });
        commandLine.setParameterExceptionHandler((ex, parsed) -> {
            CommandLine cmd = ex.getCommandLine();
            String message = ex.getMessage() == null ? ex.toString() : ex.getMessage();
            System.err.println(message);
            if ("sync".equals(cmd.getCommandName())
                    && (message.contains("Unknown option") || message.contains("Unmatched argument"))) {
                System.err.println(MavenExecutor.MVN_ARGS_HINT);
            } else {
                cmd.usage(System.err);
            }
            return 2;
        });
        commandLine.setExecutionExceptionHandler((ex, cmd, parseResult) -> {
            String message = ex.getMessage() == null ? ex.toString() : ex.getMessage();
            System.err.println(message);
            if (Log.verbose) {
                ex.printStackTrace(System.err);
            }
            return 1;
        });
        int code = commandLine.execute(args);
        System.exit(code);
    }

    private static boolean hasVerbose(CommandLine.ParseResult result) {
        if (result.hasMatchedOption("-v") || result.hasMatchedOption("--verbose")) {
            return true;
        }
        return result.subcommand() != null && hasVerbose(result.subcommand());
    }
}
