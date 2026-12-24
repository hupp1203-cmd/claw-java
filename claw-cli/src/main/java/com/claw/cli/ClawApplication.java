package com.claw.cli;

import com.claw.core.*;
import com.claw.core.model.Message;
import com.claw.core.permission.PermissionLevel;
import com.claw.core.trace.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;

/** CLI entry point. Non-interactive stdout contains only the requested response. */
public final class ClawApplication {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String HELP = """
            Claw-Java  •  Java 21 coding assistant
            Usage: claw [options]                       interactive session
                   claw -p "question" [--json]           single request
                   cat prompt.txt | claw [--json]        read stdin
                   claw eval <file|dir> [--json]        run offline behavior tests
                   claw doctor | sessions | runs         inspect local setup and history
                   claw replay <id|last> [--markdown] [--from-step N] [--dry-run]

              -d, --workdir DIR        workspace root (paths with spaces supported)
              -p, --print PROMPT       answer once, use - for stdin
              --image FILE             send one workspace screenshot with a batch prompt
              --json                   one JSON result on stdout
              --provider NAME          anthropic, openai, deepseek, deepseek-openai
              --model NAME             override configured model
              --permission MODE        ask, read-only, none, allow-all
                                       defaults: interactive ask, batch read-only
              --mcp-config FILE       launch trusted local stdio MCP servers
              --allow edit,write_file  add named tools to read-only mode
              --fork                   branch a resumed session without overwriting it
              --resume ID              restore matching session (prefix or last)
              --max-rounds N           tool rounds (default 25)
              --timeout SECONDS        batch deadline, including tools and retries
              --budget N               estimated input tokens (default 64000)
              --verbose                emit tool and retry events to stderr
              --no-save                do not save conversation content
              --no-trace               do not write run metadata
              --demo                   offline file scan, no API key needed
              -V, --version            show build version
              -h, --help               show usage
            """;

    public static void main(String[] args) {
        int code = run(args,System.in,System.out,System.err,System.console() != null);
        if (code != 0) System.exit(code);
    }

    static int run(String[] args, InputStream input, PrintStream out, PrintStream err, boolean tty) {
        boolean json = Arrays.asList(args).contains("--json");
        try {
            return execute(args,input,out,err,tty);
        } catch (Exception e) {
            int code = switch (e) {
                case CancellationException ignored -> 130;
                case InterruptedException ignored -> 130;
                case java.util.concurrent.TimeoutException ignored -> 124;
                case IllegalArgumentException ignored -> 2;
                default -> 1;
            };
            String message = Objects.toString(e.getMessage(),e.getClass().getSimpleName());
            if (json) out.println(JSON.valueToTree(Map.of("ok",false,"error",message,"exitCode",code)));
            else err.println("claw: " + message);
            return code;
        }
    }

