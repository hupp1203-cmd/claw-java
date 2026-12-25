package com.claw.cli;

import com.claw.core.permission.PermissionManager.Decision;
import com.claw.core.model.TaskBoard;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jline.reader.*;
import org.jline.reader.impl.completer.StringsCompleter;
import org.jline.terminal.*;
import java.io.*;
import java.util.Locale;
import java.util.concurrent.CancellationException;

public class ClawRepl {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String HELP = """
            /usage               Provider-reported tokens since opening this session
            /context             Show session, workspace, input budget and model
            /model [name]        Show or change model, keeping history
            /permissions [mode]  ask | read-only | none | allow-all | reset
            /tools               Show installed tools
            /pin [text]          Pin a fact, or list pins
            /unpin <number>      Remove a pin
            /tasks               Show checklist, or use add TEXT, start N, done N, remove N
            /changes             List recent file tool changes, newest first
            /diff [number]       Preview a recorded change
            /undo                Undo the last file tool change if still safe
            /compact             Summarize older turns, keeping first request and latest turn
            /resume [id|last]    List or restore sessions
            /runs                List recent runs and tool errors
            /debug [id|last]     Inspect a run without executing anything
            /fork                Continue in a new session, preserving the original
            /clear               Begin a new session
            /help                Show commands
            /exit, /quit         Exit (Ctrl-C cancels the current run)
            """;
    private final ClawContext context;
    private final boolean save;
    private Terminal terminal;
    private LineReader reader;

    public ClawRepl(ClawContext context) { this(context,true); }
    public ClawRepl(ClawContext context, boolean save) {
        this.context = context;
        this.save = save;
    }

