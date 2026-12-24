package com.claw.cli;

import com.claw.core.permission.PermissionLevel;
import com.claw.core.trace.RunTrace;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import static org.junit.jupiter.api.Assertions.*;

class CliTest {
    @TempDir Path work;
    private final ObjectMapper json = new ObjectMapper();

    private JsonNode cli(int code, String input, String... args) throws Exception {
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        int actual = ClawApplication.run(args,new ByteArrayInputStream(input.getBytes()),
                new PrintStream(stdout),new PrintStream(stderr),false);
        assertEquals(code,actual,stderr.toString() + stdout);
        assertEquals(1,stdout.toString().lines().count());
        return json.readTree(stdout.toString());
    }

    @Test void jsonAndStdin() throws Exception {
        Files.writeString(work.resolve("demo.txt"),"x");
        var response = cli(0,"read","--demo","--json","-d",work.toString(),"-p","--no-save","--no-trace");
        assertTrue(response.get("ok").asBoolean());
        assertTrue(response.get("answer").asText().contains("demo.txt"));
        assertFalse(cli(2,"","--json","--demo","--max-rounds","-1").get("ok").asBoolean());
        assertFalse(cli(2,"hello","--json","--demo","--permission","ask").get("ok").asBoolean());
    }

    @Test void modelSwitchKeepsSessionAndStreaming() {
        var ctx = ClawContext.create("demo","first",work,2,PermissionLevel.READ_ONLY,e -> {});
        var engine = ctx.engine();
        var output = new StringBuilder();
        engine.setOnToken(output::append);
        engine.chat("first");
        int before = output.length();
        var id = engine.getSessionId();
        ctx.setModel("new");
        assertEquals(id,ctx.engine().getSessionId());
        assertEquals(4,ctx.engine().messageCount());
        assertEquals(work,ctx.config().workingDirectory());
        assertEquals(2,ctx.config().maxToolRounds());
        ctx.engine().chat("second");
        assertTrue(output.length()>before);
        ctx.clearConversation();
        assertNotEquals(id,ctx.engine().getSessionId());
        assertEquals(0,ctx.engine().messageCount());
    }

    @Test void safeIdResolution() throws Exception {
        Files.createFile(work.resolve("abcd1111-0000-0000-0000-000000000000.json"));
        Files.createFile(work.resolve("abcd2222-0000-0000-0000-000000000000.json"));
        assertThrows(IllegalArgumentException.class,() -> SessionStore.resolve(work,"abcd","json"));
        assertThrows(IllegalArgumentException.class,() -> SessionStore.resolve(work,"../abc","json"));
        assertTrue(SessionStore.resolve(work,"abcd1","json").getFileName().toString().startsWith("abcd1111"));
    }

    @Test void childUsesFileReadsAndReportsParent() throws Exception {
        var events = new CopyOnWriteArrayList<RunTrace.Event>();
        var ctx = ClawContext.create("demo","demo",work,2,PermissionLevel.ASK,events::add);
        var call = new com.claw.core.model.ToolCall("abc","dispatch_agents",Map.of("tasks",List.of(
                Map.of("name","first","task","scan"),Map.of("name","second","task","scan"))));
        var result = ctx.createToolExecutor().execute(call,"parent");
        assertTrue(result.content().contains("[first]"));
        assertTrue(result.content().contains("[second]"));
        assertEquals(2,events.stream().map(RunTrace.Event::runId).distinct().count());
        assertTrue(events.stream().allMatch(e -> "parent".equals(e.parentId())));
        assertEquals(2,events.stream().filter(e -> e.event().equals("ToolCallFinished")).count());
    }
}