    private static int execute(String[] args, InputStream input, PrintStream out, PrintStream err, boolean tty)
            throws IOException, InterruptedException, java.util.concurrent.TimeoutException {
        String image = null;
        String workdir = null, prompt = null, provider = null, model = null, resume = null, permission = null;
        boolean fork = false, save = true, trace = true, verbose = false, json = false, markdown = false;
        var grants = new TreeSet<String>();
        Path eval = null, mcp = null;
        String command = "chat", replayId = "last";
        int timeout = 0;
        int rounds = AgentConfig.DEFAULT_MAX_TOOL_ROUNDS, budget = ContextBuilder.DEFAULT_INPUT_BUDGET, from = 1;
        var options = new ArrayDeque<>(Arrays.asList(args));
        while (!options.isEmpty()) {
            String option = options.removeFirst();
            if (option.startsWith("-") && option.contains("=")) {
                int equals = option.indexOf('=');
                options.addFirst(option.substring(equals + 1));
                option = option.substring(0,equals);
            }
            switch (option) {
                case "-V","--version" -> {
                    String version = ClawApplication.class.getPackage().getImplementationVersion();
                    out.println("Claw-Java " + Objects.requireNonNullElse(version,"dev"));
                    return 0;
                }
                case "-h","--help" -> { out.print(HELP); return 0; }
                case "-d","--workdir" -> workdir = value(options,option);
                case "-p","--print" -> prompt = !tty && (options.isEmpty() || options.getFirst().startsWith("--"))
                        ? "-" : value(options,option);
                case "--image" -> {
                    if (image != null) throw new IllegalArgumentException("Only one image per prompt");
                    image = value(options,option);
                }
                case "--provider" -> provider = value(options,option);
                case "--model" -> model = value(options,option);
                case "--demo" -> provider = "demo";
                case "--fork" -> fork = true;
                case "--resume" -> resume = value(options,option);
                case "--mcp-config" -> mcp = Path.of(value(options,option));
                case "--allow" -> grants.addAll(List.of(value(options,option).split(",",-1)));
                case "--permission" -> permission = value(options,option);
                case "--max-rounds" -> rounds = positive(options,option,1000);
                case "--timeout" -> timeout = positive(options,option,86400);
                case "--budget" -> budget = positive(options,option,10_000_000);
                case "--json" -> json = true;
                case "--no-save" -> save = false;
                case "--no-trace" -> trace = false;
                case "--verbose","--debug" -> verbose = true;
                case "--trace" -> {
                    command = "replay";
                    replayId = value(options,option);
                }
                case "eval" -> {
                    command = option;
                    eval = Path.of(value(options,option));
                }
                case "doctor","sessions","runs" -> command = option;
                case "replay" -> {
                    command = option;
                    if (!options.isEmpty() && !options.getFirst().startsWith("-")) replayId = options.removeFirst();
                }
                case "--from-step" -> from = positive(options,option,Integer.MAX_VALUE);
                case "--markdown" -> markdown = true;
                case "--dry-run" -> {
                    if (!"replay".equals(command)) throw new IllegalArgumentException("--dry-run is for replay only");
                }
                default -> throw new IllegalArgumentException("Unknown option: " + option + ". See --help.");
            }
        }

        if (command.equals("eval")) {
            var report = EvalRunner.run(eval);
            if (json) out.println(JSON.writeValueAsString(report));
            else {
                for (var r : report.results()) {
                    out.printf("%-5s %-25s %d calls  %d tools  %d retries  %dms  %s%n",
                            r.passed() ? "PASS" : "FAIL",r.id(),r.providerCalls(),r.toolCalls(),r.retries(),
                            r.durationMs(),String.join(", ",r.problems()));
                }
                out.printf("%d/%d passed%n",report.passed(),report.total());
            }
            return report.passed() == report.total() ? 0 : 1;
        }
        if (command.equals("replay")) {
            var report = RunReport.render(replayId,from,markdown);
            if (json) out.println(JSON.writeValueAsString(Map.of("report",report)));
            else out.print(report);
            return 0;
        }
        if (command.equals("runs")) {
            var recent = RunReport.recent();
            if (json) out.println(JSON.writeValueAsString(recent));
            else for (var run : recent) out.println(run.line());
            return 0;
        }
        if (command.equals("sessions")) {
            var sessions = SessionStore.list();
            if (json) out.println(JSON.writeValueAsString(sessions));
            else for (var info : sessions)
                out.printf("%s  %s  %s  %d messages%n",info.id(),info.time(),info.model(),info.messageCount());
            return 0;
        }

        if (workdir == null) workdir = System.getProperty("claw.workdir",ClawConfig.trusted("claw.workdir","."));
        Path directory = Path.of(workdir).toRealPath();
        if (!Files.isDirectory(directory)) throw new IllegalArgumentException("Expected workspace directory: " + workdir);
        if (command.equals("doctor")) {
            Map<String,Object> details = new LinkedHashMap<>();
            details.put("java",System.getProperty("java.version"));
            details.put("workspace",directory.toString());
            details.put("writable",Files.isWritable(directory));
            details.put("config",ClawConfig.USER_CONFIG.toString());
            details.put("providers",ClawContext.availableProviders());
            details.put("tokenizer",TokenCounter.isAccurate() ? "CL100K_BASE (estimate)" : "character estimate");
            if (json) out.println(JSON.writeValueAsString(details));
            else details.forEach((k,v) -> out.println(k + ": " + v));
            return 0;
        }
        boolean interactive = prompt == null && tty && !json;
        if (interactive && image != null) throw new IllegalArgumentException("--image requires -p or stdin");
        if (interactive && timeout != 0) throw new IllegalArgumentException("--timeout requires batch mode");
        if (!interactive && (prompt == null || prompt.equals("-"))) {
            if (tty && prompt == null) throw new IllegalArgumentException("--json requires -p or piped input");
            byte[] bytes = input.readNBytes(1_048_577);
            if (bytes.length > 1_048_576) throw new IllegalArgumentException("Prompt exceeds 1 MiB");
            prompt = new String(bytes,StandardCharsets.UTF_8);
        }
        if (!interactive && prompt.isBlank()) throw new IllegalArgumentException("Empty prompt. See --help.");
        if (!grants.isEmpty() && permission == null) permission = "read-only";
        var level = permission == null ? (interactive ? PermissionLevel.ASK : PermissionLevel.READ_ONLY)
                : parseLevel(permission);
        if (!interactive && level == PermissionLevel.ASK)
            throw new IllegalArgumentException("ask needs an interactive terminal");
        if (fork && resume == null) throw new IllegalArgumentException("--fork requires --resume ID");
        var saved = resume == null ? null : SessionStore.load(resume);
        if (saved != null) {
            if (provider == null) provider = saved.provider();
            if (model == null) model = saved.model();
        }
        Consumer<RunTrace.Event> sink = trace ? new JsonlTraceSink(RunReport.DIRECTORY) : event -> {};
        if (verbose) sink = sink.andThen(event -> err.printf("[%dms] %s %s%n",
                event.elapsedMs(),event.event(),event.detail()));
        var context = ClawContext.create(provider,model,directory,rounds,level,sink);
        context.engine().setInputBudget(budget);
        if (saved != null) SessionStore.restore(context,saved);
        if (fork) context.fork();
        if (image != null && !Set.of("anthropic","openai").contains(context.config().provider()))
            throw new IllegalArgumentException("Image input requires a vision-capable OpenAI or Anthropic model");
        try (var servers = new com.claw.tools.mcp.McpServers()) {
            if (mcp != null) {
                if (level == PermissionLevel.NONE || context.provider() instanceof DemoProvider)
                    throw new IllegalArgumentException("MCP disabled for demo and permission none");
                servers.load(mcp,directory,context.toolRegistry());
            }
            if (!grants.isEmpty()) {
                for (String tool : grants)
                    if (context.toolRegistry().get(tool) == null) throw new IllegalArgumentException("Unknown tool: " + tool);
                context.permissions().grant(grants);
            }
            if (interactive) {
                new ClawRepl(context,save).start();
                return 0;
            }
            var engine = context.engine();
            Message inputMessage = image == null ? Message.user(prompt) : Attachment.load(directory,image,prompt);
            String answer = BatchRun.chat(engine,inputMessage,timeout);
            if (save) SessionStore.save(context);
            if (json) {
                var result = new LinkedHashMap<String,Object>();
                result.put("ok",true);
                result.put("answer",answer);
                result.put("provider",context.config().provider());
                result.put("model",context.model());
                result.put("runId",engine.lastRunId());
                result.put("sessionId",engine.getSessionId());
                result.put("estimatedTokens",engine.estimatedTokens());
                result.put("usage",context.usageSummary());
                result.put("tasks",engine.getConversation().tasks().items());
                out.println(JSON.writeValueAsString(result));
            } else out.println(answer);
            return 0;
        }
    }

    static PermissionLevel parseLevel(String mode) {
        return switch (mode) {
            case "ask" -> PermissionLevel.ASK;
            case "none" -> PermissionLevel.NONE;
            case "read-only" -> PermissionLevel.READ_ONLY;
            case "allow-all" -> PermissionLevel.ALLOW_ALL;
            default -> throw new IllegalArgumentException("Expected ask, read-only, none or allow-all");
        };
    }

    private static int positive(Deque<String> options, String key, int max) {
        int n = Integer.parseInt(value(options,key));
        if (n < 1 || n > max) throw new IllegalArgumentException(key + " must be between 1 and " + max);
        return n;
    }
    private static String value(Deque<String> options, String key) {
        if (options.isEmpty() || options.getFirst().isBlank()) throw new IllegalArgumentException("Missing " + key);
        return options.removeFirst();
    }
}
