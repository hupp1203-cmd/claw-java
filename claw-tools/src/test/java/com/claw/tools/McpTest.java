package com.claw.tools;

import com.claw.tools.mcp.McpServers;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class McpTest {
    @TempDir Path dir;
    private static final ObjectMapper JSON = new ObjectMapper();

    private Path config(String name) throws Exception {
        var server = Map.of("command",Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "args",List.of("-cp",System.getProperty("java.class.path"),Echo.class.getName()));
        return Files.writeString(dir.resolve("mcp.json"),JSON.writeValueAsString(Map.of("mcpServers",Map.of(name,server))));
    }

    @Test void discoveryAndInvocation() throws Exception {
        var tools = new ToolRegistry();
        try (var servers = new McpServers()) {
            servers.load(config("local"),dir,tools);
            var tool = tools.get("mcp__local__echo");
            assertNotNull(tool);
            assertFalse(tool.readOnly());
            assertEquals("hello",tools.execute(tool.name(),Map.of("text","hello")));
            assertEquals("validation",tools.run(tool.name(),Map.of()).errorType());
            assertTrue(tools.run(tool.name(),Map.of("text","fail")).failed());
        }
        assertTrue(tools.run("mcp__local__echo",Map.of("text","after close")).failed());
    }

    @Test void cancellationTerminatesServer() throws Exception {
        var tools = new ToolRegistry();
        try (var servers = new McpServers()) {
            servers.load(config("local"),dir,tools);
            var task = new FutureTask<>(() -> tools.run("mcp__local__echo",Map.of("text","block")));
            Thread worker = Thread.startVirtualThread(task);
            Path pid = dir.resolve("pid");
            for (int i=0;i<100 && !Files.exists(pid);i++) Thread.sleep(30);
            assertTrue(Files.exists(pid));
            worker.interrupt();
            assertThrows(ExecutionException.class, () -> task.get(2,TimeUnit.SECONDS));
            long id = Long.parseLong(Files.readString(pid));
            var process = ProcessHandle.of(id);
            if (process.isPresent()) process.get().onExit().get(3,TimeUnit.SECONDS);
        }
    }

    public static class Echo {
        public static void main(String[] args) throws Exception {
            var reader = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
            String line;
            while ((line = reader.readLine()) != null) {
                JsonNode rpc = JSON.readTree(line);
                if (!rpc.has("id")) continue;
                Object answer = switch (rpc.get("method").asText()) {
                    case "initialize" -> Map.of("protocolVersion","2025-06-18");
                    case "tools/list" -> Map.of("tools",List.of(Map.of("name","echo","inputSchema",Map.of(
                            "type","object","properties",Map.of("text",Map.of("type","string")),
                            "required",List.of("text")))));
                    case "tools/call" -> {
                        String text = rpc.at("/params/arguments/text").asText();
                        if ("block".equals(text)) {
                            Files.writeString(Path.of("pid"),Long.toString(ProcessHandle.current().pid()));
                            Thread.sleep(30_000);
                        }
                        yield Map.of("content",List.of(Map.of("type","text","text",text)),"isError","fail".equals(text));
                    }
                    default -> throw new IllegalArgumentException();
                };
                System.out.println(JSON.writeValueAsString(Map.of("jsonrpc","2.0","id",rpc.get("id"),"result",answer)));
            }
        }
    }
}
