package com.claw.tools;

import com.claw.tools.builtin.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Duration;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class ToolRuntimeTest {
    @TempDir Path dir;
    ToolRegistry registry = new ToolRegistry();

    @Test void grepThenPatch() throws Exception {
        registry.register(new GrepTool(dir));
        registry.register(new EditTool(dir));
        registry.register(new WriteFileTool(dir));
        registry.register(new FindTool(dir));
        registry.register(new ReadFileTool(dir));
        assertFalse(registry.run("write_file", Map.of("path","src/a.java","content","one\n二\nthree")).failed());
        Files.writeString(dir.resolve("b.java"), "跳过");
        Files.createDirectories(dir.resolve(".hidden"));
        Files.writeString(dir.resolve(".hidden/a.java"), "one");
        String matches = registry.execute("find", Map.of("glob","**/*.java"));
        assertEquals(2, matches.lines().count());
        assertTrue(matches.contains("b.java"));
        String grep = registry.execute("grep", Map.of("pattern","二","fileGlob","src/*.java"));
        assertTrue(grep.contains("a.java:2:二"));
        assertFalse(registry.run("edit", Map.of("path","src/a.java","oldText","二","newText","two")).failed());
        assertEquals("one\ntwo\nthree", Files.readString(dir.resolve("src/a.java")));
        assertEquals("2|two\n... (truncated, continue at offset 3)\n",
                registry.execute("read_file", Map.of("path","src/a.java","offset",2,"limit",1)));
        assertTrue(registry.run("edit", Map.of("path","src/a.java","oldText","o","newText","x")).failed());
    }

    @Test void rejectEscapeAndSymlinks() throws Exception {
        Path work = Files.createDirectory(dir.resolve("work"));
        Files.createSymbolicLink(work.resolve("link"), dir);
        registry.register(new WriteFileTool(work));
        for (String path : new String[]{"../outside", "link/outside", ".claw-java/config", ".git/config",
                dir.resolve("outside").toString()}) {
            assertEquals("permission", registry.run("write_file", Map.of("path",path,"content","bad")).errorType());
        }
        assertFalse(Files.exists(dir.resolve("outside")));
    }

    @Test void schema() throws Exception {
        registry.register(new ReadFileTool(dir));
        assertEquals("unknown", registry.run("missing", Map.of()).errorType());
        assertEquals("validation", registry.run("read_file", Map.of()).errorType());
        assertEquals("validation", registry.run("read_file", Map.of("path","x","limit","1")).errorType());
    }

    @Test void shellDrainsBothStreamsAndReportsFailure() throws Exception {
        registry.register(new BashTool(dir));
        var out = registry.run("bash", Map.of("command","head -c 500000 /dev/zero; pwd >&2; exit 7"));
        assertTrue(out.truncated());
        assertEquals(7, out.exitCode());
        assertTrue(out.failed());
        assertTrue(out.stderr().contains(dir.toString()));
        assertTrue(out.stdout().length() < 52000);
    }

    @Test void timeoutCancelsWorker() throws Exception {
        registry.register(new BashTool(dir) {
            @Override public Duration timeout() { return Duration.ofMillis(300); }
        });
        var result = registry.run("bash", Map.of("command","sleep 0.7; touch late"));
        assertEquals("timeout", result.errorType());
        Thread.sleep(800);
        assertFalse(Files.exists(dir.resolve("late")));
    }

    @Test void webRejectsNonPublicUrls() throws Exception {
        registry.register(new WebFetchTool());
        for (String url : new String[]{"file:///etc/hosts","http://127.0.0.1","http://[::1]",
                "http://[fc00::1]","http://169.254.169.254","http://0.0.0.0"}) {
            assertTrue(registry.run("web_fetch", Map.of("url",url)).failed());
        }
    }
}