    public void start() {
        try (Terminal term = TerminalBuilder.builder().system(true).build()) {
            terminal = term;
            reader = LineReaderBuilder.builder().terminal(term)
                    .variable(LineReader.HISTORY_SIZE,200)
                    .option(LineReader.Option.HISTORY_IGNORE_DUPS,true)
                    .option(LineReader.Option.HISTORY_IGNORE_SPACE,true)
                    .completer(new StringsCompleter("/help","/tools","/exit","/model","/fork","/clear","/compact",
                            "/usage","/tasks","/changes","/diff","/undo","/context","/permissions","/pin","/unpin","/resume","/debug","/runs","/replay")).build();
            context.permissions().setPrompt(this::approve);
            context.setDisplay(event -> {
                String prefix = event.parentId() == null ? "" : "child " + event.runId().substring(0,8) + " ";
                switch (event.event()) {
                    case "ToolCallStarted" -> print("\n  → " + prefix + event.tool());
                    case "ToolCallFinished" -> print("  ← " + prefix + event.tool() + " · " + event.status());
                    case "RetryScheduled" -> print("  ↻ " + prefix + event.detail());
                    case "CompactionFinished" -> print("  · Context compacted · " + event.detail());
                }
            });
            context.engine().setOnToken(token -> {
                term.writer().print(safe(token));
                term.flush();
            });
            print("🦞 Claw-Java  ·  " + context.config().provider() + "  ·  " + context.model()
                    + "  ·  " + context.permissions().getLevel()
                    + (context.permissions().grants().isEmpty() ? "" : " + " + context.permissions().grants()));
            print(context.config().workingDirectory() + "\n/help for commands  ·  Ctrl-C to cancel");
            while (true) {
                try {
                    String line = reader.readLine(context.model() + "> ").strip();
                    while (line.endsWith("\\")) line = line.substring(0,line.length()-1) + "\n" + reader.readLine("... ");
                    if (line.isBlank()) continue;
                    if (line.equals("/exit") || line.equals("/quit")) break;
                    if (line.startsWith("/")) command(line);
                    else run(line);
                } catch (UserInterruptException e) {
                    print("^C");
                } catch (EndOfFileException e) {
                    break;
                } catch (Exception e) {
                    print("Error: " + e.getMessage());
                }
            }
            print("Goodbye!");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void command(String line) throws IOException, InterruptedException {
        var engine = context.engine();
        var conv = engine.getConversation();
        var parts = line.split("\\s+",2);
        String arg = parts.length == 2 ? parts[1].strip() : "";
        switch (parts[0]) {
            case "/help" -> print(HELP);
            case "/tools" -> context.toolRegistry().listAll().forEach(tool ->
                    print("  " + tool.name() + (tool.readOnly() ? " [read]  " : "  ") + tool.description()));
            case "/usage" -> {
                var info = context.usageSummary();
                print("Usage reported for " + info.get("reported") + "/" + info.get("responses")
                        + " responses since opening this session.");
                if (!info.get("reported").equals(0)) print(info.get("tokens").toString());
            }
            case "/context" -> {
                print("Session " + engine.getSessionId() + "\nWorkspace " + context.config().workingDirectory());
                print(context.config().provider() + " / " + context.model() + "  ·  " + engine.messageCount()
                        + " messages  ·  ~" + engine.estimatedTokens() + " / " + engine.inputBudget()
                        + " input tokens  ·  " + conv.pins().size() + " pins");
            }
            case "/model" -> {
                if (!arg.isBlank()) {
                    context.setModel(arg);
                    persist();
                }
                print("Model: " + context.model() + "  ·  suggestions: " + context.provider().supportedModels());
            }
            case "/permissions" -> {
                var pm = context.permissions();
                if (arg.equals("reset")) pm.reset();
                else if (!arg.isBlank()) pm.setLevel(ClawApplication.parseLevel(arg));
                print("Permissions: " + pm.getLevel() + "  " + pm.rules()
                        + "  grants=" + pm.grants() + "  scoped=" + pm.scopedGrants());
            }
            case "/fork" -> {
                context.fork();
                persist();
                print("Branched session " + engine.getSessionId());
            }
            case "/clear" -> {
                context.clearConversation();
                print("New session. Temporary tool rules cleared.");
            }
            case "/pin" -> {
                if (!arg.isBlank()) {
                    conv.pin(arg);
                    persist();
                }
                var pins = conv.pins();
                if (pins.isEmpty()) print("No pins.");
                for (int i = 0; i < pins.size(); i++) print((i+1) + ". " + pins.get(i));
            }
            case "/unpin" -> {
                conv.unpin(Integer.parseInt(arg)-1);
                persist();
                print("Pin removed.");
            }
            case "/tasks" -> {
                var tasks = conv.tasks();
                if (!arg.isEmpty()) {
                    String[] change = arg.split("\\s+",2);
                    if (change.length < 2) throw new IllegalArgumentException("Use /tasks add TEXT, start N, done N or remove N");
                    switch (change[0]) {
                        case "add" -> tasks.add(change[1]);
                        case "start" -> tasks.change(Integer.parseInt(change[1]),TaskBoard.Status.active);
                        case "done" -> tasks.change(Integer.parseInt(change[1]),TaskBoard.Status.done);
                        case "remove" -> tasks.change(Integer.parseInt(change[1]),null);
                        default -> throw new IllegalArgumentException("Expected add, start, done or remove");
                    }
                    persist();
                }
                print(tasks.render());
            }
            case "/changes" -> {
                var changes = context.history().list();
                if (changes.isEmpty()) print("No recorded file changes.");
                for (int i = 0; i < changes.size(); i++) print((i+1) + ". " + changes.get(i));
            }
            case "/diff" -> print(context.history().diff(arg.isBlank() ? 1 : Integer.parseInt(arg)));
            case "/undo" -> {
                String result = context.history().undo();
                print(result);
                if (result.startsWith("Undone:")) {
                    conv.addMessage(com.claw.core.model.Message.user("Local workspace update: " + result));
                    persist();
                }
            }
            case "/compact" -> run(null);
            case "/resume" -> {
                if (arg.isBlank()) {
                    var sessions = SessionStore.list();
                    if (sessions.isEmpty()) print("No saved sessions.");
                    for (var s : sessions) print(s.shortId() + "  " + s.time() + "  " + s.model()
                            + "  " + s.messageCount() + " messages");
                } else {
                    var saved = SessionStore.load(arg);
                    SessionStore.restore(context,saved);
                    print("Restored " + saved.id() + "  ·  " + engine.messageCount() + " messages");
                }
            }
            case "/runs" -> {
                var recent = RunReport.recent();
                if (recent.isEmpty()) print("No recorded runs.");
                for (var entry : recent) print(entry.line());
            }
            case "/debug","/replay" -> {
                String id = (arg.isBlank() || arg.equals("last")) ? engine.lastRunId() : arg;
                print(RunReport.render(id == null ? "last" : id,1,false));
            }
            default -> print("Unknown command. Type /help.");
        }
    }

    private Decision approve(com.claw.core.model.ToolCall call) {
        print("\nTool request: " + call.name() + " " + JSON.valueToTree(call.arguments()));
        switch (call.name()) {
            case "bash" -> print("Bash can access files outside the workspace. Always = this exact command.");
            case "edit","write_file" -> print("Always = this tool on this path.");
            case "web_fetch" -> print("Always = this URL, including its redirects.");
            default -> print("Always = this tool for the rest of the session.");
        }
        try {
            return switch (reader.readLine("Allow? [y/N/always/never] ").trim().toLowerCase(Locale.ROOT)) {
                case "y","yes" -> Decision.YES;
                case "always" -> Decision.ALWAYS;
                case "never" -> Decision.NEVER;
                default -> Decision.NO;
            };
        } catch (UserInterruptException | EndOfFileException e) {
            throw new CancellationException();
        }
    }

    private void run(String prompt) {
        Thread owner = Thread.currentThread();
        var previous = terminal.handle(Terminal.Signal.INT, signal -> owner.interrupt());
        try {
            if (prompt == null) {
                var summary = context.engine().compactWithSummary();
                print(summary == null ? "No older turns to compact." : "Compacted older history.");
            } else {
                context.engine().chat(prompt);
                print("");
            }
        } catch (CancellationException e) {
            Thread.interrupted();
            print("\nCancelled. Check side effects before retrying.");
        } finally {
            terminal.handle(Terminal.Signal.INT,previous);
            Thread.interrupted();
            persist();
        }
    }

    private void persist() {
        if (!save) return;
        try {
            String before = context.engine().getSessionId();
            SessionStore.save(context);
            if (!before.equals(context.engine().getSessionId()))
                print("Session changed elsewhere. Saved a new branch " + context.engine().getSessionId());
        } catch (IOException e) {
            print("Session save failed: " + e.getMessage());
        }
    }

    private void print(String text) {
        terminal.writer().println(safe(text));
        terminal.flush();
    }

    private static String safe(String text) {
        return text.replaceAll("[\\p{Cc}&&[^\\n\\t]]","")
                .replaceAll("[\\u202a-\\u202e\\u2066-\\u2069]","");
    }
}
