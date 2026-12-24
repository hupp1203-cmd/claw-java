package com.claw.provider;

import com.claw.core.ProviderFailure;
import com.claw.core.model.Message;
import com.claw.core.model.ToolCall;
import okio.Buffer;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ProtocolTest {
    @Test void anthropicToolResultsAreMergedIntoUserBlock() throws Exception {
        var calls = List.of(new ToolCall("a","read",Map.of()),new ToolCall("b","read",Map.of()));
        var messages = List.of(Message.system("sys"),Message.user("ask"),
                new Message(Message.Role.ASSISTANT,"let me check",calls),
                Message.tool("a","ok"),Message.tool("b","[ERROR] bad"));
        var request = new ProviderRequest("test",messages,200,0.0,List.of());
        var body = RequestCodec.encode(request,true,true);
        assertEquals("sys",body.get("system").asText());
        var result = body.at("/messages/2");
        assertEquals("user",result.get("role").asText());
        assertEquals(2,result.get("content").size());
        assertTrue(result.at("/content/1/is_error").asBoolean());
        var open = RequestCodec.encode(request,false,false);
        assertEquals("a",open.at("/messages/3/tool_call_id").asText());
        assertEquals("let me check",open.at("/messages/2/content").asText());
        assertEquals(0.0,open.get("temperature").asDouble());
    }

    @Test void anthropicSse() throws Exception {
        var s = new Buffer().writeUtf8("""
                event: content_block_delta
                data: {"index":0,"delta":{"type":"text_delta","text":"开始"}}

                data: {"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"1","name":"find","input":{}}}

                data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\\"glob\\":"}}

                data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"\\"abc\\"}"}}

                data: {"type":"content_block_stop","index":1}

                data: {"type":"message_stop"}

                """);
        var tokens = new StringBuilder();
        var response = (ProviderResponse.ToolCallResponse) new StreamDecoder(tokens::append).read(s);
        assertEquals("开始",tokens.toString());
        assertEquals(tokens.toString(),response.content());
        assertEquals("abc",response.toolCalls().getFirst().arguments().get("glob"));
    }

    @Test void openAiMultiToolFragments() throws Exception {
        var stream = new Buffer().writeUtf8("""
                data: {"choices":[{"delta":{"content":"go","tool_calls":[{"index":1,"id":"b","function":{"name":"grep","arguments":"{}"}},{"index":0,"id":"a","function":{"name":"find","arguments":"{"}}]}}]}

                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"}"}}]},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """);
        var response = (ProviderResponse.ToolCallResponse) new StreamDecoder(null).read(stream);
        assertEquals("go",response.content());
        assertEquals(List.of("a","b"),response.toolCalls().stream().map(ToolCall::id).toList());
    }

    @Test void malformedAndTruncatedCallsFailClosed() {
        for (String input : List.of("""
                data: {"choices":[{"delta":{"content":"partial"}}]}

                """, """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"edit","arguments":"{"}}]}}]}

                data: [DONE]

                """, "data: {\"error\":{}}\n\n", "data: invalid\n\n")) {
            assertThrows(ProviderFailure.class, () -> new StreamDecoder(null).read(new Buffer().writeUtf8(input)));
        }
        assertThrows(ProviderFailure.class, () -> ProviderResponse.parse("{\"choices\":[]}"));
        assertThrows(ProviderFailure.class, () -> ProviderResponse.parse("bad"));
    }

    @Test void completeWithTextAndTool() throws Exception {
        var result = ProviderResponse.parse("""
                {"content":[{"type":"text","text":"preface"},{"type":"tool_use","id":"a","name":"find","input":{}}]}
                """);
        assertInstanceOf(ProviderResponse.ToolCallResponse.class,result);
        assertEquals("preface",result.content());
    }

    @Test void providerReportedUsage() throws Exception {
        var stream = new Buffer().writeUtf8("""
                data: {"type":"message_start","message":{"usage":{"input_tokens":10,"cache_read_input_tokens":4,"output_tokens":1}}}

                data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"yes"}}

                data: {"type":"message_delta","usage":{"output_tokens":17}}

                data: {"type":"message_stop"}

                """);
        assertEquals(new Usage(14,17,4,0),new StreamDecoder(null).read(stream).usage());
        var response = ProviderResponse.parse("""
                {"choices":[{"message":{"content":"yes"}}],"usage":{"prompt_tokens":10,"completion_tokens":8,
                  "prompt_tokens_details":{"cached_tokens":6}}}
                """);
        assertEquals(new Usage(10,8,6,0),response.usage());
    }

    @Test void wireFormatsForScreenshots() throws Exception {
        var source = new Message.ImageBlock.ImageSource("image/png","placeholder");
        var message = new Message(Message.Role.USER,List.of(new Message.TextBlock("inspect"),new Message.ImageBlock(source)));
        var request = new ProviderRequest("vision",List.of(message),300,0,List.of());
        assertEquals("data:image/png;base64,placeholder",RequestCodec.encode(request,false,false)
                .at("/messages/0/content/1/image_url/url").asText());
        var anthropic = RequestCodec.encode(request,true,false);
        assertEquals("base64",anthropic.at("/messages/0/content/1/source/type").asText());
        assertEquals("inspect",anthropic.at("/messages/0/content/0/text").asText());
    }

    @Test void httpErrorPolicy() {
        assertFalse(HttpProvider.httpError(401,null).retryable());
        assertFalse(HttpProvider.httpError(400,null).retryable());
        assertTrue(HttpProvider.httpError(503,null).retryable());
        assertEquals(2000,HttpProvider.httpError(429,"2").retryAfterMillis());
        assertEquals(ProviderFailure.Kind.RATE_LIMIT,HttpProvider.httpError(429,null).kind());
    }
}
