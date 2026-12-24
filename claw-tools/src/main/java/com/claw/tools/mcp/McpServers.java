package com.claw.tools.mcp;

import com.claw.tools.Tool;
import com.claw.tools.ToolRegistry;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Explicitly enabled local stdio MCP clients. No shell interpolation or configuration auto-discovery. */
public final class McpServers implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Set<String> VERSIONS = Set.of("2024-11-05","2025-03-26","2025-06-18");
    private final List<Client> clients = new ArrayList<>();

    public void load(Path config, Path root, ToolRegistry registry) throws IOException, InterruptedException {
        if (!Files.isRegularFile(config) || Files.size(config) > 256 * 1024)
            throw new IOException("Expected an MCP JSON config up to 256 KiB");
        JsonNode servers = JSON.readTree(config.toFile()).path("mcpServers");
        if (!servers.isObject() || servers.isEmpty() || servers.size() > 8)
            throw new IOException("Expected 1–8 entries under mcpServers");
        var entries = servers.fields();
        var tools = new LinkedHashMap<String,Tool>();
        while (entries.hasNext()) {
            var entry = entries.next();
            var name = entry.getKey();
            if (!name.matches("[a-zA-Z0-9_-]{1,32}")) throw new IOException("Invalid MCP server name");
            var client = new Client(name,entry.getValue(),root);
            clients.add(client);
            for (Tool tool : client.discover()) {
                if (registry.get(tool.name()) != null || tools.putIfAbsent(tool.name(),tool) != null)
                    throw new IOException("Duplicate MCP tool " + tool.name());
                if (tools.size() > 100) throw new IOException("MCP tool limit exceeded");
            }
        }
        tools.values().forEach(registry::register);
    }

    @Override public void close() {
        clients.forEach(Client::close);
        clients.clear();
    }

    private static final class Client {
        private final String name;
        private final Process process;
        private final BufferedInputStream input;
        private final OutputStream output;
        private int sequence;
        private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();

        Client(String name, JsonNode spec, Path root) throws IOException {
            this.name = name;
            var command = new ArrayList<String>();
            if (!spec.path("command").isTextual() || spec.path("command").asText().isBlank()
                    || (spec.has("args") && !spec.get("args").isArray()))
                throw new IOException("Expected command and optional args array for " + name);
            command.add(spec.get("command").asText());
            for (var arg : spec.path("args")) {
                if (!arg.isTextual()) throw new IOException("Expected string arguments for " + name);
                command.add(arg.asText());
            }
            ProcessBuilder pb = new ProcessBuilder(command).directory(root.toFile());
            pb.environment().keySet().retainAll(Set.of("PATH","HOME","USER","LANG","LC_ALL","TMPDIR","JAVA_HOME"));
            if (spec.has("env")) {
                if (!spec.path("env").isObject()) throw new IOException("Expected MCP env object");
                var env = spec.path("env").fields();
                while (env.hasNext()) {
                    var pair = env.next();
                    if (!pair.getValue().isTextual()) throw new IOException("Expected string env values");
                    pb.environment().put(pair.getKey(),pair.getValue().textValue());
                }
            }
            process = pb.redirectError(ProcessBuilder.Redirect.DISCARD).start();
            input = new BufferedInputStream(process.getInputStream());
            output = process.getOutputStream();
        }

        List<Tool> discover() throws IOException, InterruptedException {
            var hello = rpc("initialize",Map.of("protocolVersion","2025-06-18","capabilities",Map.of(),
                    "clientInfo", Map.of("name","claw-java","version","1.1")),10);
            if (!VERSIONS.contains(hello.path("protocolVersion").asText()))
                throw new IOException("Unsupported MCP version for " + name);
            send(Map.of("jsonrpc","2.0","method","notifications/initialized"));
            var tools = new ArrayList<Tool>();
            String cursor = "";
            for (int page = 0; page < 10; page++) {
                var result = rpc("tools/list", cursor.isEmpty() ? Map.of() : Map.of("cursor",cursor),10);
                if (!result.path("tools").isArray()) throw new IOException("Invalid MCP tool list");
                for (var definition : result.get("tools")) {
                    String original = definition.path("name").asText("");
                    String qualified = "mcp__" + name + "__" + original;
                    if (original.isEmpty() || !qualified.matches("[a-zA-Z0-9_-]{1,64}")
                            || !definition.path("inputSchema").isObject())
                        throw new IOException("Invalid MCP tool name or schema from " + name);
                    Map<String,Object> schema = JSON.convertValue(definition.get("inputSchema"),new TypeReference<>() {});
                    tools.add(new RemoteTool(this,qualified,original,definition.path("description").asText(original),schema));
                    if (tools.size()>100) throw new IOException("Too many MCP tools");
                }
                cursor = result.path("nextCursor").asText("");
                if (cursor.isEmpty()) return tools;
            }
            throw new IOException("Too many MCP tool list pages");
        }

        /** One request at a time per server. A cancelled stream is closed to avoid out-of-sync replies. */
        JsonNode rpc(String method, Map<String,?> params, int seconds)
                throws InterruptedException, IOException {
            lock.lockInterruptibly();
            try {
                return exchange(method,params,seconds);
            } finally {
                lock.unlock();
            }
        }

        private JsonNode exchange(String method, Map<String,?> params, int seconds)
                throws InterruptedException, IOException {
            if (!process.isAlive()) throw new IOException("MCP server stopped: " + name);
            int id = ++sequence;
            var request = new FutureTask<>(() -> {
                send(Map.of("jsonrpc","2.0","id",id,"method",method,"params",params));
                while (true) {
                    var response = read();
                    if (!"2.0".equals(response.path("jsonrpc").asText())) throw new IOException("Bad JSON-RPC version");
                    if (response.has("method")) {
                        if (response.has("id")) {
                            Object reply = "ping".equals(response.get("method").asText())
                                    ? Map.of("result",Map.of()) : Map.of("error",Map.of("code",-32601,"message","Unsupported"));
                            var message = JSON.valueToTree(reply);
                            var object = (com.fasterxml.jackson.databind.node.ObjectNode)message;
                            object.put("jsonrpc","2.0").set("id",response.get("id"));
                            send(object);
                        }
                        continue;
                    }
                    if (response.path("id").asInt(-1) != id) throw new IOException("Unexpected MCP response ID");
                    return response;
                }
            });
            // Java 21 native process pipe reads can pin all virtual thread carriers.
            Thread.ofPlatform().daemon().name("claw-mcp-" + name).start(request);
            JsonNode response;
            try {
                response = request.get(seconds,TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                close();
                throw e;
            } catch (TimeoutException | ExecutionException e) {
                close();
                throw new IOException("MCP " + method + (e instanceof TimeoutException ? " timeout" : " failed"));
            } finally {
                request.cancel(true);
            }
            if (!response.path("result").isObject() || response.has("error"))
                throw new IOException("MCP server rejected " + method);
            return response.get("result");
        }

        private JsonNode read() throws IOException {
            var line = new ByteArrayOutputStream();
            for (int i = 0; i < 2 * 1024 * 1024; i++) {
                int b = input.read();
                if (b == -1) throw new EOFException();
                if (b == '\n') return JSON.readTree(line.toByteArray());
                line.write(b);
            }
            throw new IOException("Oversize MCP frame");
        }

        private void send(Object message) throws IOException {
            output.write(JSON.writeValueAsBytes(message));
            output.write('\n');
            output.flush();
        }

        void close() {
            if (!process.isAlive()) return;
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
    }

    private record RemoteTool(Client client, String name, String remoteName, String description,
                              Map<String,Object> parametersSchema) implements Tool {
        @Override public String execute(Map<String,Object> args) throws Exception {
            var result = client.rpc("tools/call",Map.of("name",remoteName,"arguments",args),30);
            var text = new StringJoiner("\n");
            for (var block : result.path("content")) {
                if (block.path("type").asText().equals("text")) text.add(block.path("text").asText());
            }
            if (text.length() == 0 && result.has("structuredContent")) text.add(result.get("structuredContent").toString());
            if (text.length() == 0) return "Error: No text or structured MCP result";
            String content = text.toString();
            if (content.length() > 50_000) content = content.substring(0,50_000) + "\n... (truncated)";
            return result.path("isError").asBoolean() ? "Error: " + content : content;
        }
    }
}
