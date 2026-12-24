package com.claw.cli;

import com.claw.core.model.Message;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class AttachmentTest {
    @TempDir Path dir;

    @Test void restoreTypedContentBlocks() throws Exception {
        var mapper = new ObjectMapper();
        var image = new Message.ImageBlock(new Message.ImageBlock.ImageSource("image/png","abc"));
        Message original = new Message(Message.Role.USER,List.of(new Message.TextBlock("inspect"),image));
        byte[] serialized = mapper.writeValueAsBytes(original);
        Message restored = mapper.readValue(serialized,Message.class);
        assertEquals(original,restored);
        assertEquals(2,restored.contentBlocks().size());
        assertEquals("image",mapper.readTree(serialized).at("/content/1/type").asText());
    }

    @Test void rejectUnrecognizedAndOutsideFiles() throws Exception {
        Files.writeString(dir.resolve("test.png"),"not an image");
        assertThrows(IllegalArgumentException.class,() -> Attachment.load(dir,"test.png","check"));
        assertThrows(SecurityException.class,() -> Attachment.load(dir,"../test.png","check"));
    }
}
